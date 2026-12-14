package dev.leafcraft.goldleaf.compat;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;

/**
 * Crash-safe multi-entity in-place reservation escrow coordinator ({@code goldleaf-ADR-044} §5.2,
 * {@code COMPAT-05}, {@code S-001}, {@code S-002}, {@code S-004}).
 *
 * <p>Stage 1 places transient in-place {@code escrowId} reservation fences on each participating
 * target (without deleting items into volatile heap memory or holding cross-region locks). Stage 2
 * atomically commits all participants once every reservation confirms, or aborts and releases all
 * reservations cleanly before {@code PlayerDataStorage#save} flushes NBT on disconnect, world save,
 * region split, or {@link CompatWaitForGraph} wound-wait.</p>
 */
public final class CompatEscrowSpi {

    public enum EscrowStatus {
        RESERVING,
        COMMITTED,
        ABORTED_PRECONDITION,
        ABORTED_DISCONNECT_OR_SAVE,
        ABORTED_REGION_SPLIT,
        ABORTED_WOUNDED
    }

    public interface EscrowParticipant {
        String resourceKey();

        @Nullable UUID playerId();

        long regionId();

        /**
         * Stage 1: validate preconditions (item slot present, player online, S-003 claim check)
         * and attach an in-place {@code escrowId} reservation fence without destroying the resource.
         */
        boolean reserveInPlace(long escrowId);

        /**
         * Stage 2 (Commit): apply the mutation and clear the {@code escrowId} reservation fence.
         */
        void commitAndClearFence(long escrowId);

        /**
         * Stage 2 (Abort/Rollback): clear the {@code escrowId} reservation fence and restore the
         * untouched in-place resource prior to player disconnect/save ({@code S-001}, {@code S-002}).
         */
        void releaseFenceAndRollback(long escrowId);
    }

    public record EscrowOutcome(
        long escrowId,
        long chainId,
        EscrowStatus status,
        int committedParticipants,
        int rolledBackParticipants
    ) {
    }

    private static final class ActiveEscrow {
        final long escrowId;
        final CausalTicket ticket;
        final List<EscrowParticipant> participants;
        final List<EscrowParticipant> reserved = new ArrayList<>();
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final CompletableFuture<EscrowOutcome> future = new CompletableFuture<>();

        ActiveEscrow(final long escrowId, final CausalTicket ticket, final List<EscrowParticipant> participants) {
            this.escrowId = escrowId;
            this.ticket = ticket;
            this.participants = List.copyOf(participants);
        }
    }

    private final AtomicLong escrowIds = new AtomicLong(1L);
    private final ConcurrentHashMap<Long, ActiveEscrow> activeById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ActiveEscrow> activeByChain = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> resourceHolders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<Long>> escrowsByPlayer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<Long>> escrowsByRegion = new ConcurrentHashMap<>();

    private final LongAdder committedCount = new LongAdder();
    private final LongAdder abortedCount = new LongAdder();

    public CompatEscrowSpi() {
    }

    /**
     * Begins a non-blocking two-stage in-place escrow. Returns an {@link EscrowHandle} allowing
     * callers or tests to simulate mid-escrow disconnects/saves/region splits before Stage 2 commit.
     */
    public EscrowHandle beginEscrow(
        final CausalTicket ticket,
        final List<EscrowParticipant> participants,
        final @Nullable CompatWaitForGraph waitForGraph
    ) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(participants, "participants");
        if (participants.isEmpty()) {
            throw new IllegalArgumentException("participants must not be empty");
        }
        final long escrowId = this.escrowIds.getAndIncrement();
        final ActiveEscrow escrow = new ActiveEscrow(escrowId, ticket, participants);
        this.activeById.put(escrowId, escrow);
        this.activeByChain.put(ticket.chainId(), escrow);

        for (final EscrowParticipant participant : escrow.participants) {
            if (participant.playerId() != null) {
                this.escrowsByPlayer
                    .computeIfAbsent(participant.playerId(), ignored -> ConcurrentHashMap.newKeySet())
                    .add(escrowId);
            }
            this.escrowsByRegion
                .computeIfAbsent(participant.regionId(), ignored -> ConcurrentHashMap.newKeySet())
                .add(escrowId);
        }

        // Stage 1: in-place reservation across participants with WFG conflict edge tracking.
        for (final EscrowParticipant participant : escrow.participants) {
            if (escrow.finalized.get()) {
                return new EscrowHandle(this, escrow);
            }
            final Long existingHolderChain = this.resourceHolders.putIfAbsent(
                participant.resourceKey(),
                ticket.chainId()
            );
            if (existingHolderChain != null && existingHolderChain != ticket.chainId()) {
                if (waitForGraph != null) {
                    final CompatWaitForGraph.WoundDecision wound = waitForGraph.registerWaitEdgeSync(
                        ticket,
                        existingHolderChain,
                        participant.resourceKey()
                    );
                    if (wound != null) {
                        abortEscrowByChain(wound.woundedChainId(), EscrowStatus.ABORTED_WOUNDED);
                        if (wound.woundedChainId() == ticket.chainId()) {
                            return new EscrowHandle(this, escrow);
                        }
                        // Winner retries acquiring the released resource key.
                        final Long retryHolder = this.resourceHolders.putIfAbsent(
                            participant.resourceKey(),
                            ticket.chainId()
                        );
                        if (retryHolder != null && retryHolder != ticket.chainId()) {
                            abortEscrow(escrow, EscrowStatus.ABORTED_PRECONDITION);
                            return new EscrowHandle(this, escrow);
                        }
                    } else {
                        abortEscrow(escrow, EscrowStatus.ABORTED_PRECONDITION);
                        return new EscrowHandle(this, escrow);
                    }
                } else {
                    abortEscrow(escrow, EscrowStatus.ABORTED_PRECONDITION);
                    return new EscrowHandle(this, escrow);
                }
            }

            boolean reservedOk = false;
            try {
                reservedOk = participant.reserveInPlace(escrowId);
            } catch (final RuntimeException ex) {
                reservedOk = false;
            }
            if (!reservedOk) {
                this.resourceHolders.remove(participant.resourceKey(), ticket.chainId());
                abortEscrow(escrow, EscrowStatus.ABORTED_PRECONDITION);
                return new EscrowHandle(this, escrow);
            }
            escrow.reserved.add(participant);
        }

        return new EscrowHandle(this, escrow);
    }

    /**
     * Stage 2 commit: atomically commits all reserved participants if the escrow has not been
     * aborted by a pre-save disconnect, world save, region split, or wound-wait event.
     */
    public EscrowOutcome commitEscrow(final long escrowId) {
        final ActiveEscrow escrow = this.activeById.get(escrowId);
        if (escrow == null) {
            throw new IllegalStateException("Escrow not active: " + escrowId);
        }
        if (!escrow.finalized.compareAndSet(false, true)) {
            return escrow.future.join();
        }
        int committed = 0;
        try {
            for (final EscrowParticipant participant : escrow.reserved) {
                participant.commitAndClearFence(escrowId);
                committed++;
            }
            final EscrowOutcome outcome = new EscrowOutcome(
                escrowId,
                escrow.ticket.chainId(),
                EscrowStatus.COMMITTED,
                committed,
                0
            );
            this.committedCount.increment();
            escrow.future.complete(outcome);
            return outcome;
        } catch (final RuntimeException ex) {
            // Fail closed: release any remaining fences on unexpected fault (S-004).
            int rolledBack = 0;
            for (int i = committed; i < escrow.reserved.size(); i++) {
                escrow.reserved.get(i).releaseFenceAndRollback(escrowId);
                rolledBack++;
            }
            final EscrowOutcome outcome = new EscrowOutcome(
                escrowId,
                escrow.ticket.chainId(),
                EscrowStatus.ABORTED_PRECONDITION,
                committed,
                rolledBack
            );
            this.abortedCount.increment();
            escrow.future.complete(outcome);
            return outcome;
        } finally {
            cleanupTracking(escrow);
        }
    }

    /**
     * Pre-save / disconnect abort hook invoked strictly BEFORE {@code PlayerDataStorage#save}
     * flushes player NBT ({@code COMPAT-05}, {@code S-001}, {@code S-002}).
     */
    public int abortOnPlayerDisconnectOrSave(final UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        final Set<Long> ids = this.escrowsByPlayer.remove(playerId);
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int aborted = 0;
        for (final Long id : List.copyOf(ids)) {
            final ActiveEscrow escrow = this.activeById.get(id);
            if (escrow != null && abortEscrow(escrow, EscrowStatus.ABORTED_DISCONNECT_OR_SAVE)) {
                aborted++;
            }
        }
        return aborted;
    }

    /**
     * Region split/retirement abort hook releasing all in-place fences on the affected region.
     */
    public int abortOnRegionSplit(final long regionId) {
        final Set<Long> ids = this.escrowsByRegion.remove(regionId);
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int aborted = 0;
        for (final Long id : List.copyOf(ids)) {
            final ActiveEscrow escrow = this.activeById.get(id);
            if (escrow != null && abortEscrow(escrow, EscrowStatus.ABORTED_REGION_SPLIT)) {
                aborted++;
            }
        }
        return aborted;
    }

    public boolean abortEscrowByChain(final long chainId, final EscrowStatus status) {
        final ActiveEscrow escrow = this.activeByChain.get(chainId);
        return escrow != null && abortEscrow(escrow, status);
    }

    private boolean abortEscrow(final ActiveEscrow escrow, final EscrowStatus status) {
        if (!escrow.finalized.compareAndSet(false, true)) {
            return false;
        }
        int rolledBack = 0;
        for (int i = escrow.reserved.size() - 1; i >= 0; i--) {
            final EscrowParticipant participant = escrow.reserved.get(i);
            try {
                participant.releaseFenceAndRollback(escrow.escrowId);
                rolledBack++;
            } catch (final RuntimeException ignored) {
                // Continue releasing remaining participants so no fence leaks (S-002).
            }
        }
        cleanupTracking(escrow);
        this.abortedCount.increment();
        escrow.future.complete(new EscrowOutcome(
            escrow.escrowId,
            escrow.ticket.chainId(),
            status,
            0,
            rolledBack
        ));
        return true;
    }

    private void cleanupTracking(final ActiveEscrow escrow) {
        this.activeById.remove(escrow.escrowId);
        this.activeByChain.remove(escrow.ticket.chainId(), escrow);
        for (final EscrowParticipant participant : escrow.participants) {
            this.resourceHolders.remove(participant.resourceKey(), escrow.ticket.chainId());
            if (participant.playerId() != null) {
                final Set<Long> set = this.escrowsByPlayer.get(participant.playerId());
                if (set != null) {
                    set.remove(escrow.escrowId);
                }
            }
            final Set<Long> rset = this.escrowsByRegion.get(participant.regionId());
            if (rset != null) {
                rset.remove(escrow.escrowId);
            }
        }
    }

    public int activeEscrowCount() {
        return this.activeById.size();
    }

    public long committedCount() {
        return this.committedCount.sum();
    }

    public long abortedCount() {
        return this.abortedCount.sum();
    }

    public static final class EscrowHandle {
        private final CompatEscrowSpi owner;
        private final ActiveEscrow escrow;

        EscrowHandle(final CompatEscrowSpi owner, final ActiveEscrow escrow) {
            this.owner = owner;
            this.escrow = escrow;
        }

        public long escrowId() {
            return this.escrow.escrowId;
        }

        public boolean isFinalized() {
            return this.escrow.finalized.get();
        }

        public CompletableFuture<EscrowOutcome> future() {
            return this.escrow.future;
        }

        public EscrowOutcome commit() {
            return this.owner.commitEscrow(this.escrow.escrowId);
        }

        public boolean abort(final EscrowStatus reason) {
            return this.owner.abortEscrow(this.escrow, reason);
        }
    }
}
