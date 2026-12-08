package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaModeAPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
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
 */
public final class GoldLeafSectionLifecycleManager implements SectionLifecycleSpi {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafSectionLifecycleManager.class);
    private static final int MAX_PENDING_TASKS = 4096;
    private static final int SECTION_VOXELS = LcaSectionBacking.BULK_4096_CAPACITY;
    private static final long OUTER_RING_COLD_DEMOTE_DELAY_MS = 1_000L;
    private static final long GPU_COALESCE_FLUSH_DELAY_MS = 50L;
    private static final long ARENA_MAINTENANCE_INTERVAL_SECONDS = 10L;
    private static final long DEFRAG_MIN_RETIRED_AGE_SECONDS = 10L;
    private static final int DEFRAG_MAX_SECTIONS_PER_PASS = 256;
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final boolean BENCH_COMPACTION_TELEMETRY = Boolean.getBoolean("goldleaf.bench.compactionTelemetry");

    private static final GoldLeafSectionLifecycleManager GLOBAL = new GoldLeafSectionLifecycleManager();

    private final ScheduledThreadPoolExecutor worker;
    private final AtomicInteger pendingTasks = new AtomicInteger();
    private final AtomicLong cleanDemotions = new AtomicLong();
    private final AtomicLong dirtyCompactions = new AtomicLong();
    private final AtomicLong hotMutableCompactions = new AtomicLong();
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

        if (cfg.storage.lazyEntityHydration && cfg.storage.lazyEntityRefreeze) {
            scheduleEntityRefreeze(world, chunk, chunkX, chunkZ, quietDelayMs);
        }

        if (!cfg.storage.lcaNativeSectionBacking) {
            return;
        }
        final LevelChunkSection[] sections = chunk.getSections();
        if (sections == null || sections.length == 0) {
            return;
        }
        final String worldId = world.dimension().identifier().toString();
        final boolean outerRing = !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING);

        for (final LevelChunkSection section : sections) {
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            final PalettedContainer<BlockState> states = section.getStates();
            final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
            if (cold != null) {
                if (outerRing) {
                    cold.setOuterRingReadOnly(true);
                }
                if (cold instanceof GoldLeafFlatBlockSectionBacking flat) {
                    // Compact GPU-written flat sections (1,024-2,048 B) into standard Mode A (~451 B) off-tick.
                    scheduleFlatToModeACompaction(world, worldId, chunk, chunkX, chunkZ, section, flat, quietDelayMs);
                } else if (cold.dirtyCount() == 0) {
                    if (cold.tryDemoteCleanToCold()) {
                        this.cleanDemotions.incrementAndGet();
                    }
                } else if (cold instanceof GoldLeafOffHeapModeABlockSectionBacking offHeap) {
                    scheduleDirtyOffHeapModeACompaction(world, worldId, chunk, chunkX, chunkZ, section, offHeap, quietDelayMs);
                } else if (cold instanceof GoldLeafModeABlockSectionBacking modeA) {
                    scheduleDirtyModeACompaction(world, worldId, chunk, chunkX, chunkZ, section, modeA, quietDelayMs);
                } else if (cold instanceof GoldLeafBlockSectionBacking gl) {
                    scheduleDirtyWarmCompaction(world, chunk, section, gl, quietDelayMs);
                }
            } else if (states.data.storage() instanceof SimpleBitStorage) {
                scheduleHotMutableCompaction(world, worldId, chunk, chunkX, chunkZ, section, quietDelayMs);
            }
        }
    }

    @Override
    public void onChunkPromotedToTicking(final ServerLevel world, final LevelChunk chunk) {
        setChunkOuterRingReadOnly(chunk, false);
    }

    static void setChunkOuterRingReadOnly(final @Nullable LevelChunk chunk, final boolean outerRingReadOnly) {
        if (chunk == null) {
            return;
        }
        final LevelChunkSection[] sections = chunk.getSections();
        if (sections == null) {
            return;
        }
        for (final LevelChunkSection section : sections) {
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            final ColdSectionBackingSpi<BlockState> cold = section.getStates().paper$getColdBacking();
            if (cold != null) {
                cold.setOuterRingReadOnly(outerRingReadOnly);
            }
        }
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
                        final LevelChunkSection[] sections = current.getSections();
                        if (sections == null) {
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
                        for (final LevelChunkSection section : sections) {
                            if (section == null || section.hasOnlyAir()) {
                                continue;
                            }
                            final PalettedContainer<BlockState> states = section.getStates();
                            final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
                            if (cold != null) {
                                cold.setOuterRingReadOnly(true);
                                if (cold.dirtyCount() == 0 && cold.tryDemoteCleanToCold()) {
                                    this.cleanDemotions.incrementAndGet();
                                }
                            } else if (allowCompact && states.data.storage() instanceof SimpleBitStorage) {
                                if (mcaSnapshots == null) {
                                    mcaSnapshots = new ArrayList<>(8);
                                }
                                mcaSnapshots.add(new SectionSnapshotTask(
                                    new WeakReference<>(section),
                                    section.paper$getSectionEpoch(),
                                    states.copy()
                                ));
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
        if (idleTtlSec > 0) {
            arena.evictIdlePooledSlabs(TimeUnit.SECONDS.toNanos(idleTtlSec), nowNanos);
        }
        final double defragThreshold = cfg.storage.slabDefragOccupancyThreshold;
        if (defragThreshold > 0.0) {
            arena.evacuateSparseSlabs(
                defragThreshold,
                TimeUnit.SECONDS.toNanos(DEFRAG_MIN_RETIRED_AGE_SECONDS),
                DEFRAG_MAX_SECTIONS_PER_PASS,
                nowNanos
            );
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
        // Both "always" and "auto" compact FULL-only outer-ring chunks off-tick across all heap sizes,
        // bounded by MAX_PENDING_TASKS and GoldLeafActivePinnedArena.isOverOffHeapBudget() (goldleaf-ADR-037).
        return true;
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
            dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure.currentJvmHeapOccupancy()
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
                        final LevelChunkSection[] sections = current.getSections();
                        if (sections == null || sections.length == 0) {
                            return;
                        }
                        // Capture cheap PalettedContainer#copy() on the region tick thread (single array copy,
                        // avoiding a 4,096-voxel loop on the tick thread; S-005).
                        final List<SectionSnapshotTask> snapshots = new ArrayList<>(8);
                        for (final LevelChunkSection section : sections) {
                            if (section == null || section.hasOnlyAir()) {
                                continue;
                            }
                            final PalettedContainer<BlockState> states = section.getStates();
                            final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
                            if (cold != null) {
                                cold.setOuterRingReadOnly(true);
                                continue;
                            }
                            if (!(states.data.storage() instanceof SimpleBitStorage)) {
                                continue;
                            }
                            snapshots.add(new SectionSnapshotTask(
                                new WeakReference<>(section),
                                section.paper$getSectionEpoch(),
                                states.copy()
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
                final boolean modeAFlat = isModeAFlatEnabled(cfg.storage);
                final boolean useGpuBatch = modeAFlat && isAutosaveGpuPackEnabled();
                final boolean useDirectSlab = modeAFlat
                    && cfg.compute != null
                    && cfg.compute.arbiter != null
                    && cfg.compute.arbiter.autosaveLcaPackDirectSlab
                    && !GoldLeafActivePinnedArena.global().isOverOffHeapBudget();
                final List<EncodedSectionAttachment> encoded = new ArrayList<>(snapshots.size());
                final List<SectionSnapshotTask> cpuSlabTasks = useDirectSlab && !useGpuBatch ? new ArrayList<>(snapshots.size()) : null;
                final List<LcaModeAPackKernel.SectionInput> cpuSlabInputs = useDirectSlab && !useGpuBatch ? new ArrayList<>(snapshots.size()) : null;
                for (final SectionSnapshotTask task : snapshots) {
                    final LevelChunkSection sec = task.sectionRef.get();
                    if (sec == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != task.epoch) {
                        this.epochFenceAborts.incrementAndGet();
                        continue;
                    }
                    final int[] voxels = snapshotContainerVoxels(task.statesCopy);
                    if (useGpuBatch) {
                        final LcaModeAPackKernel.SectionInput input =
                            AutosaveLcaModeAPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                        if (input != null) {
                            enqueueForGpuBatch(new PendingGpuCompaction(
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
                            ));
                            continue;
                        }
                    }
                    if (cpuSlabInputs != null) {
                        final LcaModeAPackKernel.SectionInput input =
                            AutosaveLcaModeAPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                        if (input != null) {
                            cpuSlabTasks.add(task);
                            cpuSlabInputs.add(input);
                            continue;
                        }
                    }
                    if (modeAFlat) {
                        final GoldLeafModeABlockSectionBacking modeABacking =
                            GoldLeafModeABlockSectionBacking.fromRuntimeVoxels(
                                voxels, worldId, Block::stateById, Block::getId
                            );
                        final BlockState uniformState = modeABacking != null
                            ? modeABacking.uniformFallback()
                            : resolveUniformFallback(voxels[0]);
                        encoded.add(new EncodedSectionAttachment(
                            task.sectionRef,
                            task.epoch,
                            modeABacking,
                            uniformState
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
                }
                if (cpuSlabInputs != null && !cpuSlabInputs.isEmpty() && isChunkStillLoaded(world, chunkRef.get())) {
                    final AutosaveLcaModeAPackCoordinator.SlabBatchResult slabBatch =
                        AutosaveLcaModeAPackCoordinator.packBatchToSlab(cpuSlabInputs, SectionPackSink.ATTACH_RAM);
                    final List<AutosaveLcaModeAPackCoordinator.SlabSliceHandle> slices = slabBatch.slices();
                    for (int i = 0; i < cpuSlabTasks.size() && i < slices.size(); i++) {
                        final AutosaveLcaModeAPackCoordinator.SlabSliceHandle slice = slices.get(i);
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
                                final GoldLeafOffHeapModeABlockSectionBacking offHeap = slice.tryActivateOffHeap(worldId);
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

    private void scheduleDirtyOffHeapModeACompaction(
        final ServerLevel world,
        final String worldId,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final LevelChunkSection section,
        final GoldLeafOffHeapModeABlockSectionBacking offHeap,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        final WeakReference<GoldLeafOffHeapModeABlockSectionBacking> offHeapRef = new WeakReference<>(offHeap);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                final GoldLeafOffHeapModeABlockSectionBacking liveOffHeap = offHeapRef.get();
                if (sec == null || liveOffHeap == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                if (isAutosaveGpuPackEnabled() && isModeAFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                    final int[] voxels = liveOffHeap.snapshotDirtyMergedVoxels();
                    if (voxels == null) {
                        return;
                    }
                    final LcaModeAPackKernel.SectionInput input =
                        AutosaveLcaModeAPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                    if (input != null) {
                        final String targetWorld = liveOffHeap.worldId() != null ? liveOffHeap.worldId() : worldId;
                        enqueueForGpuBatch(new PendingGpuCompaction(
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
                        ));
                        return;
                    }
                }
                final GoldLeafModeABlockSectionBacking.CompactionResult result = liveOffHeap.compactDirtyOffThread();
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
                            || attachSec.getStates().paper$getColdBacking() != liveOffHeap) {
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (result.compactedBacking() == null) {
                            attachSec.getStates().paper$installUniform(result.uniformFallback());
                        } else {
                            if (attachChunk != null && !attachChunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                                result.compactedBacking().setOuterRingReadOnly(true);
                            }
                            attachSec.getStates().paper$attachColdBacking(result.compactedBacking(), result.uniformFallback());
                        }
                        this.dirtyCompactions.incrementAndGet();
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick off-heap Mode A section compaction failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleDirtyModeACompaction(
        final ServerLevel world,
        final String worldId,
        final LevelChunk chunk,
        final int chunkX,
        final int chunkZ,
        final LevelChunkSection section,
        final GoldLeafModeABlockSectionBacking modeA,
        final long delayMs
    ) {
        if (!tryAcquireTaskSlot()) {
            return;
        }
        final int observedEpoch = section.paper$getSectionEpoch();
        final WeakReference<LevelChunk> chunkRef = new WeakReference<>(chunk);
        final WeakReference<LevelChunkSection> sectionRef = new WeakReference<>(section);
        final WeakReference<GoldLeafModeABlockSectionBacking> modeARef = new WeakReference<>(modeA);
        this.worker.schedule(() -> {
            try {
                final LevelChunkSection sec = sectionRef.get();
                final GoldLeafModeABlockSectionBacking liveModeA = modeARef.get();
                if (sec == null || liveModeA == null || !isChunkStillLoaded(world, chunkRef.get()) || sec.paper$getSectionEpoch() != observedEpoch) {
                    this.epochFenceAborts.incrementAndGet();
                    return;
                }
                final GoldLeafConfig liveCfg = GoldLeafConfig.get();
                if (isAutosaveGpuPackEnabled() && isModeAFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                    final int[] voxels = liveModeA.snapshotDirtyMergedVoxels();
                    if (voxels == null) {
                        return;
                    }
                    final LcaModeAPackKernel.SectionInput input =
                        AutosaveLcaModeAPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                    if (input != null) {
                        final String targetWorld = liveModeA.worldId() != null ? liveModeA.worldId() : worldId;
                        enqueueForGpuBatch(new PendingGpuCompaction(
                            new WeakReference<>(world),
                            targetWorld,
                            chunkX,
                            chunkZ,
                            chunkRef,
                            sectionRef,
                            observedEpoch,
                            new WeakReference<>(liveModeA),
                            false,
                            CompactionKind.DIRTY,
                            input
                        ));
                        return;
                    }
                }
                final GoldLeafModeABlockSectionBacking.CompactionResult result = liveModeA.compactDirtyOffThread();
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
                            || attachSec.getStates().paper$getColdBacking() != liveModeA) {
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (result.compactedBacking() == null) {
                            attachSec.getStates().paper$installUniform(result.uniformFallback());
                        } else {
                            if (attachChunk != null && !attachChunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                                result.compactedBacking().setOuterRingReadOnly(true);
                            }
                            attachSec.getStates().paper$attachColdBacking(result.compactedBacking(), result.uniformFallback());
                        }
                        this.dirtyCompactions.incrementAndGet();
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick Mode A section compaction failed for ({}, {})", chunkX, chunkZ, t);
            } finally {
                this.pendingTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleFlatToModeACompaction(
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
                if (isAutosaveGpuPackEnabled() && isModeAFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                    final LcaModeAPackKernel.SectionInput input =
                        AutosaveLcaModeAPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                    if (input != null) {
                        enqueueForGpuBatch(new PendingGpuCompaction(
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
                        ));
                        return;
                    }
                }
                final GoldLeafModeABlockSectionBacking compacted =
                    GoldLeafModeABlockSectionBacking.fromRuntimeVoxels(voxels, targetWorld, Block::stateById, Block::getId);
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
                            || attachSec.getStates().paper$getColdBacking() != liveFlat) {
                            this.epochFenceAborts.incrementAndGet();
                            return;
                        }
                        if (compacted == null) {
                            attachSec.getStates().paper$installUniform(uniformFallback);
                        } else {
                            if (attachChunk != null && !attachChunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                                compacted.setOuterRingReadOnly(true);
                            }
                            attachSec.getStates().paper$attachColdBacking(compacted, uniformFallback);
                        }
                        this.dirtyCompactions.incrementAndGet();
                    },
                    Priority.LOW
                );
            } catch (final Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.warn("Off-tick GPU flat -> Mode A compaction failed for ({}, {})", chunkX, chunkZ, t);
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
                            || curSec.getStates().paper$getColdBacking() != null) {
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
                                if (isAutosaveGpuPackEnabled() && isModeAFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                                    final LcaModeAPackKernel.SectionInput input =
                                        AutosaveLcaModeAPackCoordinator.trySnapshotFromRuntimeVoxels(voxels);
                                    if (input != null) {
                                        enqueueForGpuBatch(new PendingGpuCompaction(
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
                                        ));
                                        return;
                                    }
                                }
                                final ColdSectionBackingSpi<BlockState> toAttach;
                                final BlockState uniformState;
                                if (isModeAFlatEnabled(liveCfg != null ? liveCfg.storage : null)) {
                                    final GoldLeafModeABlockSectionBacking modeABacking =
                                        GoldLeafModeABlockSectionBacking.fromRuntimeVoxels(
                                            voxels, worldId, Block::stateById, Block::getId
                                        );
                                    toAttach = modeABacking;
                                    uniformState = modeABacking != null
                                        ? modeABacking.uniformFallback()
                                        : resolveUniformFallback(voxels[0]);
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

    static boolean isModeAFlatEnabled(final GoldLeafConfig.@Nullable Storage storage) {
        if (storage == null) {
            return true;
        }
        return !("mode-b".equalsIgnoreCase(storage.lcaMode)
            || "archival".equalsIgnoreCase(storage.lcaMode)
            || storage.lcaModeBLcd2);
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
        final PalettedContainer<BlockState> states = section.getStates();
        if (states.paper$getColdBacking() != null) {
            return false;
        }
        if (coldBacking == null) {
            states.paper$installUniform(uniformFallback);
        } else {
            if (chunk != null && !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                coldBacking.setOuterRingReadOnly(true);
            }
            states.paper$attachColdBacking(coldBacking, uniformFallback);
        }
        return true;
    }

    /**
     * Captures a 4,096-voxel YZX runtime block-state ID snapshot from a live {@link LevelChunkSection}.
     */
    public static int[] snapshotSectionVoxels(final LevelChunkSection section) {
        return snapshotContainerVoxels(section.getStates());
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
            + " coordGpuPacked=" + AutosaveLcaModeAPackCoordinator.totalGpuPackedSections()
            + " coordCpuFallback=" + AutosaveLcaModeAPackCoordinator.totalCpuFallbackSections()
            + " coordMicroBatches=" + AutosaveLcaModeAPackCoordinator.totalMicroBatches();
    }

    private static boolean isAutosaveGpuPackEnabled() {
        return AutosaveLcaModeAPackCoordinator.isGpuPackingActive();
    }

    /**
     * Enqueues a 2..16-state Mode A section snapshot into the single-threaded cross-chunk GPU
     * coalescing queue on {@code GoldLeaf-Section-Compactor} ({@code goldleaf-ADR-027} §3.1).
     */
    private void enqueueForGpuBatch(final PendingGpuCompaction item) {
        final boolean flushNow;
        synchronized (this.gpuBatchLock) {
            this.pendingGpuBatch.add(item);
            final int minSections = GoldLeafWorkloadArbiter.global().currentPolicy().autosaveLcaPackMinSections();
            final int flushTarget = Math.min(LcaModeAPackKernel.MAX_SECTIONS_PER_MICRO_BATCH, Math.max(minSections, 32));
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
        final List<LcaModeAPackKernel.SectionInput> inputs = new ArrayList<>(drained.size());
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

        try {
            final Map<ChunkAttachKey, List<GpuAttachEntry>> byChunk = new LinkedHashMap<>();
            if (GoldLeafConfig.get().compute.arbiter.autosaveLcaPackDirectSlab) {
                final AutosaveLcaModeAPackCoordinator.SlabBatchResult slabBatch =
                    AutosaveLcaModeAPackCoordinator.packBatchToSlab(inputs, SectionPackSink.ATTACH_RAM);
                if (slabBatch.gpuPackedCount() > 0) {
                    this.gpuBatchedCompactions.addAndGet(slabBatch.gpuPackedCount());
                }
                if (slabBatch.microBatchDispatches() > 0) {
                    this.gpuCompactionBatches.addAndGet(slabBatch.microBatchDispatches());
                }
                final List<AutosaveLcaModeAPackCoordinator.SlabSliceHandle> slices = slabBatch.slices();
                for (int i = 0; i < liveItems.size(); i++) {
                    final AutosaveLcaModeAPackCoordinator.SlabSliceHandle slice = slices.get(i);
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
                            final GoldLeafOffHeapModeABlockSectionBacking offHeap = slice.tryActivateOffHeap(item.worldId);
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
                final AutosaveLcaModeAPackCoordinator.BatchResult batchResult =
                    AutosaveLcaModeAPackCoordinator.packBatch(inputs);
                if (batchResult.gpuPackedCount() > 0) {
                    this.gpuBatchedCompactions.addAndGet(batchResult.gpuPackedCount());
                }
                if (batchResult.microBatchDispatches() > 0) {
                    this.gpuCompactionBatches.addAndGet(batchResult.microBatchDispatches());
                }
                final List<LcaModeAPackKernel.DecodedSection> decoded = batchResult.sections();
                for (int i = 0; i < liveItems.size(); i++) {
                    final PendingGpuCompaction item = liveItems.get(i);
                    final ServerLevel world = item.worldRef.get();
                    if (world == null) {
                        this.epochFenceAborts.incrementAndGet();
                        continue;
                    }
                    final LcaModeAPackKernel.DecodedSection dec = decoded.get(i);
                    final ColdSectionBackingSpi<BlockState> backing;
                    final BlockState uniformState;
                    if (dec.outMode() == LcaModeAPackKernel.OUT_MODE_UNIFORM || dec.modeASection() == null) {
                        backing = null;
                        uniformState = resolveUniformFallback(dec.uniformStateId() >= 0
                            ? dec.uniformStateId()
                            : item.input.paletteRuntimeIds()[0]);
                    } else {
                        final LcaModeABlockSection modeA = dec.modeASection();
                        final GoldLeafModeABlockSectionBacking heapBacking = GoldLeafModeABlockSectionBacking.fromExtracted(
                            modeA,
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
            final PalettedContainer<BlockState> states = sec.getStates();
            final ColdSectionBackingSpi<BlockState> currentCold = states.paper$getColdBacking();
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
                states.paper$installUniform(entry.uniformState);
            } else {
                if (chunk != null && !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
                    entry.backing.setOuterRingReadOnly(true);
                }
                states.paper$attachColdBacking(entry.backing, entry.uniformState);
            }
            switch (entry.kind) {
                case DIRTY -> this.dirtyCompactions.incrementAndGet();
                case HOT_MUTABLE -> this.hotMutableCompactions.incrementAndGet();
                case GENERATED -> this.generatedSectionsCompacted.incrementAndGet();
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
        LcaModeAPackKernel.SectionInput input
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
