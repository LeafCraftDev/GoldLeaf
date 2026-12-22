package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 {@link SectionLifecycleSpi} implementation managing the 4-state per-section lifecycle
 * ({@code UNIFORM / COLD_LCA / WARM_SPARSE / HOT_MUTABLE}) with time + heap-pressure hysteresis
 * and off-tick compaction ({@code goldleaf-ADR-005} Stage 4, {@code leafanvil-ADR-002},
 * {@code leafanvil-ADR-006}).
 *
 * <p>All region-thread hooks are O(1) or non-blocking handoffs ({@code S-005}), all compression
 * runs on a single low-priority bounded daemon worker so compaction never starves region ticks
 * or worldgen workers, and every {@code HOT_MUTABLE -> COLD_LCA} swap is fenced on both
 * {@code chunk.loaded} and {@code section.paper$getSectionEpoch()} on the owning region thread
 * ({@code S-002}, {@code F-001..F-003}).</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-030, goldleaf-ADR-031, goldleaf-ADR-037, goldleaf-ADR-040, anvil-api-ADR-007
 * @trace S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class GoldLeafSectionLifecycleManager implements SectionLifecycleSpi {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafSectionLifecycleManager.class);
    private static final int MAX_PENDING_TASKS = 4096;
    static final int MAX_PENDING_GPU_BATCH = 256;
    private static final int SECTION_VOXELS = LcaSectionBacking.BULK_4096_CAPACITY;
    private static final long OUTER_RING_COLD_DEMOTE_DELAY_MS = 1_000L;
    private static final long GPU_COALESCE_FLUSH_DELAY_MS = 50L;
    private static final long ARENA_MAINTENANCE_INTERVAL_SECONDS = 2L;
    private static final long DEFRAG_MIN_RETIRED_AGE_SECONDS = 2L;
    private static final int DEFRAG_MAX_SECTIONS_PER_PASS = 2048;
    private static final int MAINTENANCE_QSBR_DRAIN_BUDGET = 8192;
    private static final long NATIVE_TRIM_MIN_FREED_BYTES = 4L * 1024L * 1024L;
    private static final long NATIVE_TRIM_MIN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long PERIODIC_NATIVE_TRIM_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final boolean BENCH_COMPACTION_TELEMETRY = Boolean.getBoolean("goldleaf.bench.compactionTelemetry");

    private static final GoldLeafSectionLifecycleManager GLOBAL = new GoldLeafSectionLifecycleManager();

    private final ScheduledThreadPoolExecutor worker;
    private final AtomicInteger pendingTasks = new AtomicInteger();
    private final AtomicLong cleanDemotions = new AtomicLong();
    private final AtomicLong dirtyCompactions = new AtomicLong();
    private final AtomicLong hotMutableCompactions = new AtomicLong();
    private final AtomicLong activeFlatPromotions = new AtomicLong();
    private final AtomicLong activeDirtyCompactions = new AtomicLong();
    private final AtomicLong generatedSectionsCompacted = new AtomicLong();
    private final AtomicLong gpuBatchedCompactions = new AtomicLong();
    private final AtomicLong gpuCompactionBatches = new AtomicLong();
    private final AtomicLong epochFenceAborts = new AtomicLong();
    private final AtomicLong entityChunksRefrozen = new AtomicLong();
    private final Object gpuBatchLock = new Object();
    private final List<PendingGpuCompaction> pendingGpuBatch = new ArrayList<>(64);
    private @Nullable ScheduledFuture<?> pendingGpuFlushFuture;

    private GoldLeafSectionLifecycleManager() {
        this.worker = new ScheduledThreadPoolExecutor(1, runnable -> {
            final Thread t = new Thread(runnable, "GoldLeaf-Section-Compactor");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
        this.worker.setRemoveOnCancelPolicy(true);
        this.worker.scheduleWithFixedDelay(
            () -> {
                try {
                    runArenaMaintenancePass(
                        GoldLeafActivePinnedArena.global(),
                        GoldLeafConfig.get(),
                        System.nanoTime()
                    );
                } catch (final Throwable t) {
                    if (t instanceof Error err) {
                        throw err;
                    }
                    LOGGER.warn("Periodic off-heap slab maintenance failed", t);
                }
            },
            ARENA_MAINTENANCE_INTERVAL_SECONDS,
            ARENA_MAINTENANCE_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        );
        if (BENCH_COMPACTION_TELEMETRY) {
            this.worker.scheduleAtFixedRate(
                () -> LOGGER.info("[GoldLeaf-Compaction] {}", formatTelemetrySummary()),
                10L,
                10L,
                TimeUnit.SECONDS
            );
            Runtime.getRuntime().addShutdownHook(new Thread(
                () -> LOGGER.info("[GoldLeaf-Compaction-Final] {}", formatTelemetrySummary()),
                "GoldLeaf-Compaction-Telemetry"
            ));
        }
    }

    public static GoldLeafSectionLifecycleManager global() {
        return GLOBAL;
    }

    @Override
    public void onChunkDowngraded(final ServerLevel world, final LevelChunk chunk) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null) {
            return;
        }
        final long quietDelayMs = effectiveQuietWindowMillis(cfg.storage);
        final int chunkX = chunk.locX;
        final int chunkZ = chunk.locZ;

        if (LazyEntityHydrationPolicy.shouldRefreezeEntities(world, chunkX, chunkZ, cfg.storage)) {
            scheduleEntityRefreeze(world, chunk, chunkX, chunkZ, quietDelayMs);
        }

        if (!cfg.storage.lcaNativeSectionBacking) {
            return;
        }
        final int sectionCount = chunk.paper$getSectionCountRaw();
        if (sectionCount <= 0) {
            return;
        }
        final String worldId = world.dimension().identifier().toString();
        final boolean outerRing = !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING);

        for (int i = 0; i < sectionCount; i++) {
            if (chunk.paper$isSectionEmpty(i)) {
                continue;
            }
            final LevelChunkSection section = chunk.paper$getSectionIfMaterialized(i);
            final ColdSectionBackingSpi<BlockState> cold = chunk.paper$getDirectBacking(i);
            if (cold != null) {
                if (outerRing) {
                    cold.setOuterRingReadOnly(true);
                }
                if (cold instanceof GoldLeafFlatBlockSectionBacking flat) {
                    if (section != null) {
                        scheduleFlatToLcaCompaction(world, worldId, chunk, chunkX, chunkZ, section, flat, quietDelayMs);
                    }
                } else if (cold.dirtyCount() == 0) {
                    if (cold.tryDemoteCleanToCold()) {
                        this.cleanDemotions.incrementAndGet();
                    }
                } else if (cold instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                    if (section != null) {
                        scheduleDirtyOffHeapLcaCompaction(world, worldId, chunk, chunkX, chunkZ, section, offHeap, quietDelayMs);
                    }
                } else if (cold instanceof GoldLeafDirectBlockSectionBacking directSec) {
                    if (section != null) {
                        scheduleDirtyLcaCompaction(world, worldId, chunk, chunkX, chunkZ, section, directSec, quietDelayMs);
                    }
                } else if (cold instanceof GoldLeafBlockSectionBacking gl) {
                    if (section != null) {
                        scheduleDirtyWarmCompaction(world, chunk, section, gl, quietDelayMs);
                    }
                }
            } else if (section != null && section.paper$hasMaterializedStates()
                && section.getStates().data.storage() instanceof SimpleBitStorage) {
                scheduleHotMutableCompaction(world, worldId, chunk, chunkX, chunkZ, section, quietDelayMs);
            }
        }
    }

    @Override
    public boolean isStrictActiveLcaEnabled() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.storage != null && cfg.storage.lcaActiveStrict;
    }

    @Override
    public boolean isJavaBlockSectionHeapDisallowed() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.storage != null && cfg.storage.disallowJavaBlockSectionHeap;
    }

    @Override
    public double offHeapSlabOccupancyRatio() {
        return NativeOffHeapAllocator.globalBudgetOccupancyRatio();
    }

    @Override
    public @Nullable ColdSectionBackingSpi<BlockState> allocateOffHeapFlatFromUniform(
        final BlockState uniformState,
        final BlockState newState,
        final int pos12,
        final boolean exclusiveMutable
    ) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null
            || !cfg.storage.lcaNativeSectionBacking
            || !cfg.storage.lcaActiveStrict) {
            return null;
        }
        return GoldLeafOffHeapBlockSectionBacking.fromUniformToActiveSlab(
            uniformState,
            newState,
            pos12,
            exclusiveMutable,
            null,
            GoldLeafActivePinnedArena.global()
        );
    }

    @Override
    public @Nullable ColdSectionBackingSpi<BlockState> acquireFeatureWorkingBacking(
        final LevelChunkSection section,
        final @Nullable ColdSectionBackingSpi<BlockState> currentBacking,
        final @Nullable BlockState uniformState
    ) {
        if (!dev.leafcraft.goldleaf.worldgen.OffHeapFeatureWorkingArena.isEnabledByConfig()) {
            return null;
        }
        return dev.leafcraft.goldleaf.worldgen.OffHeapFeatureWorkingArena.global()
            .tryMountForCurrentScope(section, currentBacking, uniformState);
    }

    @Override
    @SuppressWarnings("java:S2583") // ChunkAccess#getSections() is @NullMarked but guarded for partial/mock chunks
    public void onAdoptChunkSectionLeases(final net.minecraft.world.level.chunk.ChunkAccess chunk) {
        if (chunk == null) {
            return;
        }
        final LevelChunkSection[] sections = chunk.getSections();
        if (sections == null) {
            return;
        }
        GoldLeafChunkOffHeapLeaseGroup group = null;
        for (int i = 0; i < sections.length; i++) {
            final LevelChunkSection sec = sections[i];
            if (sec == null) {
                continue;
            }
            final ColdSectionBackingSpi<BlockState> backing = sec.paper$getColdBackingDirect();
            if (backing instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                if (group == null) {
                    group = GoldLeafChunkOffHeapLeaseGroup.getOrCreateForChunk(chunk);
                }
                if (group != null) {
                    offHeap.adoptIntoChunkLeaseGroup(group, i);
                }
            }
        }
    }

    public long activeFlatPromotions() {
        return this.activeFlatPromotions.get();
    }

    public long activeDirtyCompactions() {
        return this.activeDirtyCompactions.get();
    }

    @Override
    public boolean enqueueActiveOffHeapRepack(
        final @Nullable ServerLevel world,
        final net.minecraft.world.level.chunk.ChunkAccess chunk,
        final int sectionIdx,
        final int expectedEpoch,
        final ColdSectionBackingSpi<BlockState> currentBacking,
        final boolean dirtyCompaction
    ) {
        if (!isStrictActiveLcaEnabled()
            || world == null
            || !(currentBacking instanceof GoldLeafOffHeapBlockSectionBacking offHeap)) {
            return false;
        }
        if (GoldLeafActivePinnedArena.global().isOverOffHeapBudget()) {
            return false;
        }
        if (!offHeap.tryMarkRepackEnqueued()) {
            return false;
        }
        if (!tryAcquireTaskSlot()) {
            offHeap.clearRepackEnqueued();
            return false;
        }
        final ColdSectionBackingSpi<BlockState> snapSpi = offHeap.snapshotCopy();
        if (!(snapSpi instanceof GoldLeafOffHeapBlockSectionBacking snap)) {
            this.pendingTasks.decrementAndGet();
            offHeap.clearRepackEnqueued();
            return false;
        }
        final int chunkX = chunk.locX;
        final int chunkZ = chunk.locZ;
        final WeakReference<net.minecraft.world.level.chunk.ChunkAccess> chunkRef = new WeakReference<>(chunk);
        this.worker.execute(() -> {
            try {
                final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult result =
                    snap.promoteToOffHeapFlatBitPack(GoldLeafActivePinnedArena.global());
                if (result == null) {
                    offHeap.clearRepackEnqueued();
                    return;
                }
                final net.minecraft.world.level.chunk.ChunkAccess liveCheck = chunkRef.get();
                if (liveCheck == null || (liveCheck instanceof LevelChunk lc && !isChunkStillLoaded(world, lc))) {
                    if (result.compactedBacking() != null) {
                        result.compactedBacking().releaseSnapshotLease();
                    }
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final net.minecraft.world.level.chunk.ChunkAccess target = chunkRef.get();
                        final boolean stillLoaded = target != null
                            && (!(target instanceof LevelChunk lc) || isChunkStillLoaded(world, lc));
                        if (!stillLoaded
                            || !target.paper$swapSectionBacking(
                                sectionIdx, expectedEpoch, result.compactedBacking(), result.uniformFallback()
                            )) {
                            if (result.compactedBacking() != null) {
                                result.compactedBacking().releaseSnapshotLease();
                            }
                            offHeap.clearRepackEnqueued();
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (dirtyCompaction) {
                            this.activeDirtyCompactions.incrementAndGet();
                        } else {
                            this.activeFlatPromotions.incrementAndGet();
                        }
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                offHeap.clearRepackEnqueued();
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick active ActiveSlab FLAT_BITPACK repack failed for ({}, {}) sec={}", chunkX, chunkZ, sectionIdx, t);
            } finally {
                snap.releaseSnapshotLease();
                this.pendingTasks.decrementAndGet();
            }
        });
        return true;
    }

    /**
     * Synchronous helper for deterministic unit-testing of active off-heap {@code FLAT_BITPACK}
     * promotion, active dirty compaction, epoch-fence aborts, and off-heap budget backpressure
     * ({@code goldleaf-ADR-040}, {@code S-002}).
     */
    static boolean repackActiveSectionNow(
        final net.minecraft.world.level.chunk.ChunkAccess chunk,
        final int sectionIdx,
        final int expectedEpoch,
        final GoldLeafOffHeapBlockSectionBacking backing,
        final GoldLeafActivePinnedArena arena
    ) {
        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult result =
            backing.promoteToOffHeapFlatBitPack(arena);
        if (result == null) {
            return false;
        }
        final boolean swapped = chunk.paper$swapSectionBacking(
            sectionIdx, expectedEpoch, result.compactedBacking(), result.uniformFallback()
        );
        if (!swapped && result.compactedBacking() != null) {
            result.compactedBacking().releaseSnapshotLease();
        }
        return swapped;
    }

    @Override
    public void onChunkPromotedToTicking(final ServerLevel world, final LevelChunk chunk) {
        setChunkOuterRingReadOnly(chunk, false);
    }

    static void setChunkOuterRingReadOnly(final @Nullable LevelChunk chunk, final boolean outerRingReadOnly) {
        if (chunk == null) {
            return;
        }
        final int sectionCount = chunk.paper$getSectionCountRaw();
        for (int i = 0; i < sectionCount; i++) {
            if (chunk.paper$isSectionEmpty(i)) {
                continue;
            }
            final ColdSectionBackingSpi<BlockState> cold = chunk.paper$getDirectBacking(i);
            if (cold != null) {
                cold.setOuterRingReadOnly(outerRingReadOnly);
            }
        }
    }

    private static boolean hasColdBackedSection(final LevelChunk chunk) {
        final int sectionCount = chunk.paper$getSectionCountRaw();
        for (int i = 0; i < sectionCount; i++) {
            if (!chunk.paper$isSectionEmpty(i) && chunk.paper$getDirectBacking(i) != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onLoadedChunkFull(final ServerLevel world, final LevelChunk chunk) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null || !cfg.storage.lcaNativeSectionBacking) {
            return;
        }
        if (!chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
            setChunkOuterRingReadOnly(chunk, true);
        }
        final boolean allowCompactNow = shouldCompactGeneratedOuterRing(
            cfg.storage.lcaCompactGeneratedChunks,
            cfg.storage.lcaCompactGeneratedOuterRingMode,
            cfg.storage.lcaCompactHeapPressureRatio,
            Runtime.getRuntime().maxMemory(),
            dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure.currentTenuredHeapOccupancy()
        );
        if (!allowCompactNow && !hasColdBackedSection(chunk)) {
            return;
        }
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int chunkX = chunk.locX;
        final int chunkZ = chunk.locZ;
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        this.worker.schedule(() -> {
            try {
                final LevelChunk live = chunkRef.get();
                if (!isChunkStillLoaded(world, live)) {
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunk current = chunkRef.get();
                        if (!isChunkStillLoaded(world, current)) {
                            return;
                        }
                        if (current.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                            setChunkOuterRingReadOnly(current, false);
                            return;
                        }
                        final int secCount = current.paper$getSectionCountRaw();
                        if (secCount <= 0) {
                            return;
                        }
                        final boolean allowCompact = shouldCompactGeneratedOuterRing(
                            cfg.storage.lcaCompactGeneratedChunks,
                            cfg.storage.lcaCompactGeneratedOuterRingMode,
                            cfg.storage.lcaCompactHeapPressureRatio,
                            Runtime.getRuntime().maxMemory(),
                            dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure.currentJvmHeapOccupancy()
                        ) && !GoldLeafActivePinnedArena.global().isOverOffHeapBudget()
                            && this.pendingTasks.get() < MAX_PENDING_TASKS;
                        List<SectionSnapshotTask> mcaSnapshots = null;
                        for (int i = 0; i < secCount; i++) {
                            if (current.paper$isSectionEmpty(i)) {
                                continue;
                            }
                            final ColdSectionBackingSpi<BlockState> cold = current.paper$getDirectBacking(i);
                            if (cold != null) {
                                cold.setOuterRingReadOnly(true);
                                if (cold.dirtyCount() == 0 && cold.tryDemoteCleanToCold()) {
                                    this.cleanDemotions.incrementAndGet();
                                }
                            } else if (allowCompact) {
                                final LevelChunkSection section = current.paper$getSectionIfMaterialized(i);
                                if (section != null && section.paper$hasMaterializedStates()
                                    && section.getStates().data.storage() instanceof SimpleBitStorage) {
                                    if (mcaSnapshots == null) {
                                        mcaSnapshots = new ArrayList<>(8);
                                    }
                                    mcaSnapshots.add(new SectionSnapshotTask(
                                        new WeakReference<>(section),
                                        section.paper$getSectionEpoch(),
                                        section.getStates().copy()
                                    ));
                                }
                            }
                        }
                        if (mcaSnapshots != null && !mcaSnapshots.isEmpty()) {
                            submitOuterRingSnapshots(world, current, cfg, mcaSnapshots);
                        }
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Outer-ring COLD_LCA demotion check failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, OUTER_RING_COLD_DEMOTE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    static void runArenaMaintenancePass(
        final GoldLeafActivePinnedArena arena,
        final @Nullable GoldLeafConfig cfg,
        final long nowNanos
    ) {
        if (arena == null || cfg == null || cfg.storage == null) {
            return;
        }
        final int idleTtlSec = cfg.storage.slabPoolIdleTtlSeconds;
        final int evictedSlabs = idleTtlSec > 0
            ? arena.evictIdlePooledSlabs(TimeUnit.SECONDS.toNanos(idleTtlSec), nowNanos)
            : 0;
        final double defragThreshold = cfg.storage.slabDefragOccupancyThreshold;
        if (defragThreshold > 0.0) {
            arena.evacuateSparseSlabs(
                defragThreshold,
                TimeUnit.SECONDS.toNanos(DEFRAG_MIN_RETIRED_AGE_SECONDS),
                DEFRAG_MAX_SECTIONS_PER_PASS,
                nowNanos
            );
        }
        // Drain tail QSBR retirements off-tick before native heap trimming (goldleaf-ADR-045, S-002, S-005).
        QsbrReclaimer.tryAdvanceAndDrain(MAINTENANCE_QSBR_DRAIN_BUDGET);
        if (evictedSlabs > 0) {
            NativeOffHeapAllocator.maybeTrimNativeHeap(1L, 0L, nowNanos);
        } else if (!NativeOffHeapAllocator.maybeTrimNativeHeap(
            NATIVE_TRIM_MIN_FREED_BYTES,
            NATIVE_TRIM_MIN_INTERVAL_NANOS,
            nowNanos
        )) {
            // Reclaim glibc arena pages freed outside NativeOffHeapAllocator (OpenCL, Zstd, Netty, HotSpot, C11)
            NativeOffHeapAllocator.maybeTrimNativeHeap(0L, PERIODIC_NATIVE_TRIM_INTERVAL_NANOS, nowNanos);
        }
    }

    static boolean shouldCompactGeneratedOuterRing(
        final boolean legacyCompactFlag,
        final @Nullable String outerRingMode,
        final double pressureRatio,
        final long maxHeapBytes,
        final double liveHeapOccupancy
    ) {
        if (legacyCompactFlag) {
            return true;
        }
        if (outerRingMode == null || "off".equalsIgnoreCase(outerRingMode)) {
            return false;
        }
        if ("always".equalsIgnoreCase(outerRingMode)) {
            return true;
        }
        // Auto mode compacts FULL-only outer-ring chunks on constrained heaps (<= 2 GiB) or once
        // live heap occupancy reaches lca-compact-heap-pressure-ratio, avoiding region-thread
        // copy/swap overhead on fresh worlds with ample heap headroom (goldleaf-ADR-037).
        return maxHeapBytes <= 2L * GIB || liveHeapOccupancy >= pressureRatio;
    }

    @Override
    public void onGeneratedChunkFull(final ServerLevel world, final LevelChunk chunk) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null || !cfg.storage.lcaNativeSectionBacking) {
            return;
        }
        if (!chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
            setChunkOuterRingReadOnly(chunk, true);
        }
        if (!shouldCompactGeneratedOuterRing(
            cfg.storage.lcaCompactGeneratedChunks,
            cfg.storage.lcaCompactGeneratedOuterRingMode,
            cfg.storage.lcaCompactHeapPressureRatio,
            Runtime.getRuntime().maxMemory(),
            dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure.currentTenuredHeapOccupancy()
        )) {
            return;
        }
        if (chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
            // Do not compact actively ticking chunks; they will compact via onChunkDowngraded once outer-ring.
            return;
        }
        if (GoldLeafActivePinnedArena.global().isOverOffHeapBudget()) {
            return;
        }
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int chunkX = chunk.locX;
        final int chunkZ = chunk.locZ;
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        this.worker.schedule(() -> {
            try {
                final LevelChunk live = chunkRef.get();
                if (!isChunkStillLoaded(world, live)) {
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunk current = chunkRef.get();
                        if (!isChunkStillLoaded(world, current)) {
                            return;
                        }
                        if (current.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                            setChunkOuterRingReadOnly(current, false);
                            return;
                        }
                        if (GoldLeafActivePinnedArena.global().isOverOffHeapBudget()
                            || this.pendingTasks.get() >= MAX_PENDING_TASKS) {
                            return;
                        }
                        final int secCount = current.paper$getSectionCountRaw();
                        if (secCount <= 0) {
                            return;
                        }
                        // Capture cheap PalettedContainer#copy() on the region tick thread (single array copy,
                        // avoiding a 4,096-voxel loop on the tick thread; S-005).
                        final List<SectionSnapshotTask> snapshots = new ArrayList<>(8);
                        for (int i = 0; i < secCount; i++) {
                            if (current.paper$isSectionEmpty(i)) {
                                continue;
                            }
                            final ColdSectionBackingSpi<BlockState> cold = current.paper$getDirectBacking(i);
                            if (cold != null) {
                                cold.setOuterRingReadOnly(true);
                                continue;
                            }
                            final LevelChunkSection section = current.paper$getSectionIfMaterialized(i);
                            if (section == null || !section.paper$hasMaterializedStates()
                                || !(section.getStates().data.storage() instanceof SimpleBitStorage)) {
                                continue;
                            }
                            snapshots.add(new SectionSnapshotTask(
                                new WeakReference<>(section),
                                section.paper$getSectionEpoch(),
                                section.getStates().copy()
                            ));
                        }
                        if (!snapshots.isEmpty()) {
                            submitOuterRingSnapshots(world, current, cfg, snapshots);
                        }
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Outer-ring generated-chunk compaction delay check failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, OUTER_RING_COLD_DEMOTE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void submitOuterRingSnapshots(
        final ServerLevel world,
        final LevelChunk chunk,
        final GoldLeafConfig cfg,
        final List<SectionSnapshotTask> snapshots
    ) {
        final String worldId = world.dimension().identifier().toString();
        final int chunkX = chunk.locX;
        final int chunkZ = chunk.locZ;
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        if (!tryAcquireTaskSlot()) {
            return;
        }
        this.worker.execute(() -> {
            try {
                if (!isChunkStillLoaded(world, chunkRef.get())) {
                    return;
                }
                final boolean lcaFlat = isLcaFlatEnabled(cfg.storage);
                final boolean useGpuBatch = lcaFlat && isAutosaveGpuPackEnabled();
                final boolean useDirectSlab = lcaFlat
                    && cfg.compute != null
                    && cfg.compute.arbiter != null
                    && cfg.compute.arbiter.autosaveLcaPackDirectSlab
                    && !GoldLeafActivePinnedArena.global().isOverOffHeapBudget();
                final List<EncodedSectionAttachment> encoded = new ArrayList<>(snapshots.size());
                final List<SectionSnapshotTask> cpuSlabTasks = useDirectSlab && !useGpuBatch ? new ArrayList<>(snapshots.size()) : null;
                final List<LcaSectionPackKernel.SectionInput> cpuSlabInputs = useDirectSlab && !useGpuBatch ? new ArrayList<>(snapshots.size()) : null;
                for (final SectionSnapshotTask task : snapshots) {
                    final LevelChunkSection sec = task.sectionRef.get();
                    if (sec == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != task.epoch) {
                        this.epochFenceAborts.incrementAndGet();
                        continue;
                    }
                    final int[] voxels = snapshotContainerVoxels(task.statesCopy);
                    if (useGpuBatch) {
                        final LcaSectionPackKernel.SectionInput input =
                            AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                        if (input != null && tryEnqueueForGpuBatch(new PendingGpuCompaction(
                            new WeakReference<>(world),
                            worldId,
                            chunkX,
                            chunkZ,
                            chunkRef,
                            task.sectionRef,
                            task.epoch,
                            null,
                            true,
                            CompactionKind.GENERATED,
                            input
                        ))) {
                            continue;
                        }
                    }
                    if (cpuSlabInputs != null) {
                        final LcaSectionPackKernel.SectionInput input =
                            AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                        if (input != null) {
                            cpuSlabTasks.add(task);
                            cpuSlabInputs.add(input);
                            continue;
                        }
                    }
                    if (lcaFlat) {
                        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult offHeapEncoded =
                            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                                voxels,
                                GoldLeafActivePinnedArena.global(),
                                Block::stateById,
                                Block::getId,
                                worldId
                            );
                        if (offHeapEncoded != null) {
                            encoded.add(new EncodedSectionAttachment(
                                task.sectionRef,
                                task.epoch,
                                offHeapEncoded.compactedBacking(),
                                offHeapEncoded.uniformFallback()
                            ));
                        } else {
                            final GoldLeafBlockSectionBacking coldBacking = encodeVoxelsToColdBacking(voxels, worldId);
                            final BlockState uniformState = coldBacking.uniformFallback();
                            encoded.add(new EncodedSectionAttachment(
                                task.sectionRef,
                                task.epoch,
                                coldBacking.backing().isCleanUniform() ? null : coldBacking,
                                uniformState
                            ));
                        }
                    } else {
                        final GoldLeafBlockSectionBacking coldBacking = encodeVoxelsToColdBacking(voxels, worldId);
                        final BlockState uniformState = coldBacking.uniformFallback();
                        encoded.add(new EncodedSectionAttachment(
                            task.sectionRef,
                            task.epoch,
                            coldBacking.backing().isCleanUniform() ? null : coldBacking,
                            uniformState
                        ));
                    }
                }
                if (cpuSlabInputs != null && !cpuSlabInputs.isEmpty() && isChunkStillLoaded(world, chunkRef.get())) {
                    final AutosaveLcaPackCoordinator.SlabBatchResult slabBatch =
                        AutosaveLcaPackCoordinator.packBatchToSlab(cpuSlabInputs, SectionPackSink.ATTACH_RAM);
                    final List<AutosaveLcaPackCoordinator.SlabSliceHandle> slices = slabBatch.slices();
                    for (int i = 0; i < cpuSlabTasks.size() && i < slices.size(); i++) {
                        final AutosaveLcaPackCoordinator.SlabSliceHandle slice = slices.get(i);
                        try {
                            final SectionSnapshotTask task = cpuSlabTasks.get(i);
                            final ColdSectionBackingSpi<BlockState> backing;
                            final BlockState uniformState;
                            if (slice.isUniform() || !slice.hasOffHeapSlice()) {
                                backing = null;
                                uniformState = resolveUniformFallback(slice.uniformStateId() >= 0
                                    ? slice.uniformStateId()
                                    : cpuSlabInputs.get(i).paletteRuntimeIds()[0]);
                            } else {
                                final GoldLeafOffHeapBlockSectionBacking offHeap = slice.tryActivateOffHeap(worldId);
                                backing = offHeap;
                                uniformState = offHeap != null
                                    ? offHeap.uniformFallback()
                                    : resolveUniformFallback(cpuSlabInputs.get(i).paletteRuntimeIds()[0]);
                            }
                            encoded.add(new EncodedSectionAttachment(task.sectionRef, task.epoch, backing, uniformState));
                        } finally {
                            slice.releaseAttachPin();
                        }
                    }
                }
                if (encoded.isEmpty() || !isChunkStillLoaded(world, chunkRef.get())) {
                    for (final EncodedSectionAttachment att : encoded) {
                        releaseAbortedBacking(att.backing);
                    }
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunk live = chunkRef.get();
                        if (!isChunkStillLoaded(world, live) || live.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                            for (final EncodedSectionAttachment att : encoded) {
                                releaseAbortedBacking(att.backing);
                            }
                            return;
                        }
                        for (final EncodedSectionAttachment att : encoded) {
                            final LevelChunkSection sec = att.sectionRef.get();
                            if (sec != null && tryAttachEncodedSection(world, live, sec, att.epoch, att.backing, att.uniformState)) {
                                this.generatedSectionsCompacted.incrementAndGet();
                            } else {
                                releaseAbortedBacking(att.backing);
                                this.epochFenceAborts.incrementAndGet();
                            }
                        }
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick generated-chunk section compaction failed for {} ({}, {})", worldId, chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        });
    }

    private void scheduleEntityRefreeze(
        final ServerLevel world,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        this.worker.schedule(() -> {
            try {
                if (!isChunkStillLoaded(world, chunkRef.get())) {
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        if (!isChunkStillLoaded(world, chunkRef.get())) {
                            return;
                        }
                        final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                        if (!LazyEntityHydrationPolicy.shouldRefreezeEntities(
                            world, chunkX, chunkZ, liveCfg != null ? liveCfg.storage : null
                        )) {
                            return;
                        }
                        final ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder holder =
                            ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler()
                                .chunkHolderManager.getChunkHolder(chunkX, chunkZ);
                        if (holder != null && holder.paper$tryRefreezeEntityChunk()) {
                            this.entityChunksRefrozen.incrementAndGet();
                        }
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick entity refreeze scheduling failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    public long entityChunksRefrozen() {
        return this.entityChunksRefrozen.get();
    }

    private void scheduleDirtyOffHeapLcaCompaction(
        final ServerLevel world,
        final String worldId,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final LevelChunkSection section,
        final GoldLeafOffHeapBlockSectionBacking offHeap,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        final WeakReference<GoldLeafOffHeapBlockSectionBacking> offHeapRef = new WeakReference<>(offHeap);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                final GoldLeafOffHeapBlockSectionBacking liveOffHeap = offHeapRef.get();
                if (sec == null || liveOffHeap == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                if (isAutosaveGpuPackEnabled() && isLcaFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                    final LcaSectionPackKernel.SectionInput input =
                        AutosaveLcaPackCoordinator.tryLeaseFromOffHeapBacking(liveOffHeap);
                    if (input != null) {
                        final String targetWorld = liveOffHeap.worldId() != null ? liveOffHeap.worldId() : worldId;
                        if (tryEnqueueForGpuBatch(new PendingGpuCompaction(
                            new WeakReference<>(world),
                            targetWorld,
                            chunkX,
                            chunkZ,
                            chunkRef,
                            sectionRef,
                            observedEpoch,
                            new WeakReference<>(liveOffHeap),
                            false,
                            CompactionKind.DIRTY,
                            input
                        ))) {
                            return;
                        }
                        input.releaseOffHeap();
                    }
                }
                final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult offHeapResult =
                    liveOffHeap.compactDirtyToOffHeapSlabOffThread(GoldLeafActivePinnedArena.global());
                if (offHeapResult == null) {
                    return;
                }
                final ColdSectionBackingSpi<BlockState> compactedBacking = offHeapResult.compactedBacking();
                final BlockState uniformFallback = offHeapResult.uniformFallback();
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunkSection attachSec = sectionRef.get();
                        final LevelChunk attachChunk = chunkRef.get();
                        if (attachSec == null
                            || !isChunkStillLoaded(world, attachChunk)
                            || attachSec.paper$getSectionEpoch() != observedEpoch
                            || attachSec.paper$getDirectBacking() != liveOffHeap) {
                            if (compactedBacking != null) {
                                compactedBacking.releaseSnapshotLease();
                            }
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (compactedBacking != null
                            && attachChunk != null
                            && !attachChunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                            compactedBacking.setOuterRingReadOnly(true);
                        }
                        if (compactedBacking instanceof GoldLeafOffHeapBlockSectionBacking oh && attachChunk != null) {
                            adoptBackingIntoChunk(attachChunk, attachSec, oh);
                        }
                        attachSec.paper$swapDirectBacking(observedEpoch, compactedBacking, uniformFallback);
                        this.dirtyCompactions.incrementAndGet();
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick off-heap `.lca` section compaction failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleDirtyLcaCompaction(
        final ServerLevel world,
        final String worldId,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final LevelChunkSection section,
        final GoldLeafDirectBlockSectionBacking directSec,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        final WeakReference<GoldLeafDirectBlockSectionBacking> lcaRef = new WeakReference<>(directSec);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                final GoldLeafDirectBlockSectionBacking liveLca = lcaRef.get();
                if (sec == null || liveLca == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                if (isAutosaveGpuPackEnabled() && isLcaFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                    final int[] voxels = liveLca.snapshotDirtyMergedVoxels();
                    if (voxels == null) {
                        return;
                    }
                    final LcaSectionPackKernel.SectionInput input =
                        AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                    if (input != null) {
                        final String targetWorld = liveLca.worldId() != null ? liveLca.worldId() : worldId;
                        if (tryEnqueueForGpuBatch(new PendingGpuCompaction(
                            new WeakReference<>(world),
                            targetWorld,
                            chunkX,
                            chunkZ,
                            chunkRef,
                            sectionRef,
                            observedEpoch,
                            new WeakReference<>(liveLca),
                            false,
                            CompactionKind.DIRTY,
                            input
                        ))) {
                            return;
                        }
                    }
                }
                final GoldLeafDirectBlockSectionBacking.CompactionResult result = liveLca.compactDirtyOffThread();
                if (result == null) {
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunkSection attachSec = sectionRef.get();
                        final LevelChunk attachChunk = chunkRef.get();
                        if (attachSec == null
                            || !isChunkStillLoaded(world, attachChunk)
                            || attachSec.paper$getSectionEpoch() != observedEpoch
                            || attachSec.paper$getColdBackingDirect() != liveLca) {
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (result.compactedBacking() == null) {
                            installUniformWithoutMaterializing(attachSec, result.uniformFallback());
                        } else {
                            if (attachChunk != null && !attachChunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                                result.compactedBacking().setOuterRingReadOnly(true);
                            }
                            attachSec.paper$swapDirectBacking(result.compactedBacking());
                        }
                        this.dirtyCompactions.incrementAndGet();
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick `.lca` section compaction failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleFlatToLcaCompaction(
        final ServerLevel world,
        final String worldId,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final LevelChunkSection section,
        final GoldLeafFlatBlockSectionBacking flat,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        final WeakReference<GoldLeafFlatBlockSectionBacking> flatRef = new WeakReference<>(flat);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                final GoldLeafFlatBlockSectionBacking liveFlat = flatRef.get();
                if (sec == null || liveFlat == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                final int[] voxels = new int[SECTION_VOXELS];
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    voxels[i] = Block.getId(liveFlat.getByIndex(i));
                }
                final String targetWorld = liveFlat.worldId() != null ? liveFlat.worldId() : worldId;
                final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                if (isAutosaveGpuPackEnabled() && isLcaFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                    final LcaSectionPackKernel.SectionInput input =
                        AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                    if (input != null && tryEnqueueForGpuBatch(new PendingGpuCompaction(
                        new WeakReference<>(world),
                        targetWorld,
                        chunkX,
                        chunkZ,
                        chunkRef,
                        sectionRef,
                        observedEpoch,
                        new WeakReference<>(liveFlat),
                        false,
                        CompactionKind.DIRTY,
                        input
                    ))) {
                        return;
                    }
                }
                final GoldLeafDirectBlockSectionBacking compacted =
                    GoldLeafDirectBlockSectionBacking.fromRuntimeVoxels(voxels, targetWorld, Block::stateById, Block::getId);
                final BlockState uniformFallback = compacted != null
                    ? compacted.uniformFallback()
                    : resolveUniformFallback(voxels[0]);
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunkSection attachSec = sectionRef.get();
                        final LevelChunk attachChunk = chunkRef.get();
                        if (attachSec == null
                            || !isChunkStillLoaded(world, attachChunk)
                            || attachSec.paper$getSectionEpoch() != observedEpoch
                            || attachSec.paper$getColdBackingDirect() != liveFlat) {
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (compacted == null) {
                            installUniformWithoutMaterializing(attachSec, uniformFallback);
                        } else {
                            if (attachChunk != null && !attachChunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                                compacted.setOuterRingReadOnly(true);
                            }
                            attachSec.paper$swapDirectBacking(compacted);
                        }
                        this.dirtyCompactions.incrementAndGet();
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick GPU flat -> `.lca` compaction failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleDirtyWarmCompaction(
        final ServerLevel world,
        final LevelChunk chunk,
        final LevelChunkSection section,
        final GoldLeafBlockSectionBacking gl,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        final WeakReference<GoldLeafBlockSectionBacking> glRef = new WeakReference<>(gl);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                final GoldLeafBlockSectionBacking liveGl = glRef.get();
                if (sec == null || liveGl == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                if (liveGl.dirtyCount() <= 0) {
                    if (liveGl.tryDemoteCleanToCold()) {
                        this.cleanDemotions.incrementAndGet();
                    }
                    return;
                }
                final int regSize = Math.max(2, Block.BLOCK_STATE_REGISTRY.size());
                final int globalBits = 32 - Integer.numberOfLeadingZeros(regSize - 1);
                if (liveGl.backing().compactFrozenOverlayOffThread(globalBits)) {
                    liveGl.tryDemoteCleanToCold();
                    this.dirtyCompactions.incrementAndGet();
                }
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick WARM_SPARSE section compaction failed", t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleHotMutableCompaction(
        final ServerLevel world,
        final String worldId,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final LevelChunkSection section,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                if (sec == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    chunkX,
                    chunkZ,
                    () -> {
                        final LevelChunkSection curSec = sectionRef.get();
                        if (curSec == null
                            || !isChunkStillLoaded(world, chunkRef.get())
                            || curSec.paper$getSectionEpoch() != observedEpoch
                            || curSec.paper$getColdBackingDirect() != null) {
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (!tryAcquireTaskSlot()) {
                            return;
                        }
                        final int[] voxels = snapshotSectionVoxels(curSec);
                        this.worker.execute(() -> {
                            try {
                                final LevelChunkSection bgSec = sectionRef.get();
                                if (bgSec == null || !isChunkStillLoaded(world, chunkRef.get()) || bgSec.paper$getSectionEpoch() != observedEpoch) {
                                    this.epochFenceAborts.incrementAndGet();
                                    return;
                                }
                                final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                                if (isAutosaveGpuPackEnabled() && isLcaFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                                    final LcaSectionPackKernel.SectionInput input =
                                        AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                                    if (input != null && tryEnqueueForGpuBatch(new PendingGpuCompaction(
                                        new WeakReference<>(world),
                                        worldId,
                                        chunkX,
                                        chunkZ,
                                        chunkRef,
                                        sectionRef,
                                        observedEpoch,
                                        null,
                                        true,
                                        CompactionKind.HOT_MUTABLE,
                                        input
                                    ))) {
                                        return;
                                    }
                                }
                                final ColdSectionBackingSpi<BlockState> toAttach;
                                final BlockState uniformState;
                                if (isLcaFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                                    final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult offHeapEncoded =
                                        GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                                            voxels,
                                            GoldLeafActivePinnedArena.global(),
                                            Block::stateById,
                                            Block::getId,
                                            worldId
                                        );
                                    if (offHeapEncoded != null) {
                                        toAttach = offHeapEncoded.compactedBacking();
                                        uniformState = offHeapEncoded.uniformFallback();
                                    } else {
                                        final GoldLeafBlockSectionBacking coldBacking = encodeVoxelsToColdBacking(voxels, worldId);
                                        uniformState = coldBacking.uniformFallback();
                                        toAttach = coldBacking.backing().isCleanUniform() ? null : coldBacking;
                                    }
                                } else {
                                    final GoldLeafBlockSectionBacking coldBacking = encodeVoxelsToColdBacking(voxels, worldId);
                                    uniformState = coldBacking.uniformFallback();
                                    toAttach = coldBacking.backing().isCleanUniform() ? null : coldBacking;
                                }
                                ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                                    chunkX,
                                    chunkZ,
                                    () -> {
                                        final LevelChunkSection attachSec = sectionRef.get();
                                        final LevelChunk attachChunk = chunkRef.get();
                                        if (attachSec != null && tryAttachEncodedSection(world, attachChunk, attachSec, observedEpoch, toAttach, uniformState)) {
                                            this.hotMutableCompactions.incrementAndGet();
                                        } else {
                                            this.epochFenceAborts.incrementAndGet();
                                        }
                                    },
                                    Priority.LOW
                                );
                            } catch (final Throwable t) {
                                if (t instanceof Error err) {
                                    throw err;
                                }
                                LOGGER.warn("Off-tick HOT_MUTABLE section compaction failed for {} ({}, {})", worldId, chunkX, chunkZ, t);
                            } finally {
                                this.pendingTasks.decrementAndGet();
                            }
                        });
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Quiet-window check failed for HOT_MUTABLE section in {} ({}, {})", worldId, chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    static boolean isLcaFlatEnabled(final GoldLeafConfig.@Nullable Storage storage) {
        return true;
    }

    // Defensive fallback when Block.stateById encounters an unmapped runtime state ID.
    @SuppressWarnings("java:S2583")
    private static BlockState resolveUniformFallback(final int runtimeStateId) {
        final BlockState state = Block.stateById(runtimeStateId);
        return state != null ? state : Block.stateById(0);
    }

    static boolean isChunkStillLoaded(final @Nullable ServerLevel world, final @Nullable LevelChunk chunk) {
        if (world == null) {
            return true;
        }
        if (chunk == null) {
            return false;
        }
        return world.getChunkIfLoadedImmediately(chunk.locX, chunk.locZ) == chunk;
    }

    /**
     * Epoch-fenced region-thread attachment helper: installs {@code coldBacking} onto
     * {@code section} if and only if {@code chunk} is still loaded, {@code section.paper$getSectionEpoch()}
     * matches {@code expectedEpoch}, and no cold backing is already attached ({@code S-002}, {@code F-001}).
     */
    static boolean tryAttachEncodedSection(
        final @Nullable ServerLevel world,
        final @Nullable LevelChunk chunk,
        final LevelChunkSection section,
        final int expectedEpoch,
        final @Nullable ColdSectionBackingSpi<BlockState> coldBacking,
        final BlockState uniformFallback
    ) {
        if (!isChunkStillLoaded(world, chunk)) {
            return false;
        }
        if (section.paper$getSectionEpoch() != expectedEpoch) {
            return false;
        }
        if (section.paper$getColdBackingDirect() != null) {
            return false;
        }
        if (coldBacking == null) {
            installUniformWithoutMaterializing(section, uniformFallback);
        } else {
            if (chunk != null && !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                coldBacking.setOuterRingReadOnly(true);
            }
            section.paper$swapDirectBacking(coldBacking);
        }
        return true;
    }

    private static void installUniformWithoutMaterializing(
        final LevelChunkSection section,
        final BlockState uniformState
    ) {
        if (section.paper$hasMaterializedStates()) {
            section.getStates().paper$installUniform(uniformState);
        } else {
            final ColdSectionBackingSpi<BlockState> prev = section.paper$getDirectBacking();
            section.paper$restoreUniformWithoutDetachingPrev(uniformState);
            if (prev != null) {
                prev.onDetachedFromContainer();
            }
        }
    }

    /**
     * Captures a 4,096-voxel YZX runtime block-state ID snapshot from a live {@link LevelChunkSection}.
     */
    public static int[] snapshotSectionVoxels(final LevelChunkSection section) {
        if (section.paper$hasMaterializedStates()) {
            return snapshotContainerVoxels(section.getStates());
        }
        final int[] voxels = new int[SECTION_VOXELS];
        for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
            voxels[pos12] = Block.getId(section.paper$getBlockStateByIndex(pos12));
        }
        return voxels;
    }

    private static int[] snapshotContainerVoxels(final PalettedContainer<BlockState> states) {
        final int[] voxels = new int[SECTION_VOXELS];
        for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
            voxels[pos12] = Block.getId(states.get(pos12));
        }
        return voxels;
    }

    /**
     * Encodes a 4,096-voxel YZX snapshot into a {@code UNIFORM} ({@code 0 B}) or {@code COLD_LCA}
     * ({@code baseFrame}-only, {@code compactIndex == null}) {@link GoldLeafBlockSectionBacking}.
     */
    public static GoldLeafBlockSectionBacking encodeVoxelsToColdBacking(
        final int[] voxels4096,
        final @Nullable String worldId
    ) {
        final LcaSectionBacking lcaBacking = LcaSectionBacking.fromRuntimeVoxelsCold(
            voxels4096,
            id -> {
                final BlockState s = Block.stateById(id);
                return s != null && !s.isAir();
            },
            id -> {
                final BlockState s = Block.stateById(id);
                return s != null && s.isRandomlyTicking();
            },
            id -> {
                final BlockState s = Block.stateById(id);
                return s != null && s.getFluidState().isRandomlyTicking();
            }
        );
        return new GoldLeafBlockSectionBacking(lcaBacking, worldId);
    }

    /**
     * Computes the hysteresis quiet-window delay in milliseconds from config and live JVM heap occupancy.
     */
    public static long computeEffectiveQuietWindowMillis(
        final int normalQuietTicks,
        final int pressureQuietTicks,
        final double heapPressureRatio,
        final double currentHeapOccupancy
    ) {
        final double clampedThreshold = Math.max(0.10, Math.min(0.95, heapPressureRatio));
        final int ticks = currentHeapOccupancy >= clampedThreshold
            ? Math.max(0, pressureQuietTicks)
            : Math.max(0, normalQuietTicks);
        return ticks * 50L;
    }

    private static long effectiveQuietWindowMillis(final GoldLeafConfig.Storage storage) {
        final Runtime rt = Runtime.getRuntime();
        final long maxMem = Math.max(1L, rt.maxMemory());
        final long usedMem = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        final double occupancy = (double) usedMem / (double) maxMem;
        return computeEffectiveQuietWindowMillis(
            storage.lcaCompactQuietWindowTicks,
            storage.lcaCompactPressureQuietWindowTicks,
            storage.lcaCompactHeapPressureRatio,
            occupancy
        );
    }

    private boolean tryAcquireTaskSlot() {
        while (true) {
            final int current = this.pendingTasks.get();
            if (current >= MAX_PENDING_TASKS) {
                return false;
            }
            if (this.pendingTasks.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public long cleanDemotions() {
        return this.cleanDemotions.get();
    }

    public long dirtyCompactions() {
        return this.dirtyCompactions.get();
    }

    public long hotMutableCompactions() {
        return this.hotMutableCompactions.get();
    }

    public long generatedSectionsCompacted() {
        return this.generatedSectionsCompacted.get();
    }

    public long epochFenceAborts() {
        return this.epochFenceAborts.get();
    }

    public long gpuBatchedCompactions() {
        return this.gpuBatchedCompactions.get();
    }

    public long gpuCompactionBatches() {
        return this.gpuCompactionBatches.get();
    }

    public String formatTelemetrySummary() {
        return "cleanDemotions=" + this.cleanDemotions.get()
            + " dirtyCompactions=" + this.dirtyCompactions.get()
            + " hotMutableCompactions=" + this.hotMutableCompactions.get()
            + " generatedSectionsCompacted=" + this.generatedSectionsCompacted.get()
            + " gpuBatchedCompactions=" + this.gpuBatchedCompactions.get()
            + " gpuCompactionBatches=" + this.gpuCompactionBatches.get()
            + " epochFenceAborts=" + this.epochFenceAborts.get()
            + " coordGpuPacked=" + AutosaveLcaPackCoordinator.totalGpuPackedSections()
            + " coordCpuFallback=" + AutosaveLcaPackCoordinator.totalCpuFallbackSections()
            + " coordMicroBatches=" + AutosaveLcaPackCoordinator.totalMicroBatches();
    }

    private static boolean isAutosaveGpuPackEnabled() {
        return AutosaveLcaPackCoordinator.isGpuPackingActive();
    }

    /**
     * Attempts to enqueue a 2..16-state `.lca` section snapshot into the bounded cross-chunk GPU
     * coalescing queue on {@code GoldLeaf-Section-Compactor} ({@code goldleaf-ADR-027} §3.1, {@code S-002}).
     * Returns {@code false} when the queue is at {@link #MAX_PENDING_GPU_BATCH} so callers fall
     * through immediately to local CPU compaction without accumulating unbounded heap snapshots.
     */
    private boolean tryEnqueueForGpuBatch(final PendingGpuCompaction item) {
        final boolean flushNow;
        synchronized (this.gpuBatchLock) {
            if (this.pendingGpuBatch.size() >= MAX_PENDING_GPU_BATCH) {
                return false;
            }
            this.pendingGpuBatch.add(item);
            final int minSections = GoldLeafWorkloadArbiter.global().currentPolicy().autosaveLcaPackMinSections();
            final int flushTarget = Math.min(LcaSectionPackKernel.MAX_SECTIONS_PER_MICRO_BATCH, Math.max(minSections, 32));
            if (this.pendingGpuBatch.size() >= flushTarget) {
                flushNow = true;
            } else {
                flushNow = false;
                if (this.pendingGpuFlushFuture == null || this.pendingGpuFlushFuture.isDone()) {
                    this.pendingGpuFlushFuture = this.worker.schedule(
                        this::flushPendingGpuBatch,
                        GPU_COALESCE_FLUSH_DELAY_MS,
                        TimeUnit.MILLISECONDS
                    );
                }
            }
        }
        if (flushNow) {
            flushPendingGpuBatch();
        }
        return true;
    }

    private void flushPendingGpuBatch() {
        final List<PendingGpuCompaction> drained;
        synchronized (this.gpuBatchLock) {
            final ScheduledFuture<?> scheduled = this.pendingGpuFlushFuture;
            this.pendingGpuFlushFuture = null;
            if (scheduled != null && !scheduled.isDone()) {
                scheduled.cancel(false);
            }
            if (this.pendingGpuBatch.isEmpty()) {
                return;
            }
            drained = new ArrayList<>(this.pendingGpuBatch);
            this.pendingGpuBatch.clear();
        }

        final List<PendingGpuCompaction> liveItems = new ArrayList<>(drained.size());
        final List<LcaSectionPackKernel.SectionInput> inputs = new ArrayList<>(drained.size());
        try {
            for (final PendingGpuCompaction item : drained) {
                final ServerLevel world = item.worldRef.get();
                final LevelChunk chunk = item.chunkRef.get();
                final LevelChunkSection sec = item.sectionRef.get();
                if (world == null || sec == null || !isChunkStillLoaded(world, chunk) || sec.paper$getSectionEpoch() != item.observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    continue;
                }
                liveItems.add(item);
                inputs.add(item.input);
            }
            if (liveItems.isEmpty()) {
                return;
            }

            final Map<ChunkAttachKey, List<GpuAttachEntry>> byChunk = new LinkedHashMap<>();
            boolean handledViaDirectSlab = false;
            if (shouldUseDirectSlabForGpuBatch(GoldLeafConfig.get(), GoldLeafActivePinnedArena.global().isOverOffHeapBudget())) {
                final AutosaveLcaPackCoordinator.SlabBatchResult slabBatch =
                    AutosaveLcaPackCoordinator.packBatchToSlab(inputs, SectionPackSink.ATTACH_RAM);
                if (slabBatch.gpuPackedCount() > 0) {
                    this.gpuBatchedCompactions.addAndGet(slabBatch.gpuPackedCount());
                }
                if (slabBatch.microBatchDispatches() > 0) {
                    this.gpuCompactionBatches.addAndGet(slabBatch.microBatchDispatches());
                }
                final List<AutosaveLcaPackCoordinator.SlabSliceHandle> slices = slabBatch.slices();
                if (slices.size() >= liveItems.size()) {
                    handledViaDirectSlab = true;
                    for (int i = 0; i < liveItems.size(); i++) {
                        final AutosaveLcaPackCoordinator.SlabSliceHandle slice = slices.get(i);
                        try {
                            final PendingGpuCompaction item = liveItems.get(i);
                            final ServerLevel world = item.worldRef.get();
                            if (world == null) {
                                this.epochFenceAborts.incrementAndGet();
                                continue;
                            }
                            final ColdSectionBackingSpi<BlockState> backing;
                            final BlockState uniformState;
                            if (slice.isUniform() || !slice.hasOffHeapSlice()) {
                                backing = null;
                                uniformState = resolveUniformFallback(slice.uniformStateId() >= 0
                                    ? slice.uniformStateId()
                                    : item.input.paletteRuntimeIds()[0]);
                            } else {
                                final GoldLeafOffHeapBlockSectionBacking offHeap = slice.tryActivateOffHeap(item.worldId);
                                backing = offHeap;
                                uniformState = offHeap != null
                                    ? offHeap.uniformFallback()
                                    : resolveUniformFallback(item.input.paletteRuntimeIds()[0]);
                            }
                            final ChunkAttachKey key = new ChunkAttachKey(world, item.chunkX, item.chunkZ);
                            byChunk.computeIfAbsent(key, ignored -> new ArrayList<>(4))
                                .add(new GpuAttachEntry(
                                    item.chunkRef,
                                    item.sectionRef,
                                    item.observedEpoch,
                                    item.expectedColdBackingRef,
                                    item.expectedNullColdBacking,
                                    item.kind,
                                    backing,
                                    uniformState
                                ));
                        } finally {
                            slice.releaseAttachPin();
                        }
                    }
                } else {
                    for (final AutosaveLcaPackCoordinator.SlabSliceHandle slice : slices) {
                        slice.releaseAttachPin();
                    }
                }
            }
            if (!handledViaDirectSlab) {
                final AutosaveLcaPackCoordinator.BatchResult batchResult =
                    AutosaveLcaPackCoordinator.packBatch(inputs);
                if (batchResult.gpuPackedCount() > 0) {
                    this.gpuBatchedCompactions.addAndGet(batchResult.gpuPackedCount());
                }
                if (batchResult.microBatchDispatches() > 0) {
                    this.gpuCompactionBatches.addAndGet(batchResult.microBatchDispatches());
                }
                final List<LcaSectionPackKernel.DecodedSection> decoded = batchResult.sections();
                for (int i = 0; i < liveItems.size(); i++) {
                    final PendingGpuCompaction item = liveItems.get(i);
                    final ServerLevel world = item.worldRef.get();
                    if (world == null) {
                        this.epochFenceAborts.incrementAndGet();
                        continue;
                    }
                    final LcaSectionPackKernel.DecodedSection dec = decoded.get(i);
                    final ColdSectionBackingSpi<BlockState> backing;
                    final BlockState uniformState;
                    if (dec.outMode() == LcaSectionPackKernel.OUT_MODE_UNIFORM || dec.lcaSection() == null) {
                        backing = null;
                        uniformState = resolveUniformFallback(dec.uniformStateId() >= 0
                            ? dec.uniformStateId()
                            : item.input.paletteRuntimeIds()[0]);
                    } else {
                        final LcaBlockSection lcaSection = dec.lcaSection();
                        final GoldLeafDirectBlockSectionBacking heapBacking = GoldLeafDirectBlockSectionBacking.fromExtracted(
                            lcaSection,
                            item.worldId,
                            Block::stateById,
                            Block::getId
                        );
                        backing = heapBacking;
                        uniformState = heapBacking != null
                            ? heapBacking.uniformFallback()
                            : resolveUniformFallback(item.input.paletteRuntimeIds()[0]);
                    }
                    final ChunkAttachKey key = new ChunkAttachKey(world, item.chunkX, item.chunkZ);
                    byChunk.computeIfAbsent(key, ignored -> new ArrayList<>(4))
                        .add(new GpuAttachEntry(
                            item.chunkRef,
                            item.sectionRef,
                            item.observedEpoch,
                            item.expectedColdBackingRef,
                            item.expectedNullColdBacking,
                            item.kind,
                            backing,
                            uniformState
                        ));
                }
            }
            for (final Map.Entry<ChunkAttachKey, List<GpuAttachEntry>> group : byChunk.entrySet()) {
                final ChunkAttachKey key = group.getKey();
                final List<GpuAttachEntry> entries = group.getValue();
                ((ChunkSystemServerLevel) key.world).moonrise$getChunkTaskScheduler().scheduleChunkTask(
                    key.chunkX,
                    key.chunkZ,
                    () -> attachGpuCompactedEntries(key.world, entries),
                    Priority.LOW
                );
            }
        } catch (final Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            LOGGER.warn("[GoldLeaf-Arbiter S-004] Coalesced GPU background compaction batch failed ({} sections)", liveItems.size(), t);
        } finally {
            for (final PendingGpuCompaction item : drained) {
                item.input.releaseOffHeap();
            }
        }
    }

    private void attachGpuCompactedEntries(final ServerLevel world, final List<GpuAttachEntry> entries) {
        for (final GpuAttachEntry entry : entries) {
            final LevelChunk chunk = entry.chunkRef.get();
            final LevelChunkSection sec = entry.sectionRef.get();
            if (sec == null || !isChunkStillLoaded(world, chunk) || sec.paper$getSectionEpoch() != entry.observedEpoch) {
                releaseAbortedBacking(entry.backing);
                this.epochFenceAborts.incrementAndGet();
                continue;
            }
            if (entry.kind == CompactionKind.GENERATED && chunk != null && chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                releaseAbortedBacking(entry.backing);
                this.epochFenceAborts.incrementAndGet();
                continue;
            }
            final ColdSectionBackingSpi<BlockState> currentCold = sec.paper$getColdBackingDirect();
            if (entry.expectedNullColdBacking) {
                if (currentCold != null) {
                    releaseAbortedBacking(entry.backing);
                    this.epochFenceAborts.incrementAndGet();
                    continue;
                }
            } else {
                final ColdSectionBackingSpi<BlockState> expected = entry.expectedColdBackingRef != null
                    ? entry.expectedColdBackingRef.get()
                    : null;
                if (expected == null || currentCold != expected) {
                    releaseAbortedBacking(entry.backing);
                    this.epochFenceAborts.incrementAndGet();
                    continue;
                }
            }
            if (entry.backing == null) {
                installUniformWithoutMaterializing(sec, entry.uniformState);
            } else {
                if (chunk != null && !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                    entry.backing.setOuterRingReadOnly(true);
                }
                if (entry.backing instanceof GoldLeafOffHeapBlockSectionBacking oh && chunk != null) {
                    adoptBackingIntoChunk(chunk, sec, oh);
                }
                sec.paper$swapDirectBacking(entry.backing);
            }
            switch (entry.kind) {
                case DIRTY -> this.dirtyCompactions.incrementAndGet();
                case HOT_MUTABLE -> this.hotMutableCompactions.incrementAndGet();
                case GENERATED -> this.generatedSectionsCompacted.incrementAndGet();
            }
        }
    }

    static boolean shouldUseDirectSlabForGpuBatch(
        final @Nullable GoldLeafConfig cfg,
        final boolean overOffHeapBudget
    ) {
        return !overOffHeapBudget
            && cfg != null
            && cfg.compute != null
            && cfg.compute.arbiter != null
            && cfg.compute.arbiter.autosaveLcaPackDirectSlab;
    }

    private static void adoptBackingIntoChunk(
        final LevelChunk chunk,
        final LevelChunkSection section,
        final GoldLeafOffHeapBlockSectionBacking backing
    ) {
        final int count = chunk.paper$getSectionCountRaw();
        for (int i = 0; i < count; i++) {
            if (chunk.paper$getSectionIfMaterialized(i) == section) {
                backing.adoptIntoChunkLeaseGroup(GoldLeafChunkOffHeapLeaseGroup.getOrCreateForChunk(chunk), i);
                return;
            }
        }
    }

    private static void releaseAbortedBacking(final @Nullable ColdSectionBackingSpi<BlockState> backing) {
        if (backing != null) {
            backing.releaseSnapshotLease();
        }
    }

    private enum CompactionKind {
        DIRTY,
        HOT_MUTABLE,
        GENERATED
    }

    private record PendingGpuCompaction(
        WeakReference<ServerLevel> worldRef,
        String worldId,
        int chunkX,
        int chunkZ,
        WeakReference<LevelChunk> chunkRef,
        WeakReference<LevelChunkSection> sectionRef,
        int observedEpoch,
        @Nullable WeakReference<ColdSectionBackingSpi<BlockState>> expectedColdBackingRef,
        boolean expectedNullColdBacking,
        CompactionKind kind,
        LcaSectionPackKernel.SectionInput input
    ) {
    }

    private record ChunkAttachKey(ServerLevel world, int chunkX, int chunkZ) {
    }

    private record GpuAttachEntry(
        WeakReference<LevelChunk> chunkRef,
        WeakReference<LevelChunkSection> sectionRef,
        int observedEpoch,
        @Nullable WeakReference<ColdSectionBackingSpi<BlockState>> expectedColdBackingRef,
        boolean expectedNullColdBacking,
        CompactionKind kind,
        @Nullable ColdSectionBackingSpi<BlockState> backing,
        BlockState uniformState
    ) {
    }

    private record SectionSnapshotTask(
        WeakReference<LevelChunkSection> sectionRef,
        int epoch,
        PalettedContainer<BlockState> statesCopy
    ) {
    }

    private record EncodedSectionAttachment(
        WeakReference<LevelChunkSection> sectionRef,
        int epoch,
        @Nullable ColdSectionBackingSpi<BlockState> backing,
        BlockState uniformState
    ) {
    }
}
