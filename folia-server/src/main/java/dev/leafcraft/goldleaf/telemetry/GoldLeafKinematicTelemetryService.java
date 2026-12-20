package dev.leafcraft.goldleaf.telemetry;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.kinematics.ActorHitboxRing;
import io.github.dailystruggle.anvil.kinematics.ActorImpulseTeleportRing;
import io.github.dailystruggle.anvil.kinematics.ActorKinematicRing;
import io.github.dailystruggle.anvil.kinematics.KinematicSlabPool;
import io.github.dailystruggle.anvil.kinematics.KinematicStreamCursor;
import io.github.dailystruggle.anvil.kinematics.OutboundTransactionWatermarkRing;
import io.github.dailystruggle.anvil.kinematics.VoxelDeltaRing;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 runtime implementation of {@link KinematicTelemetryService} backed by pure-Java 17
 * off-heap Tier 0 rings from {@code :anvil-api} ({@code goldleaf-ADR-056} {@code KTELEM-01..09},
 * {@code REQ-GL-OPS-010}).
 *
 * <p>Gates all capture entry points on a single {@code volatile boolean kinematicsActive} flag
 * ({@code ~0 ns} idle bypass when disabled or unsubscribed), quarantines throwing synchronous
 * observers after one {@code WARNING} log ({@code S-004}), enforces hard non-player actor caps
 * without ever evicting player rings ({@code KTELEM-02}), and releases all off-heap slab leases
 * deterministically on unenroll, world unload, and {@link #close()} ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-056
 * @governedBy goldleaf-ADR-006
 * @governedBy goldleaf-ADR-053
 * @governedBy ADR-115
 * @trace REQ-GL-OPS-010
 * @trace S-001
 * @trace S-002
 * @trace S-004
 * @trace S-005
 */
public final class GoldLeafKinematicTelemetryService
    implements KinematicTelemetryService, AutoCloseable {

    private static final Logger LOGGER =
        LoggerFactory.getLogger(GoldLeafKinematicTelemetryService.class);

    /** Read-only off-tick provider for published Tier 1 base-terrain block state IDs ({@code KTELEM-04}). */
    @FunctionalInterface
    public interface PublishedBlockStateProvider {
        /** Returns runtime block state ID, or {@code -1} if unloaded/unpublished (never loads chunks, {@code S-005}). */
        int getPublishedBlockState(int worldSlot, int x, int y, int z);
    }

    private final GoldLeafConfig.Telemetry.Kinematics config;
    private final KinematicSlabPool slabPool;
    private final ClipTriggerCoalescer clipCoalescer;

    private volatile boolean kinematicsActive;
    private volatile boolean clipTriggerPolicyActive;
    private volatile @Nullable PublishedBlockStateProvider publishedBlockStateProvider;
    private final AtomicBoolean closed = new AtomicBoolean();

    private final AtomicInteger nextActorSlot = new AtomicInteger(1);
    private final AtomicInteger nextWorldSlot = new AtomicInteger(1);
    private final AtomicInteger trackedNonPlayerCount = new AtomicInteger();
    private final AtomicLong actorCapRejectionsTotal = new AtomicLong();
    private final AtomicLong consumerDropsTotal = new AtomicLong();
    private final AtomicLong quarantinedObserverCount = new AtomicLong();

    private final ConcurrentHashMap<UUID, Integer> uuidToSlot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ActorEntry> slotToActor = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> worldNameToSlot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, VoxelDeltaRing> worldSlotToDeltaRing =
        new ConcurrentHashMap<>();

    private final CopyOnWriteArrayList<KinematicFrameObserver> syncObservers =
        new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<AsyncSubscriptionImpl> asyncSubscriptions =
        new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<EffectiveCollisionResolver> collisionResolvers =
        new CopyOnWriteArrayList<>();

    // Thread-local scratch cursors to bridge :anvil-api cursors to API cursors with 0 allocation.
    private final ThreadLocal<io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor>
        tlsFrameScratch =
            ThreadLocal.withInitial(
                io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor::new);
    private final ThreadLocal<io.github.dailystruggle.anvil.kinematics.TransactionWatermarkCursor>
        tlsWatermarkScratch =
            ThreadLocal.withInitial(
                io.github.dailystruggle.anvil.kinematics.TransactionWatermarkCursor::new);
    private final ThreadLocal<io.github.dailystruggle.anvil.kinematics.ImpulseTeleportCursor>
        tlsImpulseScratch =
            ThreadLocal.withInitial(
                io.github.dailystruggle.anvil.kinematics.ImpulseTeleportCursor::new);
    private final ThreadLocal<io.github.dailystruggle.anvil.kinematics.RewoundAabbCursor>
        tlsAabbScratch =
            ThreadLocal.withInitial(
                io.github.dailystruggle.anvil.kinematics.RewoundAabbCursor::new);
    private final ThreadLocal<KinematicFrameCursor> tlsApiFrameScratch =
        ThreadLocal.withInitial(KinematicFrameCursor::new);

    public GoldLeafKinematicTelemetryService(final GoldLeafConfig.Telemetry.Kinematics config) {
        this.config = Objects.requireNonNull(config, "config");
        this.slabPool = KinematicSlabPool.ofMaxMegabytes(config.slabPoolMaxMb);
        final int ringWindowSec = Math.max(1, config.ringSlots / 20);
        this.clipCoalescer =
            new ClipTriggerCoalescer(
                config.clipTriggersPerMinutePerConsumer,
                config.maxConcurrentActiveClips,
                ringWindowSec
            );
        refreshActiveFlag();
    }

    public KinematicSlabPool slabPool() {
        return this.slabPool;
    }

    public long actorCapRejectionsTotal() {
        return this.actorCapRejectionsTotal.get();
    }

    public long consumerDropsTotal() {
        return this.consumerDropsTotal.get();
    }

    public long quarantinedObserverCount() {
        return this.quarantinedObserverCount.get();
    }

    public void setPublishedBlockStateProvider(
        final @Nullable PublishedBlockStateProvider provider
    ) {
        this.publishedBlockStateProvider = provider;
    }

    public void setClipTriggerPolicyActive(final boolean active) {
        this.clipTriggerPolicyActive = active;
        refreshActiveFlag();
    }

    @Override
    public boolean isKinematicTelemetryEnabled() {
        return this.config.enabled && !this.closed.get();
    }

    @Override
    public boolean isKinematicTelemetryActive() {
        return this.kinematicsActive;
    }

    /** Enrolls a player actor with immutable protocol/client metadata ({@code KTELEM-09}). */
    public int enrollPlayer(
        final UUID playerUuid, final int clientProtocolVersion, final int clientFlags
    ) {
        Objects.requireNonNull(playerUuid, "playerUuid");
        if (!isKinematicTelemetryEnabled()) {
            return -1;
        }
        return enrollInternal(playerUuid, ActorKind.PLAYER, clientProtocolVersion, clientFlags);
    }

    /**
     * Auto-enrolls a nearby hard-colliding vehicle ({@code Boat}/{@code Shulker}/{@code Minecart})
     * if {@code auto-track-hard-colliding-vehicles} is enabled and {@code distanceSq} is within
     * {@code hard-colliding-vehicle-radius-blocks^2} ({@code KTELEM-02}).
     */
    public boolean maybeAutoTrackHardCollidingVehicle(
        final UUID vehicleUuid, final double distanceSq
    ) {
        if (!this.kinematicsActive || !this.config.autoTrackHardCollidingVehicles) {
            return false;
        }
        final double maxDist = this.config.hardCollidingVehicleRadiusBlocks;
        if (distanceSq > maxDist * maxDist) {
            return false;
        }
        return enrollNonPlayerActor(vehicleUuid, ActorKind.VEHICLE);
    }

    @Override
    public boolean enrollNonPlayerActor(final UUID entityUuid, final ActorKind kind) {
        Objects.requireNonNull(entityUuid, "entityUuid");
        Objects.requireNonNull(kind, "kind");
        if (!isKinematicTelemetryEnabled() || kind == ActorKind.PLAYER) {
            return false;
        }
        if (this.uuidToSlot.containsKey(entityUuid)) {
            return true;
        }
        while (true) {
            final int cur = this.trackedNonPlayerCount.get();
            if (cur >= this.config.maxTrackedNonPlayerActors) {
                this.actorCapRejectionsTotal.incrementAndGet();
                return false;
            }
            if (this.trackedNonPlayerCount.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        final int slot = enrollInternal(entityUuid, kind, 0, 0);
        if (slot < 0) {
            this.trackedNonPlayerCount.decrementAndGet();
            return false;
        }
        return true;
    }

    private int enrollInternal(
        final UUID uuid,
        final ActorKind kind,
        final int clientProtocolVersion,
        final int clientFlags
    ) {
        final Integer existing = this.uuidToSlot.get(uuid);
        if (existing != null) {
            return existing;
        }
        final int slotId = this.nextActorSlot.getAndIncrement();
        ActorKinematicRing kRing = null;
        OutboundTransactionWatermarkRing wmRing = null;
        ActorImpulseTeleportRing impRing = null;
        try {
            kRing =
                new ActorKinematicRing(
                    this.slabPool, this.config.ringSlots, this.config.losslessResiduals);
            if (kind == ActorKind.PLAYER) {
                wmRing =
                    new OutboundTransactionWatermarkRing(
                        this.slabPool, this.config.transactionWatermarkRingSlots);
            }
            impRing = new ActorImpulseTeleportRing(this.slabPool, this.config.impulseRingSlots);
        } catch (final IllegalStateException poolExhausted) {
            if (kRing != null) {
                kRing.close();
            }
            if (wmRing != null) {
                wmRing.close();
            }
            this.actorCapRejectionsTotal.incrementAndGet();
            return -1;
        }
        final ActorHitboxRing hitboxRing = new ActorHitboxRing(this.config.combatRewindMaxMs);
        final ActorMetadata meta =
            new ActorMetadata(slotId, uuid, kind, clientProtocolVersion, clientFlags, Map.of());
        final ActorEntry entry = new ActorEntry(slotId, uuid, kind, meta, kRing, hitboxRing, wmRing, impRing);
        final Integer raced = this.uuidToSlot.putIfAbsent(uuid, slotId);
        if (raced != null) {
            entry.close();
            return raced;
        }
        this.slotToActor.put(slotId, entry);
        return slotId;
    }

    @Override
    public void unenrollActor(final UUID actorUuid) {
        if (actorUuid == null) {
            return;
        }
        final Integer slot = this.uuidToSlot.remove(actorUuid);
        if (slot == null) {
            return;
        }
        final ActorEntry removed = this.slotToActor.remove(slot);
        if (removed != null) {
            if (removed.kind != ActorKind.PLAYER) {
                this.trackedNonPlayerCount.decrementAndGet();
            }
            for (final AsyncSubscriptionImpl sub : this.asyncSubscriptions) {
                sub.removeActorCursor(slot);
            }
            removed.close();
        }
    }

    @Override
    public int actorSlotFor(final UUID actorUuid) {
        if (actorUuid == null) {
            return -1;
        }
        final Integer slot = this.uuidToSlot.get(actorUuid);
        return slot == null ? -1 : slot;
    }

    /** Registers a world once on load and allocates its off-heap {@link VoxelDeltaRing}. */
    public int registerWorld(final String worldId) {
        Objects.requireNonNull(worldId, "worldId");
        if (!isKinematicTelemetryEnabled()) {
            return -1;
        }
        return this.worldNameToSlot.computeIfAbsent(
            worldId,
            ignored -> {
                final int slot = this.nextWorldSlot.getAndIncrement();
                final VoxelDeltaRing ring =
                    new VoxelDeltaRing(this.slabPool, this.config.voxelDeltaRingSlots);
                this.worldSlotToDeltaRing.put(slot, ring);
                return slot;
            }
        );
    }

    /** Releases a world's {@link VoxelDeltaRing} deterministically on unload ({@code S-002}). */
    public void unregisterWorld(final String worldId) {
        if (worldId == null) {
            return;
        }
        final Integer slot = this.worldNameToSlot.remove(worldId);
        if (slot != null) {
            final VoxelDeltaRing ring = this.worldSlotToDeltaRing.remove(slot);
            if (ring != null) {
                ring.close();
            }
        }
    }

    @Override
    public int worldSlotFor(final String worldId) {
        if (worldId == null) {
            return -1;
        }
        final Integer slot = this.worldNameToSlot.get(worldId);
        return slot == null ? -1 : slot;
    }

    @Override
    public @Nullable ActorMetadata actorMetadata(final int actorSlotId) {
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        return entry == null ? null : entry.metadata;
    }

    @Override
    public boolean setActorTag(final UUID actorUuid, final String key, final String value) {
        if (actorUuid == null
            || key == null
            || value == null
            || key.isEmpty()
            || key.length() > MAX_ACTOR_TAG_LENGTH
            || value.length() > MAX_ACTOR_TAG_LENGTH) {
            return false;
        }
        final Integer slot = this.uuidToSlot.get(actorUuid);
        if (slot == null) {
            return false;
        }
        final ActorEntry entry = this.slotToActor.get(slot);
        if (entry == null) {
            return false;
        }
        synchronized (entry) {
            final Map<String, String> next = new LinkedHashMap<>(entry.metadata.tags());
            if (!next.containsKey(key) && next.size() >= MAX_ACTOR_TAGS) {
                return false;
            }
            next.put(key, value);
            entry.metadata =
                new ActorMetadata(
                    entry.metadata.actorSlotId(),
                    entry.metadata.actorUuid(),
                    entry.metadata.actorKind(),
                    entry.metadata.clientProtocolVersion(),
                    entry.metadata.clientFlags(),
                    next
                );
            return true;
        }
    }

    /**
     * Hot-path capture hook called on owning region tick thread ({@code ~0 ns} volatile guard when
     * inactive, {@code KTELEM-01}, {@code KTELEM-05}).
     */
    public void recordKinematicFrame(
        final int actorSlotId,
        final long arrivalNanoTime,
        final long serverTick,
        final int frameFlags,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final int ackedTransactionSeq,
        final int rttMicros,
        final int rttJitterMicros,
        final long inputAndPoseMask56,
        final byte headYawDelta8,
        final long physicsContextMask64,
        final int residualDx,
        final int residualDy,
        final int residualDz,
        final int regionMutationSeqLow28
    ) {
        if (!this.kinematicsActive) {
            return;
        }
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null) {
            return;
        }
        final long seq =
            entry.kinematicRing.append(
                arrivalNanoTime,
                serverTick,
                actorSlotId,
                entry.kind.code(),
                frameFlags,
                x,
                y,
                z,
                yaw,
                pitch,
                ackedTransactionSeq,
                rttMicros,
                rttJitterMicros,
                inputAndPoseMask56,
                headYawDelta8,
                physicsContextMask64,
                residualDx,
                residualDy,
                residualDz,
                regionMutationSeqLow28
            );
        entry.lastAckedTransactionSeq = ackedTransactionSeq;

        if (!this.syncObservers.isEmpty()) {
            final KinematicFrameCursor apiCursor = this.tlsApiFrameScratch.get();
            final io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor nativeCursor =
                this.tlsFrameScratch.get();
            if (entry.kinematicRing.tryReadSequence(seq, nativeCursor) == 1) {
                copyFrame(nativeCursor, apiCursor);
                for (final KinematicFrameObserver observer : this.syncObservers) {
                    try {
                        observer.onFrame(actorSlotId, apiCursor);
                    } catch (final Throwable t) {
                        this.syncObservers.remove(observer);
                        this.quarantinedObserverCount.incrementAndGet();
                        LOGGER.warn(
                            "Quarantined throwing KinematicFrameObserver {} (KTELEM-05, S-004)",
                            observer.getClass().getName(),
                            t
                        );
                        refreshActiveFlag();
                    }
                }
            }
        }
    }

    public void recordHitboxSample(
        final int actorSlotId,
        final long nanoTime,
        final double minX,
        final double minY,
        final double minZ,
        final double maxX,
        final double maxY,
        final double maxZ
    ) {
        if (!this.kinematicsActive) {
            return;
        }
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry != null) {
            entry.hitboxRing.record(nanoTime, minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    public void purgeActorHitbox(final int actorSlotId) {
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry != null) {
            entry.hitboxRing.purge();
        }
    }

    public void recordOutboundTransactionWatermark(
        final int actorSlotId,
        final int outboundTransactionSeq,
        final int pendingBlockInteractionSeq,
        final long regionMutationSeqAtSend,
        final int watermarkFlags
    ) {
        if (!this.kinematicsActive) {
            return;
        }
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry != null && entry.watermarkRing != null) {
            entry.watermarkRing.append(
                outboundTransactionSeq,
                pendingBlockInteractionSeq,
                regionMutationSeqAtSend,
                watermarkFlags
            );
        }
    }

    public void recordImpulse(
        final int actorSlotId,
        final long issueNanoTime,
        final long serverTick,
        final int impulseKind,
        final int impulseSeq12,
        final int flags4,
        final int outboundTransactionSeq,
        final float vx,
        final float vy,
        final float vz,
        final int sourceActorSlotId
    ) {
        if (!this.kinematicsActive) {
            return;
        }
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry != null) {
            entry.impulseRing.appendImpulse(
                issueNanoTime,
                serverTick,
                impulseKind,
                impulseSeq12,
                flags4,
                outboundTransactionSeq,
                vx,
                vy,
                vz,
                sourceActorSlotId
            );
        }
    }

    public void recordVoxelDelta(
        final int worldSlot,
        final long serverTick,
        final int x,
        final int y,
        final int z,
        final int oldStateId,
        final int newStateId,
        final int flags
    ) {
        if (!this.kinematicsActive) {
            return;
        }
        final VoxelDeltaRing ring = this.worldSlotToDeltaRing.get(worldSlot);
        if (ring != null) {
            ring.append(serverTick, x, y, z, oldStateId, newStateId, flags);
        }
    }

    @Override
    public boolean readLatestFrame(final int actorSlotId, final KinematicFrameCursor out) {
        Objects.requireNonNull(out, "out");
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null) {
            return false;
        }
        final var scratch = this.tlsFrameScratch.get();
        if (!entry.kinematicRing.readLatest(scratch)) {
            return false;
        }
        copyFrame(scratch, out);
        return true;
    }

    @Override
    public boolean readFrameAtTick(
        final int actorSlotId, final long serverTick, final KinematicFrameCursor out
    ) {
        Objects.requireNonNull(out, "out");
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null) {
            return false;
        }
        final var scratch = this.tlsFrameScratch.get();
        if (!entry.kinematicRing.readAtTick(serverTick, scratch)) {
            return false;
        }
        copyFrame(scratch, out);
        return true;
    }

    @Override
    public boolean readTransactionWatermark(
        final int actorSlotId, final int transactionSeq, final TransactionWatermarkCursor out
    ) {
        Objects.requireNonNull(out, "out");
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null || entry.watermarkRing == null) {
            return false;
        }
        final var scratch = this.tlsWatermarkScratch.get();
        if (!entry.watermarkRing.readByTransactionSeq(transactionSeq, scratch)) {
            return false;
        }
        copyWatermark(scratch, out);
        return true;
    }

    @Override
    public boolean readLatestAckedWatermark(
        final int actorSlotId, final TransactionWatermarkCursor out
    ) {
        Objects.requireNonNull(out, "out");
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null || entry.watermarkRing == null) {
            return false;
        }
        final var scratch = this.tlsWatermarkScratch.get();
        if (!entry.watermarkRing.readLatestAcked(entry.lastAckedTransactionSeq, scratch)) {
            return false;
        }
        copyWatermark(scratch, out);
        return true;
    }

    @Override
    public int forEachImpulseOrTeleport(
        final int actorSlotId,
        final int sinceTransactionSeq,
        final ImpulseTeleportCursor scratch,
        final ImpulseTeleportVisitor visitor
    ) {
        Objects.requireNonNull(scratch, "scratch");
        Objects.requireNonNull(visitor, "visitor");
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null) {
            return 0;
        }
        final var nativeScratch = this.tlsImpulseScratch.get();
        return entry.impulseRing.forEachSinceTransactionSeq(
            sinceTransactionSeq,
            nativeScratch,
            c -> {
                copyImpulse(c, scratch);
                visitor.accept(scratch);
            }
        );
    }

    @Override
    public boolean queryRewoundHitbox(
        final int actorSlotId,
        final long targetNanoTime,
        final int maxRewindMs,
        final RewoundAabbCursor out
    ) {
        Objects.requireNonNull(out, "out");
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null) {
            return false;
        }
        final var scratch = this.tlsAabbScratch.get();
        if (!entry.hitboxRing.queryRewound(System.nanoTime(), targetNanoTime, maxRewindMs, scratch)) {
            return false;
        }
        out.minX = scratch.minX;
        out.minY = scratch.minY;
        out.minZ = scratch.minZ;
        out.maxX = scratch.maxX;
        out.maxY = scratch.maxY;
        out.maxZ = scratch.maxZ;
        out.sampleNanoTime = scratch.sampleNanoTime;
        out.appliedRewindMicros = scratch.appliedRewindMicros;
        out.interpolated = scratch.interpolated;
        return true;
    }

    @Override
    public int forEachRecentVoxelDelta(
        final int worldSlot,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long sinceMutationSeq,
        final VoxelDeltaVisitor visitor
    ) {
        Objects.requireNonNull(visitor, "visitor");
        final VoxelDeltaRing ring = this.worldSlotToDeltaRing.get(worldSlot);
        if (ring == null) {
            return 0;
        }
        return ring.forEachInAabb(
            minX, minY, minZ, maxX, maxY, maxZ, sinceMutationSeq, visitor::accept);
    }

    @Override
    public int getPublishedBlockState(final int worldSlot, final int x, final int y, final int z) {
        final PublishedBlockStateProvider provider = this.publishedBlockStateProvider;
        if (provider == null) {
            return -1;
        }
        return provider.getPublishedBlockState(worldSlot, x, y, z);
    }

    /**
     * Resolves the effective block state for {@code actorSlotId} by checking registered
     * {@link EffectiveCollisionResolver} overrides before falling back to published Tier 1 terrain.
     */
    public int resolveEffectiveBlockState(
        final int actorSlotId, final int worldSlot, final int x, final int y, final int z
    ) {
        for (final EffectiveCollisionResolver resolver : this.collisionResolvers) {
            final int override = resolver.resolveEffectiveBlockState(actorSlotId, worldSlot, x, y, z);
            if (override >= 0) {
                return override;
            }
        }
        return getPublishedBlockState(worldSlot, x, y, z);
    }

    @Override
    public int readPublishedBlockBox(
        final int worldSlot,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final int[] outStateIds
    ) {
        Objects.requireNonNull(outStateIds, "outStateIds");
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            return 0;
        }
        final long dx = (long) maxX - minX + 1L;
        final long dy = (long) maxY - minY + 1L;
        final long dz = (long) maxZ - minZ + 1L;
        final long volume = dx * dy * dz;
        if (volume > this.config.maxPublishedAabbReadVoxels || volume > outStateIds.length) {
            throw new IllegalArgumentException(
                "readPublishedBlockBox volume "
                    + volume
                    + " exceeds limit "
                    + Math.min(this.config.maxPublishedAabbReadVoxels, outStateIds.length)
            );
        }
        final PublishedBlockStateProvider provider = this.publishedBlockStateProvider;
        int idx = 0;
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    outStateIds[idx++] =
                        provider == null ? -1 : provider.getPublishedBlockState(worldSlot, x, y, z);
                }
            }
        }
        return idx;
    }

    @Override
    public boolean registerSyncObserver(final KinematicFrameObserver observer) {
        Objects.requireNonNull(observer, "observer");
        if (!isKinematicTelemetryEnabled()) {
            return false;
        }
        synchronized (this.syncObservers) {
            if (this.syncObservers.contains(observer)) {
                return true;
            }
            if (this.syncObservers.size() >= this.config.maxSyncObservers) {
                return false;
            }
            this.syncObservers.add(observer);
            refreshActiveFlag();
            return true;
        }
    }

    @Override
    public boolean unregisterSyncObserver(final KinematicFrameObserver observer) {
        if (observer == null) {
            return false;
        }
        final boolean removed = this.syncObservers.remove(observer);
        if (removed) {
            refreshActiveFlag();
        }
        return removed;
    }

    @Override
    public @Nullable KinematicStreamSubscription openAsyncStream(
        final String consumerId, final StreamFilter filter
    ) {
        Objects.requireNonNull(consumerId, "consumerId");
        Objects.requireNonNull(filter, "filter");
        if (!isKinematicTelemetryEnabled()) {
            return null;
        }
        synchronized (this.asyncSubscriptions) {
            if (this.asyncSubscriptions.size() >= this.config.maxAsyncConsumers) {
                return null;
            }
            final AsyncSubscriptionImpl sub = new AsyncSubscriptionImpl(consumerId, filter);
            this.asyncSubscriptions.add(sub);
            refreshActiveFlag();
            return sub;
        }
    }

    @Override
    public void registerEffectiveCollisionResolver(final EffectiveCollisionResolver resolver) {
        Objects.requireNonNull(resolver, "resolver");
        if (!this.collisionResolvers.contains(resolver)) {
            this.collisionResolvers.add(resolver);
        }
    }

    @Override
    public void unregisterEffectiveCollisionResolver(final EffectiveCollisionResolver resolver) {
        if (resolver != null) {
            this.collisionResolvers.remove(resolver);
        }
    }

    @Override
    public CompletableFuture<ClipTriggerResult> requestClip(final ClipTriggerRequest request) {
        Objects.requireNonNull(request, "request");
        if (!isKinematicTelemetryEnabled()) {
            return CompletableFuture.completedFuture(
                new ClipTriggerResult(
                    ClipTriggerStatus.REJECTED_DISABLED,
                    null,
                    0,
                    "Kinematic telemetry is disabled"
                )
            );
        }
        final ClipTriggerResult result =
            this.clipCoalescer.submit(request, System.currentTimeMillis());
        return CompletableFuture.completedFuture(result);
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            this.kinematicsActive = false;
            this.syncObservers.clear();
            for (final AsyncSubscriptionImpl sub : this.asyncSubscriptions) {
                sub.close();
            }
            this.asyncSubscriptions.clear();
            this.collisionResolvers.clear();
            for (final ActorEntry entry : this.slotToActor.values()) {
                entry.close();
            }
            this.slotToActor.clear();
            this.uuidToSlot.clear();
            this.trackedNonPlayerCount.set(0);
            for (final VoxelDeltaRing ring : this.worldSlotToDeltaRing.values()) {
                ring.close();
            }
            this.worldSlotToDeltaRing.clear();
            this.worldNameToSlot.clear();
            this.clipCoalescer.clear();
            this.tlsFrameScratch.remove();
            this.tlsWatermarkScratch.remove();
            this.tlsImpulseScratch.remove();
            this.tlsAabbScratch.remove();
            this.tlsApiFrameScratch.remove();
            this.slabPool.close();
        }
    }

    private void refreshActiveFlag() {
        this.kinematicsActive =
            this.config.enabled
                && !this.closed.get()
                && (!this.syncObservers.isEmpty()
                    || !this.asyncSubscriptions.isEmpty()
                    || this.clipTriggerPolicyActive);
    }

    private static void copyFrame(
        final io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor src,
        final KinematicFrameCursor dst
    ) {
        dst.sequence = src.sequence;
        dst.arrivalNanoTime = src.arrivalNanoTime;
        dst.serverTick = src.serverTick;
        dst.actorSlotId = src.actorSlotId;
        dst.actorKindCode = src.actorKind;
        dst.frameFlags = src.frameFlags;
        dst.x = src.x;
        dst.y = src.y;
        dst.z = src.z;
        dst.yaw = src.yaw;
        dst.pitch = src.pitch;
        dst.ackedTransactionSeq = src.ackedTransactionSeq;
        dst.rttMicros = src.rttMicros;
        dst.rttJitterMicros = src.rttJitterMicros;
        dst.inputAndPoseMask56 = src.inputAndPoseMask56;
        dst.headYawDelta8 = src.headYawDelta8;
        dst.physicsContextMask64 = src.physicsContextMask64;
        dst.residualDx = src.residualDx;
        dst.residualDy = src.residualDy;
        dst.residualDz = src.residualDz;
        dst.regionMutationSeqLow28 = src.regionMutationSeqLow28;
    }

    private static void copyWatermark(
        final io.github.dailystruggle.anvil.kinematics.TransactionWatermarkCursor src,
        final TransactionWatermarkCursor dst
    ) {
        dst.sequence = src.sequence;
        dst.outboundTransactionSeq = src.outboundTransactionSeq;
        dst.pendingBlockInteractionSeq = src.pendingBlockInteractionSeq;
        dst.regionMutationSeqAtSend = src.regionMutationSeqAtSend;
        dst.watermarkFlags = src.watermarkFlags;
    }

    private static void copyImpulse(
        final io.github.dailystruggle.anvil.kinematics.ImpulseTeleportCursor src,
        final ImpulseTeleportCursor dst
    ) {
        dst.sequence = src.sequence;
        dst.issueNanoTime = src.issueNanoTime;
        dst.serverTick = src.serverTick;
        dst.recordKind = src.recordKind;
        dst.impulseKind = src.impulseKind;
        dst.impulseSeq12 = src.impulseSeq12;
        dst.flags4 = src.flags4;
        dst.outboundTransactionSeq = src.outboundTransactionSeq;
        dst.teleportId = src.teleportId;
        dst.vx = src.vx();
        dst.vy = src.vy();
        dst.vz = src.vz();
        dst.teleportTargetQx = src.teleportTargetQx();
        dst.teleportTargetQy = src.teleportTargetQy();
        dst.teleportTargetQz = src.teleportTargetQz();
        dst.sourceActorSlotId = src.sourceActorSlotId;
        dst.relativeAxisMask = src.relativeAxisMask;
    }

    private static final class ActorEntry implements AutoCloseable {
        final int slotId;
        final UUID uuid;
        final ActorKind kind;
        volatile ActorMetadata metadata;
        final ActorKinematicRing kinematicRing;
        final ActorHitboxRing hitboxRing;
        final @Nullable OutboundTransactionWatermarkRing watermarkRing;
        final ActorImpulseTeleportRing impulseRing;
        volatile int lastAckedTransactionSeq;

        ActorEntry(
            final int slotId,
            final UUID uuid,
            final ActorKind kind,
            final ActorMetadata metadata,
            final ActorKinematicRing kinematicRing,
            final ActorHitboxRing hitboxRing,
            final @Nullable OutboundTransactionWatermarkRing watermarkRing,
            final ActorImpulseTeleportRing impulseRing
        ) {
            this.slotId = slotId;
            this.uuid = uuid;
            this.kind = kind;
            this.metadata = metadata;
            this.kinematicRing = kinematicRing;
            this.hitboxRing = hitboxRing;
            this.watermarkRing = watermarkRing;
            this.impulseRing = impulseRing;
        }

        @Override
        public void close() {
            this.kinematicRing.close();
            if (this.watermarkRing != null) {
                this.watermarkRing.close();
            }
            this.impulseRing.close();
            this.hitboxRing.purge();
        }
    }

    private final class AsyncSubscriptionImpl implements KinematicStreamSubscription {
        private final String consumerId;
        private final StreamFilter filter;
        private final ConcurrentHashMap<Integer, KinematicStreamCursor> cursors =
            new ConcurrentHashMap<>();
        private final AtomicBoolean subClosed = new AtomicBoolean();
        private long lastDropped;
        private long totalDropped;

        AsyncSubscriptionImpl(final String consumerId, final StreamFilter filter) {
            this.consumerId = consumerId;
            this.filter = filter;
        }

        void removeActorCursor(final int actorSlotId) {
            this.cursors.remove(actorSlotId);
        }

        @Override
        public String consumerId() {
            return this.consumerId;
        }

        @Override
        public int drain(
            final KinematicFrameCursor scratch,
            final KinematicFrameVisitor visitor,
            final int maxFrames
        ) {
            Objects.requireNonNull(scratch, "scratch");
            Objects.requireNonNull(visitor, "visitor");
            if (maxFrames <= 0) {
                throw new IllegalArgumentException("maxFrames must be > 0, got " + maxFrames);
            }
            this.lastDropped = 0L;
            if (this.subClosed.get() || GoldLeafKinematicTelemetryService.this.closed.get()) {
                return 0;
            }
            final var nativeScratch = GoldLeafKinematicTelemetryService.this.tlsFrameScratch.get();
            int totalDelivered = 0;
            for (final ActorEntry entry : GoldLeafKinematicTelemetryService.this.slotToActor.values()) {
                if (totalDelivered >= maxFrames) {
                    break;
                }
                if (((this.filter.actorKindMask() >>> entry.kind.code()) & 1) == 0) {
                    continue;
                }
                if (this.filter.singleActorUuid() != null
                    && !this.filter.singleActorUuid().equals(entry.uuid)) {
                    continue;
                }
                final KinematicStreamCursor cursor =
                    this.cursors.computeIfAbsent(
                        entry.slotId, ignored -> new KinematicStreamCursor(entry.kinematicRing, 0L));
                final int remaining = maxFrames - totalDelivered;
                final int got =
                    cursor.drain(
                        nativeScratch,
                        nativeFrame -> {
                            copyFrame(nativeFrame, scratch);
                            visitor.accept(scratch);
                        },
                        remaining
                    );
                totalDelivered += got;
                final long dropped = cursor.lastDroppedFrames();
                if (dropped > 0L) {
                    this.lastDropped += dropped;
                    this.totalDropped += dropped;
                    GoldLeafKinematicTelemetryService.this.consumerDropsTotal.addAndGet(dropped);
                }
            }
            return totalDelivered;
        }

        @Override
        public long lastDroppedFrames() {
            return this.lastDropped;
        }

        @Override
        public long totalDroppedFrames() {
            return this.totalDropped;
        }

        @Override
        public boolean isClosed() {
            return this.subClosed.get();
        }

        @Override
        public void close() {
            if (this.subClosed.compareAndSet(false, true)) {
                this.cursors.clear();
                GoldLeafKinematicTelemetryService.this.asyncSubscriptions.remove(this);
                GoldLeafKinematicTelemetryService.this.refreshActiveFlag();
            }
        }
    }
}
