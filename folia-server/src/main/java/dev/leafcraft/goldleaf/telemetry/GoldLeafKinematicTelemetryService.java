package dev.leafcraft.goldleaf.telemetry;

import dev.leafcraft.goldleaf.audit.GoldLeafClipArchiveService;
import dev.leafcraft.goldleaf.audit.RegionAuditRing;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.kinematics.ActorHitboxRing;
import io.github.dailystruggle.anvil.kinematics.ActorImpulseTeleportRing;
import io.github.dailystruggle.anvil.kinematics.ActorKinematicRing;
import io.github.dailystruggle.anvil.kinematics.CombatExchangeCursor;
import io.github.dailystruggle.anvil.kinematics.CombatExchangeRing;
import io.github.dailystruggle.anvil.kinematics.KinematicFrame80B;
import io.github.dailystruggle.anvil.kinematics.KinematicSlabPool;
import io.github.dailystruggle.anvil.kinematics.KinematicStreamCursor;
import io.github.dailystruggle.anvil.kinematics.OutboundTransactionWatermarkRing;
import io.github.dailystruggle.anvil.kinematics.VoxelDeltaRing;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.papermc.paper.spi.PaperKinematicTelemetrySpi;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    /** Optional off-tick fragment shipper for clustered {@code S_storage} {@code GWAL} {@code 0x04} archival ({@code KTELEM-07}, {@code LCTK-05}). */
    @FunctionalInterface
    public interface ClipFragmentShipper {
        void shipGopFragment(
            UUID clipId,
            int gopIndex,
            long leaseEpoch,
            long startTick,
            long endTick,
            byte[] gopBytes
        ) throws IOException;
    }

    private final GoldLeafConfig.Telemetry.Kinematics config;
    private final KinematicSlabPool slabPool;
    private final CombatExchangeRing combatExchangeRing;
    private final ClipTriggerCoalescer clipCoalescer;
    private final LocalVoxelDeltaService localVoxelDeltaService = new LocalVoxelDeltaService();
    private final NettyKinematicTimingHook nettyTimingHook = new NettyKinematicTimingHook();
    private final HardCollidingVehicleTracker vehicleTracker;
    private final ExecutorService offTickClipExecutor;

    private volatile boolean kinematicsActive;
    private volatile boolean clipTriggerPolicyActive;
    private volatile @Nullable PublishedBlockStateProvider publishedBlockStateProvider;
    private volatile @Nullable GoldLeafClipArchiveService clipArchiveService;
    private volatile @Nullable ClipFragmentShipper clipFragmentShipper;
    private volatile int originNodeId = 1;
    private volatile long activeLeaseEpoch = 1L;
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
        this.combatExchangeRing = new CombatExchangeRing(this.slabPool, config.combatRingSlots);
        final int ringWindowSec = Math.max(1, config.ringSlots / 20);
        this.clipCoalescer =
            new ClipTriggerCoalescer(
                config.clipTriggersPerMinutePerConsumer,
                config.maxConcurrentActiveClips,
                ringWindowSec
            );
        this.vehicleTracker = new HardCollidingVehicleTracker(this);
        this.offTickClipExecutor =
            Executors.newSingleThreadExecutor(
                r -> {
                    final Thread t = new Thread(r, "GoldLeaf-KinematicClip-OffTick");
                    t.setDaemon(true);
                    return t;
                });
        refreshActiveFlag();
    }

    public CombatExchangeRing combatExchangeRing() {
        return this.combatExchangeRing;
    }

    public LocalVoxelDeltaService localVoxelDeltaService() {
        return this.localVoxelDeltaService;
    }

    public NettyKinematicTimingHook nettyTimingHook() {
        return this.nettyTimingHook;
    }

    public HardCollidingVehicleTracker vehicleTracker() {
        return this.vehicleTracker;
    }

    public void setClipArchiveService(final @Nullable GoldLeafClipArchiveService archiveService) {
        this.clipArchiveService = archiveService;
    }

    public void setClipFragmentShipper(final @Nullable ClipFragmentShipper shipper) {
        this.clipFragmentShipper = shipper;
    }

    public void setClusterContext(final int originNodeId, final long leaseEpoch) {
        this.originNodeId = originNodeId;
        this.activeLeaseEpoch = leaseEpoch;
    }

    public void attachRegionAuditRing(final int worldSlot, final RegionAuditRing ring) {
        this.localVoxelDeltaService.attachRegionAuditRing(worldSlot, ring);
    }

    public void detachRegionAuditRing(final int worldSlot, final RegionAuditRing ring) {
        this.localVoxelDeltaService.detachRegionAuditRing(worldSlot, ring);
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
        final int slot = enrollInternal(playerUuid, ActorKind.PLAYER, clientProtocolVersion, clientFlags);
        if (slot > 0) {
            this.nettyTimingHook.attachPlayer(playerUuid);
        }
        return slot;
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
        this.nettyTimingHook.detachPlayer(actorUuid);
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
                this.localVoxelDeltaService.attachStandaloneDeltaRing(slot, ring);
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
            this.localVoxelDeltaService.unregisterWorld(slot);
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

    /**
     * Records an authoritative outbound teleport/setback into {@code ActorImpulseTeleportRing}
     * and immediately purges {@code ActorHitboxRing} so pre-teleport positions cannot be rewound
     * ({@code KTELEM-03}, {@code S-001}).
     */
    public void recordTeleportAndPurgeHitbox(
        final int actorSlotId,
        final long issueNanoTime,
        final long serverTick,
        final int outboundTransactionSeq,
        final int teleportId,
        final int targetQx,
        final int targetQy,
        final int targetQz,
        final int relativeAxisMask
    ) {
        final ActorEntry entry = this.slotToActor.get(actorSlotId);
        if (entry == null) {
            return;
        }
        entry.hitboxRing.purge();
        if (!this.kinematicsActive) {
            return;
        }
        entry.impulseRing.appendTeleport(
            issueNanoTime,
            serverTick,
            0,
            outboundTransactionSeq,
            teleportId,
            targetQx,
            targetQy,
            targetQz,
            0xFFFF,
            relativeAxisMask
        );
    }

    /** Appends a fixed-width {@code 80 B} combat exchange record into {@link CombatExchangeRing} ({@code KTELEM-03}). */
    public long recordCombatExchange(
        final long attackNanoTime,
        final long serverTick,
        final int attackerSlotId,
        final int victimSlotId,
        final int attackerEyeQx,
        final int attackerEyeQy,
        final int attackerEyeQz,
        final long regionMutationSeqLow40,
        final float attackerYaw,
        final float attackerPitch,
        final int rewoundCenterDxQ12,
        final int rewoundCenterDyQ12,
        final int rewoundCenterDzQ12,
        final int rewoundHalfWidthQ12,
        final int rewoundHeightQ12,
        final int attackCooldownScaled,
        final int rayEntryDistQ12,
        final int angularMissMilliDeg,
        final int rewindAppliedMicros,
        final int combatFlags,
        final int kbTransactionSeq,
        final short kbVx,
        final short kbVy,
        final short kbVz,
        final int rangedProjectileKind
    ) {
        if (!this.kinematicsActive) {
            return -1L;
        }
        return this.combatExchangeRing.append(
            attackNanoTime,
            serverTick,
            attackerSlotId,
            victimSlotId,
            attackerEyeQx,
            attackerEyeQy,
            attackerEyeQz,
            regionMutationSeqLow40,
            attackerYaw,
            attackerPitch,
            rewoundCenterDxQ12,
            rewoundCenterDyQ12,
            rewoundCenterDzQ12,
            rewoundHalfWidthQ12,
            rewoundHeightQ12,
            attackCooldownScaled,
            rayEntryDistQ12,
            angularMissMilliDeg,
            rewindAppliedMicros,
            combatFlags,
            kbTransactionSeq,
            kbVx,
            kbVy,
            kbVz,
            rangedProjectileKind
        );
    }

    public boolean readLatestCombatExchange(final CombatExchangeCursor out) {
        return this.combatExchangeRing.readLatest(out);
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
        return this.localVoxelDeltaService.forEachRecentVoxelDelta(
            worldSlot, minX, minY, minZ, maxX, maxY, maxZ, sinceMutationSeq, visitor);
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
        return this.localVoxelDeltaService.resolveEffectiveBlockState(
            actorSlotId, worldSlot, x, y, z, getPublishedBlockState(worldSlot, x, y, z));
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
        this.localVoxelDeltaService.registerEffectiveCollisionResolver(resolver);
    }

    @Override
    public void unregisterEffectiveCollisionResolver(final EffectiveCollisionResolver resolver) {
        this.localVoxelDeltaService.unregisterEffectiveCollisionResolver(resolver);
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
        final long nowMs = System.currentTimeMillis();
        final ClipTriggerResult result = this.clipCoalescer.submit(request, nowMs);
        if ((result.status() == ClipTriggerStatus.STARTED || result.status() == ClipTriggerStatus.COALESCED)
            && result.clipId() != null) {
            final GoldLeafClipArchiveService archive = this.clipArchiveService;
            final ClipFragmentShipper shipper = this.clipFragmentShipper;
            if ((archive != null && archive.isEnabled()) || shipper != null) {
                return CompletableFuture.supplyAsync(
                    () -> {
                        try {
                            flushTier0SlabsToClip(result.clipId(), request, nowMs, archive, shipper);
                        } catch (final IOException ex) {
                            LOGGER.warn(
                                "[GoldLeaf-Clip S-004] Off-tick clip flush failed for clipId={}",
                                result.clipId(),
                                ex
                            );
                        }
                        return result;
                    },
                    this.offTickClipExecutor
                );
            }
        }
        return CompletableFuture.completedFuture(result);
    }

    /**
     * Flushes any retained Tier 0 kinematic frames for {@code actorUuid} before cross-shard handoff
     * ({@code 0x15}/{@code 0x16}), {@code 0x20} cutover, or {@code ELASTIC-06} hibernation and
     * purges local hitbox history ({@code KTELEM-07}, {@code S-002}).
     */
    public void flushActiveClipsAndPurgeForHandoff(final UUID actorUuid) {
        if (actorUuid == null) {
            return;
        }
        final Integer slot = this.uuidToSlot.get(actorUuid);
        if (slot != null) {
            purgeActorHitbox(slot);
        }
        final GoldLeafClipArchiveService archive = this.clipArchiveService;
        final ClipFragmentShipper shipper = this.clipFragmentShipper;
        if (slot != null && ((archive != null && archive.isEnabled()) || shipper != null)) {
            final ClipTriggerRequest handoffReq =
                new ClipTriggerRequest(
                    "handoff-flush",
                    "goldleaf-shard",
                    actorUuid,
                    List.of(),
                    16,
                    15,
                    0,
                    "lossless-forensic",
                    "handoff-flush"
                );
            try {
                flushTier0SlabsToClip(
                    UUID.randomUUID(), handoffReq, System.currentTimeMillis(), archive, shipper);
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Clip S-004] Pre-handoff clip fragment flush failed for {}",
                    actorUuid,
                    ex
                );
            }
        }
    }

    private void flushTier0SlabsToClip(
        final UUID clipId,
        final ClipTriggerRequest request,
        final long endWallMs,
        final @Nullable GoldLeafClipArchiveService archive,
        final @Nullable ClipFragmentShipper shipper
    ) throws IOException {
        final List<UUID> actorUuids = new ArrayList<>();
        actorUuids.add(request.anchorActorUuid());
        for (final UUID extra : request.optionalExtraActors()) {
            if (!actorUuids.contains(extra)) {
                actorUuids.add(extra);
            }
        }
        final int gopTicks =
            archive != null && archive.config() != null ? archive.config().gopTicks : LctkFormat.DEFAULT_GOP_TICKS;
        final LctkFormat.FidelityMode fidelity =
            "quantized-replay".equalsIgnoreCase(request.fidelityMode())
                ? LctkFormat.FidelityMode.QUANTIZED_REPLAY
                : LctkFormat.FidelityMode.LOSSLESS_FORENSIC;

        final List<LctkClipWriter.ActorManifestEntry> manifest = new ArrayList<>();
        final List<LctkOffHeapGopView.ActorGopInput> gopInputs = new ArrayList<>();
        final var frameScratch = new io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor();
        double anchorX = 0.0;
        double anchorY = 64.0;
        double anchorZ = 0.0;
        long startTick = 0L;
        boolean anchorSet = false;

        for (final UUID uuid : actorUuids) {
            final Integer slot = this.uuidToSlot.get(uuid);
            if (slot == null) {
                continue;
            }
            final ActorEntry entry = this.slotToActor.get(slot);
            if (entry == null) {
                continue;
            }
            final long writeSeq = entry.kinematicRing.writeSequence();
            final long minSeq = entry.kinematicRing.minAvailableSequence();
            if (writeSeq <= minSeq) {
                continue;
            }
            final long readStart = Math.max(minSeq, writeSeq - gopTicks);
            final List<LctkOffHeapGopView.ActorTickInput> ticks = new ArrayList<>(gopTicks);
            for (long seq = readStart; seq < writeSeq; seq++) {
                if (entry.kinematicRing.tryReadSequence(seq, frameScratch) == 1) {
                    if (!anchorSet) {
                        anchorX = frameScratch.x;
                        anchorY = frameScratch.y;
                        anchorZ = frameScratch.z;
                        startTick = frameScratch.serverTick;
                        anchorSet = true;
                    }
                    ticks.add(
                        new LctkOffHeapGopView.ActorTickInput(
                            frameScratch.arrivalNanoTime,
                            frameScratch.actorKind,
                            frameScratch.frameFlags,
                            frameScratch.x,
                            frameScratch.y,
                            frameScratch.z,
                            frameScratch.yaw,
                            frameScratch.pitch,
                            frameScratch.ackedTransactionSeq,
                            frameScratch.rttMicros,
                            frameScratch.rttJitterMicros,
                            frameScratch.inputAndPoseMask56,
                            frameScratch.headYawDelta8,
                            frameScratch.physicsContextMask64
                        )
                    );
                }
            }
            if (ticks.isEmpty()) {
                continue;
            }
            // Pad to power-of-two gopTicks with the last frame so the sealed GOP stays fixed-width.
            final var lastTick = ticks.get(ticks.size() - 1);
            while (ticks.size() < gopTicks) {
                ticks.add(lastTick);
            }
            final ActorMetadata meta = entry.metadata;
            manifest.add(
                new LctkClipWriter.ActorManifestEntry(
                    entry.slotId,
                    entry.uuid,
                    entry.kind.code(),
                    entry.uuid.toString().substring(0, 8),
                    meta.clientProtocolVersion(),
                    meta.clientFlags(),
                    0.15f
                )
            );
            gopInputs.add(new LctkOffHeapGopView.ActorGopInput(entry.slotId, 0.15f, ticks));
        }

        if (gopInputs.isEmpty()) {
            return;
        }
        final ByteBuffer gop0 =
            LctkOffHeapGopView.encodeGopDirect(
                0,
                startTick,
                gopTicks,
                fidelity,
                anchorX,
                anchorY,
                anchorZ,
                gopInputs,
                List.of(),
                List.of(),
                List.of(),
                List.of()
            );
        if (shipper != null) {
            final byte[] raw = new byte[gop0.remaining()];
            gop0.duplicate().get(raw);
            shipper.shipGopFragment(
                clipId, 0, this.activeLeaseEpoch, startTick, startTick + gopTicks - 1L, raw);
        }
        if (archive != null && archive.isEnabled()) {
            final long trackMask =
                LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D)
                    | LctkFormat.trackBit(LctkFormat.TRACK_ROTATION_GCD)
                    | LctkFormat.trackBit(LctkFormat.TRACK_INPUT_STATE)
                    | (fidelity == LctkFormat.FidelityMode.LOSSLESS_FORENSIC
                        ? LctkFormat.trackBit(LctkFormat.TRACK_POSE_EXACT_RESIDUAL)
                        : 0L);
            final LctkClipWriter.WorldLinkDescriptor link =
                new LctkClipWriter.WorldLinkDescriptor(
                    "minecraft:overworld",
                    ((int) Math.floor(anchorX)) >> 4,
                    ((int) Math.floor(anchorZ)) >> 4,
                    ((int) Math.floor(anchorX)) >> 4,
                    ((int) Math.floor(anchorZ)) >> 4,
                    this.activeLeaseEpoch,
                    startTick,
                    startTick + gopTicks - 1L,
                    0L,
                    0L
                );
            final List<LctkClipWriter.ChapterMarker> markers =
                request.annotationTag().isEmpty()
                    ? List.of()
                    : List.of(
                        new LctkClipWriter.ChapterMarker(
                            startTick,
                            0,
                            1,
                            manifest.get(0).actorSlotId(),
                            request.annotationTag().hashCode() & 0x7FFF_FFFF));
            final long startWallMs = Math.max(0L, endWallMs - (gopTicks * 50L));
            archive.archiveClipOffTick(
                clipId,
                this.originNodeId,
                this.activeLeaseEpoch,
                startWallMs,
                endWallMs,
                fidelity,
                gopTicks,
                trackMask,
                manifest,
                link,
                List.of(gop0),
                markers,
                false
            );
        }
    }

    @Override
    public CompletableFuture<List<ClipDataSummary>> listClipsAsync() {
        final GoldLeafClipArchiveService archive = this.clipArchiveService;
        if (archive == null || !archive.isEnabled() || this.closed.get()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(
            () -> {
                try {
                    final List<GoldLeafClipArchiveService.ClipSummary> raw = archive.listClips();
                    final List<ClipDataSummary> out = new ArrayList<>(raw.size());
                    for (final GoldLeafClipArchiveService.ClipSummary s : raw) {
                        out.add(toApiSummary(s));
                    }
                    return List.copyOf(out);
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Clip S-004] listClipsAsync failed", ex);
                    return List.of();
                }
            },
            this.offTickClipExecutor
        );
    }

    @Override
    public CompletableFuture<@Nullable ClipDataHandle> openClipDataAsync(final UUID clipId) {
        Objects.requireNonNull(clipId, "clipId");
        final GoldLeafClipArchiveService archive = this.clipArchiveService;
        if (archive == null || !archive.isEnabled() || this.closed.get()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.supplyAsync(
            () -> {
                try {
                    final GoldLeafClipArchiveService.ClipSummary s = archive.summaryFor(clipId);
                    if (s == null) {
                        return null;
                    }
                    return new ClipDataHandle(s.clipId(), s.path(), toApiSummary(s));
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Clip S-004] openClipDataAsync failed for {}", clipId, ex);
                    return null;
                }
            },
            this.offTickClipExecutor
        );
    }

    @Override
    public CompletableFuture<@Nullable ClipDataSummary> pinClipAsync(final UUID clipId) {
        Objects.requireNonNull(clipId, "clipId");
        final GoldLeafClipArchiveService archive = this.clipArchiveService;
        if (archive == null || !archive.isEnabled() || this.closed.get()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.supplyAsync(
            () -> {
                try {
                    archive.pinClip(clipId, null, null, false);
                    final GoldLeafClipArchiveService.ClipSummary s = archive.summaryFor(clipId);
                    return s == null ? null : toApiSummary(s);
                } catch (final IOException | IllegalArgumentException ex) {
                    LOGGER.warn("[GoldLeaf-Clip S-004] pinClipAsync failed for {}", clipId, ex);
                    return null;
                }
            },
            this.offTickClipExecutor
        );
    }

    private static ClipDataSummary toApiSummary(final GoldLeafClipArchiveService.ClipSummary s) {
        return new ClipDataSummary(
            s.clipId(),
            s.pinned(),
            s.sizeBytes(),
            s.startWallMs(),
            s.endWallMs(),
            s.fidelityMode().name(),
            s.worldMode().name(),
            s.gopCount(),
            s.actorCount()
        );
    }

    /** Creates the Layer 1 {@link PaperKinematicTelemetrySpi.Provider} adapter backed by this service. */
    public PaperKinematicTelemetrySpi.Provider asSpiProvider(
        final @Nullable PublishedTier1BlockReader blockReader
    ) {
        return new PaperKinematicTelemetrySpi.Provider() {
            @Override
            public boolean isActive() {
                return GoldLeafKinematicTelemetryService.this.kinematicsActive;
            }

            @Override
            public void onPlayerJoin(
                final UUID playerUuid, final int clientProtocolVersion, final int clientFlags
            ) {
                enrollPlayer(playerUuid, clientProtocolVersion, clientFlags);
            }

            @Override
            public void onPlayerDisconnect(final UUID playerUuid) {
                GoldLeafVirtualActorPacketService.global().onViewerDisconnect(playerUuid);
                flushActiveClipsAndPurgeForHandoff(playerUuid);
                unenrollActor(playerUuid);
            }

            @Override
            public void onEntityRemoved(final UUID entityUuid) {
                GoldLeafKinematicTelemetryService.this.vehicleTracker.onEntityRemoved(entityUuid);
                unenrollActor(entityUuid);
            }

            @Override
            public void onWorldLoad(final String worldId, final int minSectionY) {
                final int wSlot = registerWorld(worldId);
                if (wSlot > 0 && blockReader != null) {
                    blockReader.bindWorld(wSlot, worldId, minSectionY);
                }
            }

            @Override
            public void onWorldUnload(final String worldId) {
                final int wSlot = worldSlotFor(worldId);
                if (wSlot > 0 && blockReader != null) {
                    blockReader.unbindWorld(wSlot);
                }
                unregisterWorld(worldId);
            }

            @Override
            public void onInboundPacketArrival(
                final UUID playerUuid,
                final long arrivalNanoTime,
                final int ackedTransactionSeq,
                final int rttMicros,
                final int rttJitterMicros
            ) {
                GoldLeafKinematicTelemetryService.this.nettyTimingHook.onInboundPacketArrival(
                    playerUuid, arrivalNanoTime, ackedTransactionSeq, rttMicros, rttJitterMicros);
            }

            @Override
            public void onOutboundTransactionSent(
                final UUID playerUuid,
                final int outboundTransactionSeq,
                final int pendingBlockInteractionSeq,
                final long regionMutationSeqAtSend,
                final int watermarkFlags
            ) {
                GoldLeafKinematicTelemetryService.this.nettyTimingHook.onOutboundTransactionSent(
                    GoldLeafKinematicTelemetryService.this,
                    playerUuid,
                    outboundTransactionSeq,
                    pendingBlockInteractionSeq,
                    regionMutationSeqAtSend,
                    watermarkFlags
                );
            }

            @Override
            public void onPlayerMoveCapture(
                final UUID playerUuid,
                final long serverTick,
                final int frameFlags,
                final double x,
                final double y,
                final double z,
                final float yaw,
                final float pitch,
                final long inputAndPoseMask56,
                final byte headYawDelta8,
                final long physicsContextMask64,
                final int residualDx,
                final int residualDy,
                final int residualDz,
                final int regionMutationSeqLow28
            ) {
                final int slot = actorSlotFor(playerUuid);
                if (slot <= 0) {
                    return;
                }
                final NettyKinematicTimingHook.NettyTimingSlot timing =
                    GoldLeafKinematicTelemetryService.this.nettyTimingHook.slotFor(playerUuid);
                final long arrivalNs =
                    timing != null && timing.lastArrivalNanoTime() > 0L
                        ? timing.lastArrivalNanoTime()
                        : System.nanoTime();
                final int ackedTx = timing != null ? timing.lastAckedTransactionSeq() : 0;
                final int rttUs = timing != null ? timing.rttMicros() : 0;
                final int jitterUs = timing != null ? timing.rttJitterMicros() : 0;
                recordKinematicFrame(
                    slot,
                    arrivalNs,
                    serverTick,
                    frameFlags,
                    x,
                    y,
                    z,
                    yaw,
                    pitch,
                    ackedTx,
                    rttUs,
                    jitterUs,
                    inputAndPoseMask56,
                    headYawDelta8,
                    physicsContextMask64,
                    residualDx,
                    residualDy,
                    residualDz,
                    regionMutationSeqLow28
                );
            }

            @Override
            public void onHitboxSample(
                final UUID actorUuid,
                final long sampleNanoTime,
                final double minX,
                final double minY,
                final double minZ,
                final double maxX,
                final double maxY,
                final double maxZ
            ) {
                final int slot = actorSlotFor(actorUuid);
                if (slot > 0) {
                    recordHitboxSample(slot, sampleNanoTime, minX, minY, minZ, maxX, maxY, maxZ);
                }
            }

            @Override
            public void onSetbackOrTeleport(
                final UUID actorUuid,
                final long issueNanoTime,
                final long serverTick,
                final int outboundTransactionSeq,
                final int teleportId,
                final int targetQx,
                final int targetQy,
                final int targetQz,
                final int relativeAxisMask
            ) {
                final int slot = actorSlotFor(actorUuid);
                if (slot > 0) {
                    recordTeleportAndPurgeHitbox(
                        slot,
                        issueNanoTime,
                        serverTick,
                        outboundTransactionSeq,
                        teleportId,
                        targetQx,
                        targetQy,
                        targetQz,
                        relativeAxisMask
                    );
                }
            }

            @Override
            public void onVelocityImpulse(
                final UUID actorUuid,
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
                final int slot = actorSlotFor(actorUuid);
                if (slot > 0) {
                    recordImpulse(
                        slot,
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

            @Override
            public void onCombatExchange(
                final long attackNanoTime,
                final long serverTick,
                final UUID attackerUuid,
                final UUID victimUuid,
                final int attackerEyeQx,
                final int attackerEyeQy,
                final int attackerEyeQz,
                final long regionMutationSeqLow40,
                final float attackerYaw,
                final float attackerPitch,
                final int rewoundCenterDxQ12,
                final int rewoundCenterDyQ12,
                final int rewoundCenterDzQ12,
                final int rewoundHalfWidthQ12,
                final int rewoundHeightQ12,
                final int attackCooldownScaled,
                final int rayEntryDistQ12,
                final int angularMissMilliDeg,
                final int rewindAppliedMicros,
                final int combatFlags,
                final int kbTransactionSeq,
                final short kbVx,
                final short kbVy,
                final short kbVz,
                final int rangedProjectileKind
            ) {
                final int attackerSlot = actorSlotFor(attackerUuid);
                final int victimSlot = actorSlotFor(victimUuid);
                if (attackerSlot > 0 && victimSlot > 0) {
                    recordCombatExchange(
                        attackNanoTime,
                        serverTick,
                        attackerSlot,
                        victimSlot,
                        attackerEyeQx,
                        attackerEyeQy,
                        attackerEyeQz,
                        regionMutationSeqLow40,
                        attackerYaw,
                        attackerPitch,
                        rewoundCenterDxQ12,
                        rewoundCenterDyQ12,
                        rewoundCenterDzQ12,
                        rewoundHalfWidthQ12,
                        rewoundHeightQ12,
                        attackCooldownScaled,
                        rayEntryDistQ12,
                        angularMissMilliDeg,
                        rewindAppliedMicros,
                        combatFlags,
                        kbTransactionSeq,
                        kbVx,
                        kbVy,
                        kbVz,
                        rangedProjectileKind
                    );
                }
            }

            @Override
            public void onNearbyHardCollidingVehicle(
                final UUID vehicleUuid,
                final double distanceSq,
                final long sampleNanoTime,
                final double minX,
                final double minY,
                final double minZ,
                final double maxX,
                final double maxY,
                final double maxZ
            ) {
                GoldLeafKinematicTelemetryService.this.vehicleTracker.observeVehicle(
                    vehicleUuid, distanceSq, sampleNanoTime, minX, minY, minZ, maxX, maxY, maxZ);
            }

            @Override
            public void onVoxelDelta(
                final String worldId,
                final long serverTick,
                final int x,
                final int y,
                final int z,
                final int oldStateId,
                final int newStateId,
                final int flags
            ) {
                final int wSlot = worldSlotFor(worldId);
                if (wSlot > 0) {
                    recordVoxelDelta(wSlot, serverTick, x, y, z, oldStateId, newStateId, flags);
                }
            }
        };
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            this.kinematicsActive = false;
            PaperKinematicTelemetrySpi.refreshActive();
            this.syncObservers.clear();
            for (final AsyncSubscriptionImpl sub : this.asyncSubscriptions) {
                sub.close();
            }
            this.asyncSubscriptions.clear();
            this.vehicleTracker.close();
            this.nettyTimingHook.close();
            this.localVoxelDeltaService.clear();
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
            this.combatExchangeRing.close();
            this.offTickClipExecutor.shutdownNow();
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
        PaperKinematicTelemetrySpi.refreshActive();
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
