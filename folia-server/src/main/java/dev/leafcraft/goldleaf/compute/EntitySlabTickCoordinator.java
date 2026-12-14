package dev.leafcraft.goldleaf.compute;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Folia region-thread-local coordinator wiring {@link ServerLevel#tick} into a persistent
 * write-through {@link RegionEntitySlabState} and double-buffered {@link EntityComputeSlab}
 * ({@code goldleaf-ADR-008}, {@code goldleaf-ADR-027}).
 *
 * <p>Disabled by default ({@code entities.gpu-acceleration: false}) with a
 * single volatile policy check and zero allocations. When enabled, tick-start performs zero
 * Java entity iteration: it copies {@code nEntities * 32} contiguous bytes from the region's
 * write-through {@link RegionEntitySlabState#liveIn()} into an {@code IDLE} pinned buffer,
 * writes up to 128 local players, and enqueues 1 non-blocking 3-stage async GPU dispatch
 * (spatial hash clear + build + fused {@code K2+K3}).</p>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-027, goldleaf-ADR-028, goldleaf-ADR-029, goldleaf-ADR-049
 * @trace F-001, S-001, S-002, S-004, S-005, TICKLESS-06
 */
@NullMarked
public final class EntitySlabTickCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(EntitySlabTickCoordinator.class);
    private static final float TELEPORT_GUARD_DIST = 1.0f;

    private static final ConcurrentHashMap<Thread, RegionSlabContext> ALL_CONTEXTS = new ConcurrentHashMap<>();
    private static final AtomicBoolean SHUTDOWN_HOOK_REGISTERED = new AtomicBoolean(false);
    private static final AtomicBoolean EVER_ACTIVATED = new AtomicBoolean(false);
    private static final ThreadLocal<RegionSlabContext> THREAD_CONTEXT = ThreadLocal.withInitial(() -> {
        final RegionSlabContext ctx = new RegionSlabContext();
        ALL_CONTEXTS.put(Thread.currentThread(), ctx);
        if (SHUTDOWN_HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(EntitySlabTickCoordinator::shutdownAll, "GoldLeaf-EntitySlab-Shutdown"));
        }
        return ctx;
    });

    private static final AtomicLong TOTAL_GPU_DISPATCHES = new AtomicLong(0L);
    private static final AtomicLong TOTAL_CPU_DISPATCHES = new AtomicLong(0L);
    private static final AtomicLong TOTAL_GPU_IN_FLIGHT_SKIPS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K2_PUSH_CHECKS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K2_PUSH_SKIPS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K2_GPU_PUSH_APPLIED = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K3A_DESPAWN_SKIPS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_OVERFLOW_TICKS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_OVERFLOW_AI_CHECKS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_OVERFLOW_AI_SKIPS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_OVERFLOW_FARM_EXEMPTS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_OVERFLOW_K3A_HITS = new AtomicLong(0L);
    private static final AtomicBoolean LOGGED_FIRST_SPILL = new AtomicBoolean(false);

    private EntitySlabTickCoordinator() {
    }

    public static final class RegionSlabContext {
        @Nullable EntityComputeSlab slab;
        @Nullable RegionEntitySlabState activeSlabState;
        int slabCapacity;
        boolean slabAllowGpu;
        int nextWriteBuf;
        int activeBuf = -1;
        boolean resultsReady;
        boolean canUseGpuPush;
        int entityCount;
        int playerCount;
        boolean playersValidForDespawn;
        long tickStartNanos;
        boolean overflowDabActive;
        boolean k4OverflowActive;
        EntityOverflowGovernor.State overflowState = EntityOverflowGovernor.State.NORMAL;
        int overflowStartDistance = 16;
        int overflowMaxTickInterval = 8;
        @Nullable List<ServerPlayer> activePlayers;
        final GoldLeafWorkloadArbiter.@Nullable Lease[] bufferLeases = new GoldLeafWorkloadArbiter.Lease[2];
        final NativeComputeRing.@Nullable AsyncWaveLease[] bufferWaveLeases = new NativeComputeRing.AsyncWaveLease[2];
        // Strictly thread-confined (ThreadLocal) per-tick counters flushed once per tick to static AtomicLongs (DSN-1).
        long tickK2PushChecks;
        long tickK2PushSkips;
        long tickK2GpuPushApplied;
        long tickK3aDespawnSkips;
        long tickOverflowAiChecks;
        long tickOverflowAiSkips;
        long tickOverflowFarmExempts;
        long tickOverflowK3aHits;

        RegionSlabContext() {
        }

        void flushTickCounters() {
            if (this.tickK2PushChecks != 0L) {
                TOTAL_K2_PUSH_CHECKS.addAndGet(this.tickK2PushChecks);
                this.tickK2PushChecks = 0L;
            }
            if (this.tickK2PushSkips != 0L) {
                TOTAL_K2_PUSH_SKIPS.addAndGet(this.tickK2PushSkips);
                this.tickK2PushSkips = 0L;
            }
            if (this.tickK2GpuPushApplied != 0L) {
                TOTAL_K2_GPU_PUSH_APPLIED.addAndGet(this.tickK2GpuPushApplied);
                this.tickK2GpuPushApplied = 0L;
            }
            if (this.tickK3aDespawnSkips != 0L) {
                TOTAL_K3A_DESPAWN_SKIPS.addAndGet(this.tickK3aDespawnSkips);
                this.tickK3aDespawnSkips = 0L;
            }
            if (this.tickOverflowAiChecks != 0L) {
                TOTAL_OVERFLOW_AI_CHECKS.addAndGet(this.tickOverflowAiChecks);
                this.tickOverflowAiChecks = 0L;
            }
            if (this.tickOverflowAiSkips != 0L) {
                TOTAL_OVERFLOW_AI_SKIPS.addAndGet(this.tickOverflowAiSkips);
                this.tickOverflowAiSkips = 0L;
            }
            if (this.tickOverflowFarmExempts != 0L) {
                TOTAL_OVERFLOW_FARM_EXEMPTS.addAndGet(this.tickOverflowFarmExempts);
                this.tickOverflowFarmExempts = 0L;
            }
            if (this.tickOverflowK3aHits != 0L) {
                TOTAL_OVERFLOW_K3A_HITS.addAndGet(this.tickOverflowK3aHits);
                this.tickOverflowK3aHits = 0L;
            }
        }

        void releaseLease(final int bufIdx) {
            final GoldLeafWorkloadArbiter.Lease lease = this.bufferLeases[bufIdx];
            final NativeComputeRing.AsyncWaveLease waveLease = this.bufferWaveLeases[bufIdx];
            this.bufferLeases[bufIdx] = null;
            this.bufferWaveLeases[bufIdx] = null;
            try {
                if (waveLease != null) {
                    waveLease.close();
                }
            } finally {
                if (lease != null) {
                    lease.close();
                }
            }
        }

        EntityComputeSlab ensureSlab(final int capacity, final boolean allowGpu) {
            if (this.slab != null && !this.slab.isClosed()
                && this.slabCapacity == capacity && this.slabAllowGpu == allowGpu) {
                return this.slab;
            }
            this.releaseLease(0);
            this.releaseLease(1);
            if (this.slab != null) {
                this.slab.close();
            }
            this.slab = new EntityComputeSlab(capacity, allowGpu);
            this.slabCapacity = capacity;
            this.slabAllowGpu = allowGpu;
            this.nextWriteBuf = 0;
            this.activeBuf = -1;
            this.resultsReady = false;
            return this.slab;
        }

        void close() {
            this.releaseLease(0);
            this.releaseLease(1);
            if (this.slab != null) {
                this.slab.close();
                this.slab = null;
            }
            this.activeSlabState = null;
            this.activeBuf = -1;
            this.resultsReady = false;
        }
    }

    /**
     * Releases all thread-local slabs and region write-through states on server shutdown ({@code S-002}).
     */
    public static void shutdownAll() {
        final long gpu = TOTAL_GPU_DISPATCHES.get();
        final long cpu = TOTAL_CPU_DISPATCHES.get();
        final long ovfTicks = TOTAL_OVERFLOW_TICKS.get();
        final long k4Calls = K4PathPlanner.totalCalls();
        final long poiNegHits = AcquirePoiReachabilityCache.totalHits();
        final long poiNegStores = AcquirePoiReachabilityCache.totalStores();
        final long trackerEval = RegionEntityTrackerSlab.totalBatchEvaluated();
        final long trackerSkips = RegionEntityTrackerSlab.totalFastPathSkips();
        if (gpu > 0L || cpu > 0L || ovfTicks > 0L || k4Calls > 0L || poiNegHits > 0L || poiNegStores > 0L || trackerEval > 0L) {
            LOGGER.info(
                "[GoldLeaf-EntitySlab] shutdown summary: gpuDispatches={} cpuDispatches={} gpuInFlightSkips={} k2ZeroSkips={} k2GpuPushApplied={} k2TotalChecks={} k3aDespawnSkips={} overflowTicks={} overflowAiChecks={} overflowAiSkips={} overflowFarmExempts={} overflowK3aHits={} k4Calls={} k4Hits={} k4FarmExempts={} k4StuckFallbacks={} k4BlockedFallbacks={} k4Steps={} k4Int8Tier={} k4CpuSimd={} k4Gpu={} k4Npu={} k4Java={} poiNegCacheHits={} poiNegCacheStores={} trackerBatchEval={} trackerFastSkips={}",
                gpu,
                cpu,
                TOTAL_GPU_IN_FLIGHT_SKIPS.get(),
                TOTAL_K2_PUSH_SKIPS.get(),
                TOTAL_K2_GPU_PUSH_APPLIED.get(),
                TOTAL_K2_PUSH_CHECKS.get(),
                TOTAL_K3A_DESPAWN_SKIPS.get(),
                ovfTicks,
                TOTAL_OVERFLOW_AI_CHECKS.get(),
                TOTAL_OVERFLOW_AI_SKIPS.get(),
                TOTAL_OVERFLOW_FARM_EXEMPTS.get(),
                TOTAL_OVERFLOW_K3A_HITS.get(),
                k4Calls,
                K4PathPlanner.totalHits(),
                K4PathPlanner.totalFarmExempts(),
                K4PathPlanner.totalStuckFallbacks(),
                K4PathPlanner.totalBlockedFallbacks(),
                K4PathPlanner.totalStepsEmitted(),
                K4PathPlanner.activeInt8TierName(),
                K4PathPlanner.totalCpuSimdEvals(),
                K4PathPlanner.totalGpuEvals(),
                K4PathPlanner.totalNpuEvals(),
                K4PathPlanner.totalJavaEvals(),
                poiNegHits,
                poiNegStores,
                trackerEval,
                trackerSkips
            );
        }
        for (final RegionSlabContext ctx : ALL_CONTEXTS.values()) {
            ctx.close();
        }
        ALL_CONTEXTS.clear();
        THREAD_CONTEXT.remove();
        EVER_ACTIVATED.set(false);
        RegionEntitySlabState.shutdownAll();
        RegionEntityTrackerSlab.shutdownAll();
        K4PathPlanner.shutdownAll();
    }

    static int activeContextCountForTest() {
        return ALL_CONTEXTS.size();
    }

    static boolean isEverActivatedForTest() {
        return EVER_ACTIVATED.get();
    }

    public static long totalGpuDispatches() {
        return TOTAL_GPU_DISPATCHES.get();
    }

    public static long totalCpuDispatches() {
        return TOTAL_CPU_DISPATCHES.get();
    }

    public static long totalGpuInFlightSkips() {
        return TOTAL_GPU_IN_FLIGHT_SKIPS.get();
    }

    public static boolean isEnabled() {
        return GoldLeafWorkloadArbiter.global().currentPolicy().entitySlabOffloadEnabled();
    }

    /**
     * Called at the start of {@link ServerLevel#tick} before block/fluid/raid/chunkSource ticks.
     * Performs zero per-tick entity iteration in steady state: copies {@code nEntities * 32}
     * bytes from the write-through {@link RegionEntitySlabState#liveIn()} and fires a single
     * non-blocking async GPU dispatch (or Tier-1 C11 CPU fallback).
     */
    public static boolean isRegionK4OverflowActive() {
        if (!EVER_ACTIVATED.get()) {
            return false;
        }
        return THREAD_CONTEXT.get().k4OverflowActive;
    }

    public static void beginRegionTick(
        final ServerLevel level,
        final io.papermc.paper.threadedregions.RegionizedWorldData regionizedWorldData
    ) {
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = GoldLeafWorkloadArbiter.global().currentPolicy();
        final boolean slabEnabled = policy.entitySlabOffloadEnabled();
        final boolean overflowEnabled = policy.entityOverflowDabEnabled();
        final boolean k4Enabled = policy.entityK4PathEnabled();
        if (!slabEnabled && !overflowEnabled && !k4Enabled) {
            return;
        }
        EVER_ACTIVATED.compareAndSet(false, true);
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        ctx.resultsReady = false;
        ctx.activeBuf = -1;
        ctx.activeSlabState = null;
        ctx.entityCount = 0;
        ctx.playersValidForDespawn = false;
        ctx.canUseGpuPush = false;
        if (overflowEnabled || k4Enabled) {
            ctx.tickStartNanos = System.nanoTime();
            ctx.overflowState = dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.OVERFLOW_GOVERNOR.get(regionizedWorldData).state();
            ctx.overflowDabActive = overflowEnabled
                && (ctx.overflowState == EntityOverflowGovernor.State.HARD_OVERFLOW
                    || ctx.overflowState == EntityOverflowGovernor.State.EMERGENCY);
            ctx.k4OverflowActive = k4Enabled && ctx.overflowState != EntityOverflowGovernor.State.NORMAL;
            ctx.overflowStartDistance = policy.entityOverflowStartDistance();
            ctx.overflowMaxTickInterval = policy.entityOverflowMaxTickInterval();
            ctx.activePlayers = ctx.overflowDabActive ? regionizedWorldData.getLocalPlayers() : null;
            if (ctx.overflowDabActive) {
                TOTAL_OVERFLOW_TICKS.incrementAndGet();
            }
        } else {
            ctx.tickStartNanos = 0L;
            ctx.overflowDabActive = false;
            ctx.k4OverflowActive = false;
            ctx.overflowState = EntityOverflowGovernor.State.NORMAL;
            ctx.activePlayers = null;
        }
        if (!slabEnabled) {
            return;
        }

        // Reclaim any buffer that completed asynchronously after a previous tick skipped it.
        if (ctx.slab != null && !ctx.slab.isClosed()) {
            for (int b = 0; b < 2; b++) {
                if (ctx.slab.bufferState(b) == EntityComputeSlab.STATE_GPU_IN_FLIGHT) {
                    if (ctx.slab.pollGpuComplete(b) != 0) {
                        ctx.releaseLease(b);
                        ctx.slab.releaseBufferToIdle(b);
                    }
                } else if (ctx.slab.bufferState(b) == EntityComputeSlab.STATE_READY) {
                    ctx.releaseLease(b);
                    ctx.slab.releaseBufferToIdle(b);
                }
            }
        }

        final int minEntities = policy.entitySlabMinEntities();
        final int maxCap = policy.entitySlabMaxCapacity();

        RegionEntitySlabState slabState = dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.ENTITY_SLAB_STATE.get(regionizedWorldData);
        if (slabState == null || slabState.isClosed() || slabState.capacity() < maxCap) {
            if (slabState != null) {
                slabState.detachAll();
            }
            slabState = new RegionEntitySlabState(maxCap);
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.ENTITY_SLAB_STATE.set(regionizedWorldData, slabState);
        }
        if (slabState.needsFullSync()) {
            slabState.syncAllFrom(regionizedWorldData);
        }

        final int nEntities = slabState.count();
        if (nEntities < minEntities) {
            return;
        }

        final boolean allowGpu = !"cpu".equals(policy.entitySlabBackend());
        final EntityComputeSlab slab = ctx.ensureSlab(maxCap, allowGpu);

        int writeBuf = ctx.nextWriteBuf;
        if (!slab.tryAcquireForWrite(writeBuf)) {
            writeBuf = 1 - writeBuf;
            if (!slab.tryAcquireForWrite(writeBuf)) {
                return;
            }
        }
        final int buf = writeBuf;
        ctx.nextWriteBuf = 1 - buf;

        // Single contiguous off-heap memcpy of only active entities (~60 KB @ N=1,900, ~2 us).
        slab.copyEntitiesFromLive(buf, slabState.liveIn(), nEntities);

        final List<ServerPlayer> localPlayers = regionizedWorldData.getLocalPlayers();
        int nPlayers = 0;
        boolean allAffectSpawning = true;
        for (int p = 0, len = localPlayers.size(); p < len; p++) {
            final ServerPlayer sp = localPlayers.get(p);
            if (EntitySelector.PLAYER_AFFECTS_SPAWNING.test(sp)) {
                if (nPlayers < EntityComputeSlab.MAX_PLAYERS) {
                    slab.writePlayer(buf, nEntities, nPlayers, (float) sp.getX(), (float) sp.getY(), (float) sp.getZ());
                    nPlayers++;
                } else {
                    allAffectSpawning = false;
                }
            }
        }
        ctx.playerCount = nPlayers;
        ctx.playersValidForDespawn = allAffectSpawning && nPlayers > 0;
        ctx.entityCount = nEntities;
        ctx.activeSlabState = slabState;

        final boolean hasCollideEventListeners =
            io.papermc.paper.event.entity.EntityCollideWithEntityEvent.getHandlerList().getRegisteredListeners().length != 0;
        final boolean onlyPlayersCollide = level.paperConfig().collisions.onlyPlayersCollide;
        ctx.canUseGpuPush = !hasCollideEventListeners && !onlyPlayersCollide;

        int baseMode = EntityComputeSlab.MODE_K3 | EntityComputeSlab.MODE_K3_FILTER_MOBS;
        if (ctx.canUseGpuPush) {
            baseMode |= EntityComputeSlab.MODE_K2;
        }
        if (slabState.hasOversized()) {
            baseMode |= EntityComputeSlab.MODE_REGION_HAS_OVERSIZED;
        }
        final int maxCollisions = Math.max(1, Math.min(255, level.paperConfig().collisions.maxEntityCollisions));
        final int modeFlags = EntityComputeSlab.packModeFlags(baseMode, maxCollisions);

        final boolean tryGpu = allowGpu && slab.isGpuBacked();
        if (tryGpu) {
            final long estVram = EntityComputeSlab.requiredInBytes(nEntities, 0, modeFlags)
                + EntityComputeSlab.requiredOutBytes(nEntities);
            final GoldLeafWorkloadArbiter.DispatchAdmission admission =
                GoldLeafWorkloadArbiter.global().tryAcquireGpuDispatch(
                    GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                    estVram,
                    nEntities,
                    minEntities,
                    EntityComputeSlab.sharedCircuitBreaker(),
                    System.nanoTime()
                );
            if (admission.admittedGpu() && admission.lease() != null) {
                NativeComputeRing.AsyncWaveLease waveLease = null;
                try {
                    final NativeComputeRing ring = NativeComputeRing.forRegion(regionizedWorldData);
                    waveLease = ring.pinAsyncWave();
                } catch (final IllegalStateException ringErr) {
                    LOGGER.warn(
                        "[GoldLeaf-EntitySlab S-004] NativeComputeRing async wave pin failed; spilling to CPU",
                        ringErr
                    );
                }
                if (waveLease != null) {
                    boolean submitted = false;
                    try {
                        submitted = slab.submitGpuAsync(buf, nEntities, nPlayers, 0, modeFlags);
                    } catch (final Throwable submitErr) {
                        waveLease.close();
                        admission.lease().close();
                        throw submitErr;
                    }
                    if (submitted) {
                        ctx.releaseLease(buf);
                        ctx.bufferLeases[buf] = admission.lease();
                        ctx.bufferWaveLeases[buf] = waveLease;
                        ctx.activeBuf = buf;
                        TOTAL_GPU_DISPATCHES.incrementAndGet();
                        return;
                    }
                    waveLease.close();
                }
                admission.lease().close();
                if (LOGGED_FIRST_SPILL.compareAndSet(false, true)) {
                    LOGGER.warn("[GoldLeaf-EntitySlab] submitGpuAsync returned false (breaker={}); spilling to CPU",
                        EntityComputeSlab.sharedCircuitBreaker().state());
                }
            } else if (LOGGED_FIRST_SPILL.compareAndSet(false, true)) {
                LOGGER.warn("[GoldLeaf-EntitySlab] Arbiter spilled GPU dispatch (reason={}, estVram={}, nEntities={})",
                    admission.spillReason(), estVram, nEntities);
            }
            if ("gpu".equals(policy.entitySlabBackend())) {
                slab.releaseBufferToIdle(buf);
                ctx.activeSlabState = null;
                return;
            }
        } else if (allowGpu && LOGGED_FIRST_SPILL.compareAndSet(false, true)) {
            LOGGER.warn("[GoldLeaf-EntitySlab] Slab is not GPU-backed (allowGpu={}, isGpuBacked={}); using CPU fallback",
                allowGpu, slab.isGpuBacked());
        }

        // Tier-1 C11 native / Java fallback on the exact same 4096B slab (with optional RAII-pinned live K5 voxel pre-pass)
        final SectionVoxelTileArena voxelArena = SectionVoxelTileArena.global();
        final boolean tryK5 = voxelArena.isEnabled() && nPlayers > 0 && !localPlayers.isEmpty();
        try (SectionVoxelTileArena.LiveGridPinScope k5PinScope = tryK5
            ? voxelArena.openCenteredK5Grid(
                level,
                localPlayers.get(0).getBlockX() >> 4,
                localPlayers.get(0).getBlockY() >> 4,
                localPlayers.get(0).getBlockZ() >> 4
            )
            : null) {
            final java.lang.foreign.MemorySegment optVoxelGrid = k5PinScope != null ? k5PinScope.gridView() : null;
            final int cpuModeFlags = optVoxelGrid != null
                ? EntityComputeSlab.packModeFlags(baseMode | EntityComputeSlab.MODE_K5_VOXEL, maxCollisions)
                : modeFlags;
            if (slab.evalCpu(buf, nEntities, nPlayers, 0, cpuModeFlags, optVoxelGrid, true)) {
                ctx.activeBuf = buf;
                ctx.resultsReady = true;
                TOTAL_CPU_DISPATCHES.incrementAndGet();
            } else {
                slab.releaseBufferToIdle(buf);
                ctx.activeSlabState = null;
            }
        }
    }

    /**
     * Non-blocking poll right before {@code forEachTickingEntity} ({@code S-005}).
     */
    public static void pollBeforeEntityTick(final ServerLevel level) {
        if (!EVER_ACTIVATED.get()) {
            return;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        if (ctx.activeBuf < 0 || ctx.slab == null || ctx.resultsReady) {
            return;
        }
        final int rc = ctx.slab.pollGpuComplete(ctx.activeBuf);
        if (rc == 1) {
            ctx.resultsReady = true;
            ctx.releaseLease(ctx.activeBuf);
        } else if (rc == 0) {
            TOTAL_GPU_IN_FLIGHT_SKIPS.incrementAndGet();
            ctx.resultsReady = false;
        } else {
            ctx.releaseLease(ctx.activeBuf);
            ctx.activeBuf = -1;
            ctx.resultsReady = false;
        }
    }

    /**
     * Called in {@code finally} after {@code forEachTickingEntity} to release the consumed buffer.
     */
    public static void endEntityTick(final ServerLevel level) {
        if (!EVER_ACTIVATED.get()) {
            return;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        ctx.flushTickCounters();
        if (ctx.activeBuf >= 0 && ctx.slab != null && ctx.resultsReady) {
            ctx.releaseLease(ctx.activeBuf);
            ctx.slab.releaseBufferToIdle(ctx.activeBuf);
            ctx.activeBuf = -1;
            ctx.resultsReady = false;
            ctx.activeSlabState = null;
        }
    }

    /**
     * O(1) GPU-computed {@code K2} push & cramming fast-path for {@link LivingEntity#pushEntities()}.
     *
     * <p>Returns {@code true} when K2 completely handled {@code pushEntities()} (either 0 overlaps,
     * or exact vanilla cramming damage + accumulated GPU push impulse applied directly). Returns
     * {@code false} to fall through to vanilla {@code getPushableEntities} when any overlapping
     * neighbor is complex (boat, minecart, player, vehicle, passenger, team, custom {@code doPush}),
     * when the entity teleported mid-tick, or when GPU results are unavailable.</p>
     */
    public static boolean tryApplyGpuPush(
        final LivingEntity entity,
        final ServerLevel serverLevel,
        final int maxCramming,
        final net.minecraft.world.scores.@Nullable Team team
    ) {
        if (!EVER_ACTIVATED.get()) {
            return false;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        final RegionEntitySlabState slabState = ctx.activeSlabState;
        if (!ctx.resultsReady || !ctx.canUseGpuPush || ctx.activeBuf < 0 || ctx.slab == null
            || slabState == null || entity.goldleafSlabState != slabState) {
            return false;
        }
        final int slot = entity.goldleafSlabSlot;
        if (slot < 0 || slot >= ctx.entityCount) {
            return false;
        }
        ctx.tickK2PushChecks++;

        final int cramCount = ctx.slab.readOutCramCount(ctx.activeBuf, slot);
        if (cramCount < 0) {
            // Self-heal if entity became simple-pushable since last tick (e.g. stopped climbing/sleeping).
            if (team == null
                && !(entity instanceof net.minecraft.world.entity.player.Player)
                && !entity.isVehicle()
                && !entity.isPassenger()
                && !entity.noPhysics
                && !entity.isSleeping()
                && entity.collides
                && entity.collidableExemptions.isEmpty()
                && RegionEntitySlabState.isStandardPushEntityType(entity)) {
                final int liveFlags = slabState.readLiveFlags(slot);
                if ((liveFlags & EntityComputeSlab.FLAG_OVERSIZED) == 0
                    && (liveFlags & EntityComputeSlab.FLAG_SIMPLE_PUSHABLE) == 0) {
                    slabState.updateLiveFlags(
                        slot,
                        liveFlags | EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE
                    );
                }
            }
            return false;
        }

        // cramCount >= 0 guarantees FLAG_SIMPLE_PUSHABLE was set at tick start (so !Player && isStandardPushEntityType);
        // verify only cheap mutable state to detect mid-tick vehicle/sleeping/team/collision changes.
        if (team != null
            || entity.isVehicle()
            || entity.isPassenger()
            || entity.noPhysics
            || entity.isSleeping()
            || !entity.collides
            || !entity.collidableExemptions.isEmpty()) {
            final int liveFlags = slabState.readLiveFlags(slot);
            if ((liveFlags & EntityComputeSlab.FLAG_SIMPLE_PUSHABLE) != 0) {
                slabState.updateLiveFlags(slot, liveFlags & ~EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
            }
            return false;
        }

        // Mid-tick teleport guard (DSN-2)
        final float snapX = ctx.slab.readInPosX(ctx.activeBuf, slot);
        final float snapZ = ctx.slab.readInPosZ(ctx.activeBuf, slot);
        if (Math.abs((float) entity.getX() - snapX) > TELEPORT_GUARD_DIST
            || Math.abs((float) entity.getZ() - snapZ) > TELEPORT_GUARD_DIST) {
            return false;
        }

        if (cramCount == 0) {
            ctx.tickK2PushSkips++;
            return true;
        }

        if (maxCramming > 0 && cramCount >= maxCramming - 1) {
            // Cramming damage depends on sequential mid-tick deaths and live-entity corpse exclusion;
            // fall back to exact vanilla pushEntities() at the cramming boundary (goldleaf-ADR-008).
            return false;
        }

        // Preserve Paper's maxEntityCollisions throttle so crowded arenas do not over-push or flood needsSync.
        final int maxCollisions = serverLevel.paperConfig().collisions.maxEntityCollisions;
        entity.numCollisions = Math.max(0, entity.numCollisions - maxCollisions);
        if (entity.numCollisions < maxCollisions) {
            entity.numCollisions = Math.min(maxCollisions, entity.numCollisions + cramCount);
            final float pushDx = ctx.slab.readOutPushDx(ctx.activeBuf, slot);
            final float pushDz = ctx.slab.readOutPushDz(ctx.activeBuf, slot);
            if (pushDx != 0.0f || pushDz != 0.0f) {
                entity.setDeltaMovement(entity.getDeltaMovement().add(pushDx, 0.0D, pushDz));
                entity.needsSync = true;
            }
        }
        ctx.tickK2GpuPushApplied++;
        return true;
    }

    /**
     * O(1) {@code K3a} nearest-player squared 3D distance lookup for {@link Mob#checkDespawn()},
     * or {@code -1.0f} when unavailable (caller falls back to vanilla {@code getNearestPlayer}).
     */
    public static float lookupNearestPlayerDist2(final Entity entity) {
        if (!EVER_ACTIVATED.get()) {
            return -1.0f;
        }
        return lookupNearestPlayerDist2Internal(THREAD_CONTEXT.get(), entity);
    }

    public static final int K3A_DESPAWN_FALLBACK = 0;
    public static final int K3A_DESPAWN_INSIDE_SOFT = 1;
    public static final int K3A_DESPAWN_SOFT_ANNULUS = 2;

    /**
     * Classifies a mob's {@code K3a} squared distance into a provably safe despawn zone using a
     * 2-block mid-tick movement margin: {@link #K3A_DESPAWN_INSIDE_SOFT} (always resets
     * {@code noActionTime}), {@link #K3A_DESPAWN_SOFT_ANNULUS} (always outside {@code soft} and
     * inside {@code hard} for {@code ELLIPSOID}), or {@link #K3A_DESPAWN_FALLBACK}.
     */
    public static int classifyK3aDespawnZone(
        final float dist2,
        final io.papermc.paper.configuration.WorldConfiguration.Entities.Spawning.DespawnRangePair rangePair,
        final io.papermc.paper.configuration.type.DespawnRange.Shape shape
    ) {
        if (dist2 < 0.0F) {
            return K3A_DESPAWN_FALLBACK;
        }
        final double dist = Math.sqrt(dist2);
        final double distPlus = dist + 2.0D;
        final double distPlusSq = distPlus * distPlus;
        if (!rangePair.soft().shouldDespawn(shape, distPlusSq, 0.0D, 0.0D, distPlus)
            && !rangePair.soft().shouldDespawn(shape, 0.0D, distPlusSq, 0.0D, distPlus)) {
            return K3A_DESPAWN_INSIDE_SOFT;
        }
        if (shape == io.papermc.paper.configuration.type.DespawnRange.Shape.ELLIPSOID
            && dist > 2.0D
            && !rangePair.hard().shouldDespawn(shape, distPlusSq, 0.0D, 0.0D, distPlus)
            && !rangePair.hard().shouldDespawn(shape, 0.0D, distPlusSq, 0.0D, distPlus)) {
            final double distMinus = dist - 2.0D;
            final double distMinusSq = distMinus * distMinus;
            if (rangePair.soft().shouldDespawn(shape, distMinusSq, 0.0D, 0.0D, 0.0D)
                && rangePair.soft().shouldDespawn(shape, 0.0D, distMinusSq, 0.0D, 0.0D)) {
                return K3A_DESPAWN_SOFT_ANNULUS;
            }
        }
        return K3A_DESPAWN_FALLBACK;
    }

    /**
     * Records a {@code K3a} despawn fast-path skip in the thread-confined tick accumulator
     * (flushed once per tick in {@link #endEntityTick}).
     */
    public static void recordK3aDespawnSkip() {
        if (!EVER_ACTIVATED.get()) {
            return;
        }
        THREAD_CONTEXT.get().tickK3aDespawnSkips++;
    }

    static float lookupNearestPlayerDist2Internal(final RegionSlabContext ctx, final Entity entity) {
        final RegionEntitySlabState slabState = ctx.activeSlabState;
        if (!ctx.resultsReady || !ctx.playersValidForDespawn || ctx.activeBuf < 0 || ctx.slab == null
            || slabState == null || entity.goldleafSlabState != slabState) {
            return -1.0f;
        }
        final int slot = entity.goldleafSlabSlot;
        if (slot < 0 || slot >= ctx.entityCount) {
            return -1.0f;
        }
        // Guard against mid-tick O(1) swap-remove in RegionEntitySlabState and mid-tick teleports (S-001).
        final net.minecraft.world.phys.AABB box = entity.getBoundingBox();
        final float curX = (float) ((box.minX + box.maxX) * 0.5D);
        final float curY = (float) ((box.minY + box.maxY) * 0.5D);
        final float curZ = (float) ((box.minZ + box.maxZ) * 0.5D);
        final float snapX = ctx.slab.readInPosX(ctx.activeBuf, slot);
        final float snapY = ctx.slab.readInPosY(ctx.activeBuf, slot);
        final float snapZ = ctx.slab.readInPosZ(ctx.activeBuf, slot);
        if (Math.abs(curX - snapX) > TELEPORT_GUARD_DIST
            || Math.abs(curY - snapY) > TELEPORT_GUARD_DIST
            || Math.abs(curZ - snapZ) > TELEPORT_GUARD_DIST) {
            return -1.0f;
        }
        final float d2 = ctx.slab.readOutNearestPlayerDist2(ctx.activeBuf, slot);
        return (d2 >= 0.0F && d2 < Float.MAX_VALUE * 0.5F) ? d2 : -1.0f;
    }

    public static boolean isEntityK5FluidFree(final Entity entity) {
        if (!EVER_ACTIVATED.get() || entity == null) {
            return false;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        final RegionEntitySlabState slabState = ctx.activeSlabState;
        if (!ctx.resultsReady || ctx.activeBuf < 0 || ctx.slab == null
            || slabState == null || entity.goldleafSlabState != slabState) {
            return false;
        }
        final int slot = entity.goldleafSlabSlot;
        if (slot < 0 || slot >= ctx.entityCount) {
            return false;
        }
        final float snapX = ctx.slab.readInPosX(ctx.activeBuf, slot);
        final float snapZ = ctx.slab.readInPosZ(ctx.activeBuf, slot);
        if (Math.abs((float) entity.getX() - snapX) > 0.05f || Math.abs((float) entity.getZ() - snapZ) > 0.05f) {
            return false;
        }
        return (ctx.slab.readOutK5Flags(ctx.activeBuf, slot) & EntityComputeSlab.K5_OUT_FLUID_FREE) != 0;
    }

    public static boolean isEntityK5CollisionFree(final Entity entity) {
        if (!EVER_ACTIVATED.get() || entity == null) {
            return false;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        final RegionEntitySlabState slabState = ctx.activeSlabState;
        if (!ctx.resultsReady || ctx.activeBuf < 0 || ctx.slab == null
            || slabState == null || entity.goldleafSlabState != slabState) {
            return false;
        }
        final int slot = entity.goldleafSlabSlot;
        if (slot < 0 || slot >= ctx.entityCount) {
            return false;
        }
        final float snapX = ctx.slab.readInPosX(ctx.activeBuf, slot);
        final float snapZ = ctx.slab.readInPosZ(ctx.activeBuf, slot);
        if (Math.abs((float) entity.getX() - snapX) > 0.05f || Math.abs((float) entity.getZ() - snapZ) > 0.05f) {
            return false;
        }
        return (ctx.slab.readOutK5Flags(ctx.activeBuf, slot) & EntityComputeSlab.K5_OUT_COLLISION_FREE) != 0;
    }

    /**
     * Called at the end of {@link ServerLevel#tick} to feed per-region tick duration into the
     * {@link EntityOverflowGovernor} EWMA state machine ({@code goldleaf-ADR-035} §2.6).
     */
    public static void endRegionTick(
        final ServerLevel level,
        final io.papermc.paper.threadedregions.RegionizedWorldData regionizedWorldData
    ) {
        if (!EVER_ACTIVATED.get()) {
            return;
        }
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = GoldLeafWorkloadArbiter.global().currentPolicy();
        final boolean overflowEnabled = policy.entityOverflowDabEnabled();
        final boolean k4Enabled = policy.entityK4PathEnabled();
        if (!overflowEnabled && !k4Enabled) {
            return;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        if (ctx.tickStartNanos != 0L) {
            final double tickMs = (System.nanoTime() - ctx.tickStartNanos) * 1.0e-6D;
            final double softEnter = k4Enabled ? policy.entityK4EnterMspt() : Double.POSITIVE_INFINITY;
            final double softExit = k4Enabled ? policy.entityK4ExitMspt() : 0.0D;
            final double hardEnter = overflowEnabled ? policy.entityOverflowEnterMspt() : Double.POSITIVE_INFINITY;
            final double hardExit = overflowEnabled ? policy.entityOverflowExitMspt() : 0.0D;
            final double emergency = overflowEnabled ? policy.entityOverflowEmergencyMspt() : Double.POSITIVE_INFINITY;
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.OVERFLOW_GOVERNOR.get(regionizedWorldData).recordTickDurationMs(
                tickMs,
                softEnter,
                softExit,
                hardEnter,
                hardExit,
                emergency
            );
            ctx.tickStartNanos = 0L;
        }
        ctx.flushTickCounters();
        ctx.overflowDabActive = false;
        ctx.k4OverflowActive = false;
        ctx.activePlayers = null;
    }

    /**
     * Tier 3 per-region farm-safe DAB overflow check called from {@link Mob#serverAiStep()}.
     *
     * <p>Zero-overhead volatile short-circuit when disabled or when the region is in
     * {@link EntityOverflowGovernor.State#NORMAL}. Consumes the GPU {@code K3a}
     * {@code nearest_player_dist2} in O(1) when available, falling back to local region players
     * if the slab is inactive or skipped.</p>
     */
    public static boolean shouldSkipMobAiStep(final Mob mob) {
        if (!EVER_ACTIVATED.get()) {
            return false;
        }
        if (!GoldLeafWorkloadArbiter.global().currentPolicy().entityOverflowDabEnabled()) {
            return false;
        }
        final RegionSlabContext ctx = THREAD_CONTEXT.get();
        if (!ctx.overflowDabActive) {
            return false;
        }
        ctx.tickOverflowAiChecks++;
        if (EntityOverflowGovernor.isFarmExempt(mob)) {
            ctx.tickOverflowFarmExempts++;
            return false;
        }
        float distSq = lookupNearestPlayerDist2Internal(ctx, mob);
        if (distSq >= 0.0f) {
            ctx.tickOverflowK3aHits++;
        } else {
            distSq = computeLocalNearestPlayerDistSq(ctx.activePlayers, mob);
        }
        final int interval = EntityOverflowGovernor.computeTickInterval(
            ctx.overflowState,
            distSq,
            ctx.overflowStartDistance,
            ctx.overflowMaxTickInterval
        );
        final boolean skip = EntityOverflowGovernor.shouldSkipTick(mob.level().getGameTime(), mob.getId(), interval);
        if (skip) {
            ctx.tickOverflowAiSkips++;
        }
        return skip;
    }

    private static float computeLocalNearestPlayerDistSq(
        final @Nullable List<ServerPlayer> players,
        final Mob mob
    ) {
        if (players == null || players.isEmpty()) {
            return EntityOverflowGovernor.NO_PLAYER_DIST_SQ_SENTINEL;
        }
        double bestSq = Double.POSITIVE_INFINITY;
        final double mx = mob.getX();
        final double my = mob.getY();
        final double mz = mob.getZ();
        for (int i = 0, len = players.size(); i < len; i++) {
            final ServerPlayer player = players.get(i);
            if (!EntitySelector.NO_SPECTATORS.test(player)) {
                continue;
            }
            final double dx = player.getX() - mx;
            final double dy = player.getY() - my;
            final double dz = player.getZ() - mz;
            final double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < bestSq) {
                bestSq = d2;
            }
        }
        return Double.isFinite(bestSq) ? (float) bestSq : EntityOverflowGovernor.NO_PLAYER_DIST_SQ_SENTINEL;
    }
}
