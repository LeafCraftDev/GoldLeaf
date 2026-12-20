package dev.leafcraft.goldleaf.compat;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.spi.PlayerWorkingSetPagerSpi;
import dev.leafcraft.goldleaf.lod.GoldLeafLodService;
import dev.leafcraft.goldleaf.network.DirectLcaVisualStreamer;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntFunction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick cold {@code .lca} direct section-mutation executor for unloaded chunks with no live
 * {@code NewChunkHolder} ({@code goldleaf-ADR-044} §8.3, {@code goldleaf-ADR-005},
 * {@code goldleaf-ADR-040}, {@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Splices dirty {@code 16x16x16} sections directly onto persisted {@code LCA-ICD-3.0} chunk
 * frames via {@link LcaRegionStorageProvider#commitAndGetSplicedChunkFrameCoW} without allocating
 * a {@code NewChunkHolder}, {@code LevelChunk}, {@code LevelChunkSection[]}, or waking any Folia
 * regionizer thread. Any ineligible chunk (non-{@code .lca}, ungenerated, non-{@code full},
 * tall {@code > 32} sections, block-entity source/target, write-fenced shard, or concurrent
 * {@code NewChunkHolder} creation) fails closed back to the live {@code getChunkAtAsync} path.</p>
 *
 * @governedBy goldleaf-ADR-044, goldleaf-ADR-005, goldleaf-ADR-040, goldleaf-ADR-052
 * @trace S-001, S-002, S-003, S-004, S-005, F-001
 */
final class ColdLcaDirectBlockEditExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(ColdLcaDirectBlockEditExecutor.class);

    static final int STATUS_ORDINAL_FULL = 0xFF;
    private static final int MAX_COW_SECTIONS = 32;
    private static final int SECTION_VOXELS = 4096;
    private static final int STANDARD_HEIGHTMAP_COUNT = 6;
    private static final int LOCK_STRIPE_COUNT = 1024;

    private static final int BP_FLAG_EMPTY_BLOCK_ENTITIES = 1;
    private static final int BP_FLAG_IS_LIGHT_ON = 8;
    private static final int BP_FLAG_EMPTY_POST_PROCESSING = 32;
    private static final int BP_FLAG_STARLIGHT_VERSION = 64;
    private static final int BP_FLAG_LOW_BOUNDARY = 128;
    private static final int BP_FLAG_HIGH_BOUNDARY = 256;
    private static final int BP_FLAG_SECONDARY_HEIGHTMAPS = 512;
    private static final int BP_FLAG_PRIMARY_MBNL_HEIGHTMAP = 8192;

    private static final byte[] SENTINEL_INELIGIBLE_RESIDUAL = new byte[0];

    private static final Object[] CHUNK_MUTEX_STRIPES = new Object[LOCK_STRIPE_COUNT];

    static {
        for (int i = 0; i < LOCK_STRIPE_COUNT; i++) {
            CHUNK_MUTEX_STRIPES[i] = new Object();
        }
    }

    private static final AtomicInteger IO_THREAD_SEQ = new AtomicInteger(1);
    private static final Executor DEFAULT_IO_EXECUTOR = Executors.newFixedThreadPool(
        Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)),
        runnable -> {
            final Thread t = new Thread(runnable, "GoldLeaf-ColdLcaEdit-IO-" + IO_THREAD_SEQ.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    );

    private static final AtomicLong COLD_CHUNKS_MUTATED = new AtomicLong();
    private static final AtomicLong COLD_BLOCKS_APPLIED = new AtomicLong();
    private static final AtomicLong COLD_FALLBACKS_TO_LIVE = new AtomicLong();
    private static final AtomicLong COLD_POST_COMMIT_REPLAYS = new AtomicLong();

    enum Outcome {
        APPLIED,
        FALLBACK_LIVE,
        REPLAY_ON_LIVE
    }

    record ColdEditResult(
        Outcome outcome,
        int appliedBlocks,
        int sectionsTouched
    ) {
        static final ColdEditResult FALLBACK = new ColdEditResult(Outcome.FALLBACK_LIVE, 0, 0);
    }

    private ColdLcaDirectBlockEditExecutor() {
    }

    static Executor ioExecutor() {
        return DEFAULT_IO_EXECUTOR;
    }

    static long coldChunksMutated() {
        return COLD_CHUNKS_MUTATED.get();
    }

    static long coldBlocksApplied() {
        return COLD_BLOCKS_APPLIED.get();
    }

    static long coldFallbacksToLive() {
        return COLD_FALLBACKS_TO_LIVE.get();
    }

    static long coldPostCommitReplays() {
        return COLD_POST_COMMIT_REPLAYS.get();
    }

    static void resetMetricsForTest() {
        COLD_CHUNKS_MUTATED.set(0L);
        COLD_BLOCKS_APPLIED.set(0L);
        COLD_FALLBACKS_TO_LIVE.set(0L);
        COLD_POST_COMMIT_REPLAYS.set(0L);
    }

    static @Nullable LcaRegionStorageProvider resolveProvider(final ServerLevel level) {
        final String dimKey = level.dimension().identifier().toString();
        final LcaResidencyManager mgr = LcaResidencyManager.global();
        LcaRegionStorageProvider provider = mgr.getStorageProvider(dimKey);
        if (provider == null) {
            provider = mgr.getStorageProvider(level.getWorld().getName());
        }
        return (provider != null && !provider.isClosed()) ? provider : null;
    }

    static boolean hasLiveChunkHolder(final ServerLevel level, final int chunkX, final int chunkZ) {
        final ChunkHolderManager holderManager = ((ChunkSystemServerLevel) level)
            .moonrise$getChunkTaskScheduler().chunkHolderManager;
        return holderManager.getChunkHolder(chunkX, chunkZ) != null;
    }

    static CompletableFuture<ColdEditResult> tryApplyCuboidAsync(
        final ServerLevel level,
        final int chunkX,
        final int chunkZ,
        final int cMinX,
        final int cMinY,
        final int cMinZ,
        final int cMaxX,
        final int cMaxY,
        final int cMaxZ,
        final BlockState targetState,
        final boolean triggerRelight
    ) {
        final LcaRegionStorageProvider provider = resolveProvider(level);
        if (provider == null || targetState.hasBlockEntity() || hasLiveChunkHolder(level, chunkX, chunkZ)) {
            return CompletableFuture.completedFuture(ColdEditResult.FALLBACK);
        }
        final String dimKey = level.dimension().identifier().toString();
        final BooleanSupplier liveCheck = () -> hasLiveChunkHolder(level, chunkX, chunkZ);
        return CompletableFuture.supplyAsync(() -> applyCuboidCold(
            provider,
            provider.worldId(),
            dimKey,
            chunkX,
            chunkZ,
            cMinX,
            cMinY,
            cMinZ,
            cMaxX,
            cMaxY,
            cMaxZ,
            targetState,
            triggerRelight,
            liveCheck,
            () -> notifyAfterColdCommit(level, provider.worldId(), dimKey, chunkX, chunkZ)
        ), DEFAULT_IO_EXECUTOR);
    }

    static CompletableFuture<ColdEditResult> tryApplyOpsAsync(
        final ServerLevel level,
        final int chunkX,
        final int chunkZ,
        final List<ServerLevelBulkBlockEditExecutor.ResolvedBlockOp> ops,
        final boolean triggerRelight
    ) {
        final LcaRegionStorageProvider provider = resolveProvider(level);
        if (provider == null || ops.isEmpty() || hasLiveChunkHolder(level, chunkX, chunkZ)) {
            return CompletableFuture.completedFuture(ColdEditResult.FALLBACK);
        }
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).state().hasBlockEntity()) {
                return CompletableFuture.completedFuture(ColdEditResult.FALLBACK);
            }
        }
        final String dimKey = level.dimension().identifier().toString();
        final int minY = level.getMinY();
        final int maxY = level.getMaxY();
        final BooleanSupplier liveCheck = () -> hasLiveChunkHolder(level, chunkX, chunkZ);
        return CompletableFuture.supplyAsync(() -> applyOpsCold(
            provider,
            provider.worldId(),
            dimKey,
            chunkX,
            chunkZ,
            ops,
            minY,
            maxY,
            triggerRelight,
            liveCheck,
            () -> notifyAfterColdCommit(level, provider.worldId(), dimKey, chunkX, chunkZ)
        ), DEFAULT_IO_EXECUTOR);
    }

    static CompletableFuture<ColdEditResult> tryApplyBatchAsync(
        final ServerLevel level,
        final int chunkX,
        final int chunkZ,
        final CrossRegionBlockEditPipe.ChunkBatch batch
    ) {
        final LcaRegionStorageProvider provider = resolveProvider(level);
        if (provider == null || batch.totalWrites() <= 0 || hasLiveChunkHolder(level, chunkX, chunkZ)) {
            return CompletableFuture.completedFuture(ColdEditResult.FALLBACK);
        }
        if (batchContainsBlockEntity(batch)) {
            return CompletableFuture.completedFuture(ColdEditResult.FALLBACK);
        }
        final String dimKey = level.dimension().identifier().toString();
        final BooleanSupplier liveCheck = () -> hasLiveChunkHolder(level, chunkX, chunkZ);
        return CompletableFuture.supplyAsync(() -> applyBatchCold(
            provider,
            provider.worldId(),
            dimKey,
            chunkX,
            chunkZ,
            batch,
            liveCheck,
            () -> notifyAfterColdCommit(level, provider.worldId(), dimKey, chunkX, chunkZ)
        ), DEFAULT_IO_EXECUTOR);
    }

    static ColdEditResult applyCuboidCold(
        final LcaRegionStorageProvider provider,
        final String worldId,
        final String dimKey,
        final int chunkX,
        final int chunkZ,
        final int cMinX,
        final int cMinY,
        final int cMinZ,
        final int cMaxX,
        final int cMaxY,
        final int cMaxZ,
        final BlockState targetState,
        final boolean triggerRelight,
        final BooleanSupplier isChunkLive,
        final @Nullable Runnable postCommitHook
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(targetState, "targetState");
        if (provider.isClosed() || targetState.hasBlockEntity()) {
            COLD_FALLBACKS_TO_LIVE.incrementAndGet();
            return ColdEditResult.FALLBACK;
        }
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        synchronized (chunkMutex(worldId, chunkKey)) {
            if (isChunkLive.getAsBoolean()) {
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
            try {
                final Function<String, Integer> runtimeLookup = LcaDirectSectionSerializer.canonicalToRuntimeStateLookup();
                final RawChunkFrameSnapshot frame = provider.readRawChunkFrame(chunkX, chunkZ, runtimeLookup);
                if (!isEligibleFrame(frame)) {
                    COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                    return ColdEditResult.FALLBACK;
                }
                final byte[] updatedResidual = prepareUpdatedResidualTail(frame, triggerRelight);
                if (updatedResidual == SENTINEL_INELIGIBLE_RESIDUAL) {
                    COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                    return ColdEditResult.FALLBACK;
                }

                final int minSectionY = frame.minSectionY();
                final int sectionCount = frame.sectionCount();
                final int minSecIdx = Math.max(0, (cMinY >> 4) - minSectionY);
                final int maxSecIdx = Math.min(sectionCount - 1, (cMaxY >> 4) - minSectionY);
                if (minSecIdx > maxSecIdx) {
                    return new ColdEditResult(Outcome.APPLIED, 0, 0);
                }

                final int regionX = chunkX >> 5;
                final int regionZ = chunkZ >> 5;
                final int targetDictId = provider.delegate().registerBlockStateInRegion(
                    regionX, regionZ, LcaDirectSectionSerializer.canonicalBlockStateString(targetState)
                );
                final int targetRuntimeId = Block.getId(targetState);
                final boolean targetIsAir = targetState.isAir();

                final int lxStart = cMinX & 15;
                final int lxEnd = cMaxX & 15;
                final int lzStart = cMinZ & 15;
                final int lzEnd = cMaxZ & 15;
                final boolean fullHorizontal = lxStart == 0 && lxEnd == 15 && lzStart == 0 && lzEnd == 15;

                int dirtySectionMask = 0;
                int appliedBlocks = 0;
                int sectionsTouched = 0;
                int @Nullable [] sharedFullUniform = null;
                final int @Nullable [][] perSectionVoxels = new int[sectionCount][];

                for (int secIdx = minSecIdx; secIdx <= maxSecIdx; secIdx++) {
                    final int secBaseY = (minSectionY + secIdx) << 4;
                    final int lyStart = Math.max(cMinY, secBaseY) & 15;
                    final int lyEnd = Math.min(cMaxY, secBaseY + 15) & 15;
                    final int entry16 = frame.sectionDirectoryEntry16(secIdx);

                    // O(1) air-into-empty-section no-op
                    if (entry16 == 0 && targetIsAir) {
                        continue;
                    }
                    // O(1) identical inline-uniform section no-op
                    if ((entry16 & 0x8000) != 0) {
                        final int existingRuntime = frame.resolveInlineUniformRuntimeStateId(secIdx, runtimeLookup);
                        if (existingRuntime == targetRuntimeId) {
                            continue;
                        }
                    }

                    dirtySectionMask |= (1 << secIdx);
                    sectionsTouched++;
                    if (fullHorizontal && lyStart == 0 && lyEnd == 15) {
                        if (sharedFullUniform == null) {
                            sharedFullUniform = new int[SECTION_VOXELS];
                            if (targetDictId != 0) {
                                Arrays.fill(sharedFullUniform, targetDictId);
                            }
                        }
                        perSectionVoxels[secIdx] = sharedFullUniform;
                        appliedBlocks += SECTION_VOXELS;
                    } else {
                        final int count = (lxEnd - lxStart + 1) * (lyEnd - lyStart + 1) * (lzEnd - lzStart + 1);
                        final int[] sparse = new int[count];
                        int idx = 0;
                        for (int ly = lyStart; ly <= lyEnd; ly++) {
                            final int yBits = ly << 8;
                            for (int lz = lzStart; lz <= lzEnd; lz++) {
                                final int yzBits = yBits | (lz << 4);
                                for (int lx = lxStart; lx <= lxEnd; lx++) {
                                    sparse[idx++] = LcaSectionBacking.packEntry32(yzBits | lx, targetDictId);
                                }
                            }
                        }
                        perSectionVoxels[secIdx] = sparse;
                        appliedBlocks += count;
                    }
                }

                if (dirtySectionMask == 0) {
                    return new ColdEditResult(Outcome.APPLIED, 0, 0);
                }

                return commitSplicedColdLocked(
                    provider,
                    worldId,
                    dimKey,
                    chunkX,
                    chunkZ,
                    frame,
                    dirtySectionMask,
                    secIdx -> perSectionVoxels[secIdx],
                    updatedResidual,
                    appliedBlocks,
                    sectionsTouched,
                    isChunkLive,
                    postCommitHook
                );
            } catch (final IOException ex) {
                LOGGER.warn(
                    "ColdLcaDirectBlockEditExecutor failed cold cuboid mutation for {} ({}, {}); falling back live",
                    worldId, chunkX, chunkZ, ex
                );
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
        }
    }

    static ColdEditResult applyOpsCold(
        final LcaRegionStorageProvider provider,
        final String worldId,
        final String dimKey,
        final int chunkX,
        final int chunkZ,
        final List<ServerLevelBulkBlockEditExecutor.ResolvedBlockOp> ops,
        final int minY,
        final int maxY,
        final boolean triggerRelight,
        final BooleanSupplier isChunkLive,
        final @Nullable Runnable postCommitHook
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(ops, "ops");
        if (provider.isClosed() || ops.isEmpty()) {
            COLD_FALLBACKS_TO_LIVE.incrementAndGet();
            return ColdEditResult.FALLBACK;
        }
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).state().hasBlockEntity()) {
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
        }
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        synchronized (chunkMutex(worldId, chunkKey)) {
            if (isChunkLive.getAsBoolean()) {
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
            try {
                final Function<String, Integer> runtimeLookup = LcaDirectSectionSerializer.canonicalToRuntimeStateLookup();
                final RawChunkFrameSnapshot frame = provider.readRawChunkFrame(chunkX, chunkZ, runtimeLookup);
                if (!isEligibleFrame(frame)) {
                    COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                    return ColdEditResult.FALLBACK;
                }
                final byte[] updatedResidual = prepareUpdatedResidualTail(frame, triggerRelight);
                if (updatedResidual == SENTINEL_INELIGIBLE_RESIDUAL) {
                    COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                    return ColdEditResult.FALLBACK;
                }

                final int minSectionY = frame.minSectionY();
                final int sectionCount = frame.sectionCount();
                final int[] counts = new int[sectionCount];
                for (int i = 0; i < ops.size(); i++) {
                    final ServerLevelBulkBlockEditExecutor.ResolvedBlockOp op = ops.get(i);
                    final int y = op.y();
                    if (y < minY || y > maxY) {
                        continue;
                    }
                    final int secIdx = (y >> 4) - minSectionY;
                    if (secIdx >= 0 && secIdx < sectionCount) {
                        counts[secIdx]++;
                    }
                }

                final int regionX = chunkX >> 5;
                final int regionZ = chunkZ >> 5;
                final Map<BlockState, Integer> dictIdCache = new IdentityHashMap<>(16);
                final int @Nullable [][] perSectionVoxels = new int[sectionCount][];
                final int[] cursors = new int[sectionCount];
                int dirtySectionMask = 0;
                int appliedBlocks = 0;
                int sectionsTouched = 0;

                for (int s = 0; s < sectionCount; s++) {
                    if (counts[s] > 0) {
                        perSectionVoxels[s] = new int[counts[s]];
                        dirtySectionMask |= (1 << s);
                        sectionsTouched++;
                    }
                }
                if (dirtySectionMask == 0) {
                    return new ColdEditResult(Outcome.APPLIED, 0, 0);
                }

                for (int i = 0; i < ops.size(); i++) {
                    final ServerLevelBulkBlockEditExecutor.ResolvedBlockOp op = ops.get(i);
                    final int y = op.y();
                    if (y < minY || y > maxY) {
                        continue;
                    }
                    final int secIdx = (y >> 4) - minSectionY;
                    if (secIdx < 0 || secIdx >= sectionCount) {
                        continue;
                    }
                    final int dictId = resolveDictId(provider, regionX, regionZ, op.state(), dictIdCache);
                    final int pos12 = ((y & 15) << 8) | ((op.z() & 15) << 4) | (op.x() & 15);
                    perSectionVoxels[secIdx][cursors[secIdx]++] = LcaSectionBacking.packEntry32(pos12, dictId);
                    appliedBlocks++;
                }

                return commitSplicedColdLocked(
                    provider,
                    worldId,
                    dimKey,
                    chunkX,
                    chunkZ,
                    frame,
                    dirtySectionMask,
                    secIdx -> perSectionVoxels[secIdx],
                    updatedResidual,
                    appliedBlocks,
                    sectionsTouched,
                    isChunkLive,
                    postCommitHook
                );
            } catch (final IOException ex) {
                LOGGER.warn(
                    "ColdLcaDirectBlockEditExecutor failed cold ops mutation for {} ({}, {}); falling back live",
                    worldId, chunkX, chunkZ, ex
                );
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
        }
    }

    static ColdEditResult applyBatchCold(
        final LcaRegionStorageProvider provider,
        final String worldId,
        final String dimKey,
        final int chunkX,
        final int chunkZ,
        final CrossRegionBlockEditPipe.ChunkBatch batch,
        final BooleanSupplier isChunkLive,
        final @Nullable Runnable postCommitHook
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(batch, "batch");
        if (provider.isClosed() || batch.totalWrites() <= 0 || batchContainsBlockEntity(batch)) {
            COLD_FALLBACKS_TO_LIVE.incrementAndGet();
            return ColdEditResult.FALLBACK;
        }
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        synchronized (chunkMutex(worldId, chunkKey)) {
            if (isChunkLive.getAsBoolean()) {
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
            try {
                final Function<String, Integer> runtimeLookup = LcaDirectSectionSerializer.canonicalToRuntimeStateLookup();
                final RawChunkFrameSnapshot frame = provider.readRawChunkFrame(chunkX, chunkZ, runtimeLookup);
                if (!isEligibleFrame(frame)) {
                    COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                    return ColdEditResult.FALLBACK;
                }
                final byte[] updatedResidual = prepareUpdatedResidualTail(frame, true);
                if (updatedResidual == SENTINEL_INELIGIBLE_RESIDUAL) {
                    COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                    return ColdEditResult.FALLBACK;
                }

                final int sectionCount = frame.sectionCount();
                final CrossRegionBlockEditPipe.@Nullable SectionEditBuffer[] buffers = batch.sections();
                final int limit = Math.min(sectionCount, buffers.length);
                final int regionX = chunkX >> 5;
                final int regionZ = chunkZ >> 5;
                final Map<BlockState, Integer> dictIdCache = new IdentityHashMap<>(16);
                final int @Nullable [][] perSectionVoxels = new int[sectionCount][];
                int dirtySectionMask = 0;
                int appliedBlocks = 0;
                int sectionsTouched = 0;

                for (int secIdx = 0; secIdx < limit; secIdx++) {
                    final CrossRegionBlockEditPipe.SectionEditBuffer buf = buffers[secIdx];
                    if (buf == null) {
                        continue;
                    }
                    final BlockState uniformState = buf.uniformState();
                    if (uniformState != null) {
                        final int entry16 = frame.sectionDirectoryEntry16(secIdx);
                        if (entry16 == 0 && uniformState.isAir()) {
                            continue;
                        }
                        if ((entry16 & 0x8000) != 0) {
                            final int existingRuntime = frame.resolveInlineUniformRuntimeStateId(secIdx, runtimeLookup);
                            if (existingRuntime == Block.getId(uniformState)) {
                                continue;
                            }
                        }
                        final int dictId = resolveDictId(provider, regionX, regionZ, uniformState, dictIdCache);
                        final int[] dense = new int[SECTION_VOXELS];
                        if (dictId != 0) {
                            Arrays.fill(dense, dictId);
                        }
                        perSectionVoxels[secIdx] = dense;
                        dirtySectionMask |= (1 << secIdx);
                        sectionsTouched++;
                        appliedBlocks += SECTION_VOXELS;
                    } else if (buf.isDense()) {
                        final @Nullable BlockState[] denseStates = buf.denseStates();
                        if (denseStates == null) {
                            continue;
                        }
                        int nonNull = 0;
                        for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
                            if (denseStates[pos12] != null) {
                                nonNull++;
                            }
                        }
                        if (nonNull == 0) {
                            continue;
                        }
                        if (nonNull == SECTION_VOXELS) {
                            final int[] dense = new int[SECTION_VOXELS];
                            for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
                                dense[pos12] = resolveDictId(provider, regionX, regionZ, denseStates[pos12], dictIdCache);
                            }
                            perSectionVoxels[secIdx] = dense;
                        } else {
                            final int[] sparse = new int[nonNull];
                            int out = 0;
                            for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
                                final BlockState s = denseStates[pos12];
                                if (s != null) {
                                    final int dictId = resolveDictId(provider, regionX, regionZ, s, dictIdCache);
                                    sparse[out++] = LcaSectionBacking.packEntry32(pos12, dictId);
                                }
                            }
                            perSectionVoxels[secIdx] = sparse;
                        }
                        dirtySectionMask |= (1 << secIdx);
                        sectionsTouched++;
                        appliedBlocks += nonNull;
                    } else {
                        final int sparseCount = buf.sparseCount();
                        final int[] sPos = buf.sparsePos();
                        final @Nullable BlockState[] sStates = buf.sparseStates();
                        if (sparseCount <= 0 || sPos == null || sStates == null) {
                            continue;
                        }
                        final int[] sparse = new int[sparseCount];
                        for (int i = 0; i < sparseCount; i++) {
                            final int dictId = resolveDictId(provider, regionX, regionZ, sStates[i], dictIdCache);
                            sparse[i] = LcaSectionBacking.packEntry32(sPos[i], dictId);
                        }
                        perSectionVoxels[secIdx] = sparse;
                        dirtySectionMask |= (1 << secIdx);
                        sectionsTouched++;
                        appliedBlocks += sparseCount;
                    }
                }

                if (dirtySectionMask == 0) {
                    return new ColdEditResult(Outcome.APPLIED, 0, 0);
                }

                return commitSplicedColdLocked(
                    provider,
                    worldId,
                    dimKey,
                    chunkX,
                    chunkZ,
                    frame,
                    dirtySectionMask,
                    secIdx -> perSectionVoxels[secIdx],
                    updatedResidual,
                    appliedBlocks,
                    sectionsTouched,
                    isChunkLive,
                    postCommitHook
                );
            } catch (final IOException ex) {
                LOGGER.warn(
                    "ColdLcaDirectBlockEditExecutor failed cold batch mutation for {} ({}, {}); falling back live",
                    worldId, chunkX, chunkZ, ex
                );
                COLD_FALLBACKS_TO_LIVE.incrementAndGet();
                return ColdEditResult.FALLBACK;
            }
        }
    }

    private static ColdEditResult commitSplicedColdLocked(
        final LcaRegionStorageProvider provider,
        final String worldId,
        final String dimKey,
        final int chunkX,
        final int chunkZ,
        final RawChunkFrameSnapshot frame,
        final int dirtySectionMask,
        final IntFunction<int[]> dirtyVoxelsFn,
        final byte @Nullable [] updatedResidual,
        final int appliedBlocks,
        final int sectionsTouched,
        final BooleanSupplier isChunkLive,
        final @Nullable Runnable postCommitHook
    ) throws IOException {
        // Pre-commit live-holder guard: abort before touching disk if chunk started loading.
        if (isChunkLive.getAsBoolean()) {
            COLD_FALLBACKS_TO_LIVE.incrementAndGet();
            return ColdEditResult.FALLBACK;
        }
        final byte[] committed = provider.commitAndGetSplicedChunkFrameCoW(
            chunkX,
            chunkZ,
            frame.chunkFrame(),
            dirtySectionMask,
            dirtyVoxelsFn,
            updatedResidual
        );
        if (committed == null) {
            COLD_FALLBACKS_TO_LIVE.incrementAndGet();
            return ColdEditResult.FALLBACK;
        }
        if (postCommitHook != null) {
            postCommitHook.run();
        } else {
            invalidateColdCaches(worldId, dimKey, chunkX, chunkZ);
        }
        COLD_CHUNKS_MUTATED.incrementAndGet();
        COLD_BLOCKS_APPLIED.addAndGet(appliedBlocks);

        // Post-commit DSN-1 guard: if a concurrent NewChunkHolder appeared while we held the
        // region write-lock, its loader may have read the pre-commit frame; replay idempotently
        // onto the live chunk on its owning region thread so memory and disk never diverge (S-001).
        if (isChunkLive.getAsBoolean()) {
            COLD_POST_COMMIT_REPLAYS.incrementAndGet();
            return new ColdEditResult(Outcome.REPLAY_ON_LIVE, appliedBlocks, sectionsTouched);
        }
        return new ColdEditResult(Outcome.APPLIED, appliedBlocks, sectionsTouched);
    }

    private static void notifyAfterColdCommit(
        final ServerLevel level,
        final String worldId,
        final String dimKey,
        final int chunkX,
        final int chunkZ
    ) {
        invalidateColdCaches(worldId, dimKey, chunkX, chunkZ);
        PlayerWorkingSetPagerSpi.notifyChunkMutated(level, CoordinateUtils.getChunkKey(chunkX, chunkZ));
    }

    private static void invalidateColdCaches(
        final String worldId,
        final String dimKey,
        final int chunkX,
        final int chunkZ
    ) {
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        LcaResidencyManager.global().evictResidencyCacheOnly(worldId, chunkX, chunkZ);
        if (!worldId.equals(dimKey)) {
            LcaResidencyManager.global().evictResidencyCacheOnly(dimKey, chunkX, chunkZ);
        }
        DirectLcaVisualStreamer.global().onChunkMutated(chunkKey);
        GoldLeafLodService.global().onChunkMutated(dimKey, chunkKey);
    }

    private static boolean isEligibleFrame(final @Nullable RawChunkFrameSnapshot frame) {
        return frame != null
            && frame.statusOrdinal() == STATUS_ORDINAL_FULL
            && frame.sectionCount() > 0
            && frame.sectionCount() <= MAX_COW_SECTIONS;
    }

    private static byte @Nullable [] prepareUpdatedResidualTail(
        final RawChunkFrameSnapshot frame,
        final boolean invalidateLight
    ) {
        if (!frame.hasResidualNbt()) {
            return null;
        }
        final byte[] oldTail = frame.sliceResidualTailBytes();
        return stripHeightmapsAndLightFromResidualTail(oldTail, invalidateLight);
    }

    /**
     * Strips stale primary/secondary heightmaps (and optionally {@code isLightOn} /
     * {@code starlight.light_version}) from an {@code .lca} compact residual tail so the next
     * chunk load automatically primes fresh heightmaps and triggers Starlight relighting.
     *
     * <p>Returns {@link #SENTINEL_INELIGIBLE_RESIDUAL} when the chunk does not declare
     * {@code emptyBlockEntities} ({@code (bpFlags & 1) == 0}) or when the compact header is
     * malformed, causing callers to fail closed to live chunk hydration ({@code S-001},
     * {@code S-004}).</p>
     */
    static byte @Nullable [] stripHeightmapsAndLightFromResidualTail(
        final byte @Nullable [] oldTail,
        final boolean invalidateLight
    ) {
        if (oldTail == null || oldTail.length == 0) {
            return null;
        }
        if (oldTail.length < 2) {
            return SENTINEL_INELIGIBLE_RESIDUAL;
        }
        final int bpFlags = ((oldTail[0] & 0xFF) << 8) | (oldTail[1] & 0xFF);
        if ((bpFlags & BP_FLAG_EMPTY_BLOCK_ENTITIES) == 0) {
            // Chunk may contain block entities; hydrate live so removed/overwritten BEs clean up properly.
            return SENTINEL_INELIGIBLE_RESIDUAL;
        }
        int newBpFlags = bpFlags & ~(BP_FLAG_PRIMARY_MBNL_HEIGHTMAP | BP_FLAG_SECONDARY_HEIGHTMAPS);
        if (invalidateLight) {
            newBpFlags &= ~(BP_FLAG_IS_LIGHT_ON | BP_FLAG_STARLIGHT_VERSION);
        }
        if (newBpFlags == bpFlags) {
            return oldTail;
        }

        final int limit = oldTail.length;
        int pos = 2;
        final ByteArrayOutputStream out = new ByteArrayOutputStream(limit);
        out.write((newBpFlags >>> 8) & 0xFF);
        out.write(newBpFlags & 0xFF);

        // 1. Primary MOTION_BLOCKING_NO_LEAVES heightmap (bit 13 = 8192) -> strip
        if ((bpFlags & BP_FLAG_PRIMARY_MBNL_HEIGHTMAP) != 0) {
            final int len = readVarInt(oldTail, pos, limit);
            if (len < 0) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            pos += varIntLen(len) + len;
            if (pos > limit) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
        }
        // 2. Empty post-processing count (bit 5 = 32) -> keep
        if ((bpFlags & BP_FLAG_EMPTY_POST_PROCESSING) != 0) {
            if (pos >= limit) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            out.write(oldTail[pos++]);
        }
        // 3. Starlight light version (bit 6 = 64) -> keep unless invalidateLight
        if ((bpFlags & BP_FLAG_STARLIGHT_VERSION) != 0) {
            final int slVer = readVarInt(oldTail, pos, limit);
            if (slVer < 0) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            final int vLen = varIntLen(slVer);
            if (pos + vLen > limit) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            if (!invalidateLight) {
                out.write(oldTail, pos, vLen);
            }
            pos += vLen;
        }
        // 4. Low boundary compact flags (bit 7 = 128) -> keep
        if ((bpFlags & BP_FLAG_LOW_BOUNDARY) != 0) {
            if (pos >= limit) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            out.write(oldTail[pos++]);
        }
        // 5. High boundary compact flags (bit 8 = 256) -> keep
        if ((bpFlags & BP_FLAG_HIGH_BOUNDARY) != 0) {
            if (pos >= limit) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            out.write(oldTail[pos++]);
        }
        // 6. Secondary heightmaps (bit 9 = 512) -> strip
        if ((bpFlags & BP_FLAG_SECONDARY_HEIGHTMAPS) != 0) {
            if (pos >= limit) {
                return SENTINEL_INELIGIBLE_RESIDUAL;
            }
            final int secHmCount = oldTail[pos++] & 0xFF;
            for (int h = 0; h < secHmCount; h++) {
                if (pos >= limit) {
                    return SENTINEL_INELIGIBLE_RESIDUAL;
                }
                final int code = oldTail[pos++] & 0xFF;
                if (code >= STANDARD_HEIGHTMAP_COUNT) {
                    final int kLen = readVarInt(oldTail, pos, limit);
                    if (kLen < 0) {
                        return SENTINEL_INELIGIBLE_RESIDUAL;
                    }
                    pos += varIntLen(kLen) + kLen;
                    if (pos > limit) {
                        return SENTINEL_INELIGIBLE_RESIDUAL;
                    }
                }
                final int payLen = readVarInt(oldTail, pos, limit);
                if (payLen < 0) {
                    return SENTINEL_INELIGIBLE_RESIDUAL;
                }
                pos += varIntLen(payLen) + payLen;
                if (pos > limit) {
                    return SENTINEL_INELIGIBLE_RESIDUAL;
                }
            }
        }
        // 7. Copy remaining bytes (patch tail, V3 extFlags, ticks, structures, remaining NBT) verbatim.
        if (pos < limit) {
            out.write(oldTail, pos, limit - pos);
        }
        return out.toByteArray();
    }

    private static int readVarInt(final byte[] buf, final int offset, final int limit) {
        int val = 0;
        int shift = 0;
        int pos = offset;
        while (pos < limit && shift < 35) {
            final int b = buf[pos++] & 0xFF;
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return val;
            }
            shift += 7;
        }
        return -1;
    }

    private static int varIntLen(final int v) {
        if ((v & ~0x7F) == 0) {
            return 1;
        }
        if ((v & ~0x3FFF) == 0) {
            return 2;
        }
        if ((v & ~0x1FFFFF) == 0) {
            return 3;
        }
        if ((v & ~0xFFFFFFF) == 0) {
            return 4;
        }
        return 5;
    }

    private static int resolveDictId(
        final LcaRegionStorageProvider provider,
        final int regionX,
        final int regionZ,
        final BlockState state,
        final Map<BlockState, Integer> cache
    ) throws IOException {
        final Integer cached = cache.get(state);
        if (cached != null) {
            return cached;
        }
        final int id = provider.delegate().registerBlockStateInRegion(
            regionX, regionZ, LcaDirectSectionSerializer.canonicalBlockStateString(state)
        );
        cache.put(state, id);
        return id;
    }

    private static boolean batchContainsBlockEntity(final CrossRegionBlockEditPipe.ChunkBatch batch) {
        final CrossRegionBlockEditPipe.@Nullable SectionEditBuffer[] sections = batch.sections();
        for (int s = 0; s < sections.length; s++) {
            final CrossRegionBlockEditPipe.SectionEditBuffer buf = sections[s];
            if (buf == null) {
                continue;
            }
            final BlockState uniform = buf.uniformState();
            if (uniform != null) {
                if (uniform.hasBlockEntity()) {
                    return true;
                }
                continue;
            }
            if (buf.isDense()) {
                final @Nullable BlockState[] dense = buf.denseStates();
                if (dense != null) {
                    for (int i = 0; i < dense.length; i++) {
                        if (dense[i] != null && dense[i].hasBlockEntity()) {
                            return true;
                        }
                    }
                }
            } else {
                final int count = buf.sparseCount();
                final @Nullable BlockState[] states = buf.sparseStates();
                if (states != null) {
                    for (int i = 0; i < count; i++) {
                        if (states[i] != null && states[i].hasBlockEntity()) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static Object chunkMutex(final String worldId, final long chunkKey) {
        final int hash = (worldId.hashCode() * 31) ^ Long.hashCode(chunkKey);
        return CHUNK_MUTEX_STRIPES[hash & (LOCK_STRIPE_COUNT - 1)];
    }
}
