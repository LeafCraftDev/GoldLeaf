package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.CompatCompletionCoordinator.InboxLane;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowHandle;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowOutcome;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowParticipant;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowStatus;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Gate 2A tests for crash-safe in-place reservation escrow rollback on disconnect, pre-save NBT
 * flush, and region split, plus strict {@code MidTickReadDrain} write prohibition
 * ({@code goldleaf-ADR-044} §5, §12 Gate 2A, {@code COMPAT-05}, {@code S-001}, {@code S-002},
 * {@code S-004}).
 */
final class CompatEscrowRollbackTest {

    private static final class InventorySlotParticipant implements EscrowParticipant {
        final String key;
        final UUID playerId;
        final long regionId;
        final AtomicInteger itemCount;
        final int delta;
        final AtomicLong activeFenceId = new AtomicLong(0L);

        InventorySlotParticipant(
            final String key,
            final UUID playerId,
            final long regionId,
            final int initialItems,
            final int delta
        ) {
            this.key = key;
            this.playerId = playerId;
            this.regionId = regionId;
            this.itemCount = new AtomicInteger(initialItems);
            this.delta = delta;
        }

        @Override
        public String resourceKey() {
            return this.key;
        }

        @Override
        public UUID playerId() {
            return this.playerId;
        }

        @Override
        public long regionId() {
            return this.regionId;
        }

        @Override
        public boolean reserveInPlace(final long escrowId) {
            if (this.itemCount.get() + this.delta < 0) {
                return false;
            }
            return this.activeFenceId.compareAndSet(0L, escrowId);
        }

        @Override
        public void commitAndClearFence(final long escrowId) {
            if (!this.activeFenceId.compareAndSet(escrowId, 0L)) {
                throw new IllegalStateException("Fence lost before commit");
            }
            this.itemCount.addAndGet(this.delta);
        }

        @Override
        public void releaseFenceAndRollback(final long escrowId) {
            this.activeFenceId.compareAndSet(escrowId, 0L);
        }
    }

    @Test
    void preSaveDisconnectAndRegionSplitAbortInPlaceFencesWithZeroItemLossOrDuplication() {
        final CompatEscrowSpi escrow = new CompatEscrowSpi();
        final CausalTicket.Clock clock = new CausalTicket.Clock(1);
        final UUID alice = UUID.randomUUID();
        final UUID bob = UUID.randomUUID();

        // Scenario 1: Mid-escrow player disconnect / PlayerDataStorage#save before commit.
        final InventorySlotParticipant aliceSlot = new InventorySlotParticipant("inv:" + alice, alice, 10L, 64, -16);
        final InventorySlotParticipant bobSlot = new InventorySlotParticipant("inv:" + bob, bob, 20L, 10, +16);

        final EscrowHandle h1 = escrow.beginEscrow(clock.newRoot("trade:1"), List.of(aliceSlot, bobSlot), null);
        assertEquals(h1.escrowId(), aliceSlot.activeFenceId.get());
        assertEquals(h1.escrowId(), bobSlot.activeFenceId.get());

        // Pre-save disconnect hook aborts escrow and clears both fences before NBT flush.
        assertEquals(1, escrow.abortOnPlayerDisconnectOrSave(alice));
        assertTrue(h1.isFinalized());
        assertEquals(EscrowStatus.ABORTED_DISCONNECT_OR_SAVE, h1.future().join().status());
        assertEquals(0L, aliceSlot.activeFenceId.get());
        assertEquals(0L, bobSlot.activeFenceId.get());
        // Total items conserved: zero duplication, zero loss!
        assertEquals(64, aliceSlot.itemCount.get());
        assertEquals(10, bobSlot.itemCount.get());
        assertEquals(0, escrow.activeEscrowCount());

        // Scenario 2: Region split aborts active escrow cleanly.
        final EscrowHandle h2 = escrow.beginEscrow(clock.newRoot("trade:2"), List.of(aliceSlot, bobSlot), null);
        assertEquals(1, escrow.abortOnRegionSplit(20L));
        assertEquals(EscrowStatus.ABORTED_REGION_SPLIT, h2.future().join().status());
        assertEquals(0L, aliceSlot.activeFenceId.get());
        assertEquals(0L, bobSlot.activeFenceId.get());
        assertEquals(64, aliceSlot.itemCount.get());
        assertEquals(10, bobSlot.itemCount.get());

        // Scenario 3: Happy path atomic commit swaps exact delta and clears fences.
        final EscrowHandle h3 = escrow.beginEscrow(clock.newRoot("trade:3"), List.of(aliceSlot, bobSlot), null);
        final EscrowOutcome committed = h3.commit();
        assertEquals(EscrowStatus.COMMITTED, committed.status());
        assertEquals(2, committed.committedParticipants());
        assertEquals(48, aliceSlot.itemCount.get());
        assertEquals(26, bobSlot.itemCount.get());
        assertEquals(0L, aliceSlot.activeFenceId.get());
        assertEquals(0L, bobSlot.activeFenceId.get());
    }

    @Test
    void forbidsCompletionWritesOnStrictlyReadOnlyMidTickReadDrain() {
        final CompatCompletionCoordinator coordinator = new CompatCompletionCoordinator();
        final CausalTicket ticket = new CausalTicket.Clock(1).newRoot("entity:1");
        final AtomicInteger ran = new AtomicInteger();

        coordinator.configure(new CompatOperationConfig(
            ticket, "entity:1", 0L, () -> true, ran::incrementAndGet, null, null
        ));

        assertThrows(
            IllegalStateException.class,
            () -> coordinator.drainCompletions(InboxLane.MID_TICK_READ_DRAIN, 16)
        );
        assertEquals(0, ran.get());

        // Inter-tick lane drains and commits cleanly.
        assertEquals(1, coordinator.drainCompletions(InboxLane.INTER_TICK_ENTITY, 16));
        assertEquals(1, ran.get());
        assertEquals(1L, coordinator.committedOps());
    }
}
