package dev.leafcraft.goldleaf.compat;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import ca.spottedleaf.moonrise.spi.PlayerWorkingSetPagerSpi;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.leafcraft.goldleaf.compat.CrossRegionBlockEditPipe.ChunkBatch;
import dev.leafcraft.goldleaf.compat.CrossRegionBlockEditPipe.SectionEditBuffer;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService.CuboidChunkResult;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService.CuboidPartitionExecutor;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService.PartitionExecutionStats;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService.RegionKey;
import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService.RegionPartitionExecutor;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live {@link ServerLevel} region-partitioned, section-batched executor for
 * {@link GoldLeafBulkBlockEditService} and {@link CrossRegionBlockEditPipe}
 * ({@code goldleaf-ADR-044} §8.3, {@code COMPAT-10}, {@code S-001}, {@code S-002}, {@code S-003},
 * {@code S-005}, {@code F-001}).
 *
 * <p>Executes local loaded chunks inline, groups remote loaded chunks into one batched task per
 * owning Folia region (with region-split re-dispatch guards), async-loads unloaded chunks without
 * blocking tick threads ({@code S-005}), overwrites uniform sections (air or non-air) in O(1),
 * updates heightmaps incrementally, skips Starlight relight when light opacity and emission are
 * unchanged, and broadcasts one chunk packet per tracking player.</p>
 *
 * @governedBy goldleaf-ADR-044, goldleaf-ADR-005, goldleaf-ADR-009
 * @trace S-001, S-002, S-003, S-005, F-001
 */
public final class ServerLevelBulkBlockEditExecutor
    implements RegionPartitionExecutor, CuboidPartitionExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(ServerLevelBulkBlockEditExecutor.class);
    private static final ServerLevelBulkBlockEditExecutor INSTANCE = new ServerLevelBulkBlockEditExecutor();

    private ServerLevelBulkBlockEditExecutor() {
    }

    public static ServerLevelBulkBlockEditExecutor instance() {
        return INSTANCE;
    }

    @SuppressWarnings("java:S2583") // MinecraftServer.getServer() is @NullMarked but can be null in unit tests/shutdown
    static @Nullable ServerLevel resolveLevel(final String worldName) {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return null;
        }
        for (final ServerLevel level : server.getAllLevels()) {
            if (level == null) {
                continue;
            }
            if (worldName.equals(level.getWorld().getName())
                || worldName.equals(level.dimension().identifier().toString())) {
                return level;
            }
        }
        return null;
    }

    private static BlockState parseBlockState(
        final HolderLookup<Block> blockLookup,
        final String spec,
        final Map<String, BlockState> cache
    ) {
        final BlockState cached = cache.get(spec);
        if (cached != null) {
            return cached;
        }
        try {
            final BlockState parsed = BlockStateParser.parseForBlock(blockLookup, spec, false).blockState();
            cache.put(spec, parsed);
            return parsed;
        } catch (final CommandSyntaxException ex) {
            throw new IllegalArgumentException("Invalid blockStateSpec: " + spec, ex);
        }
    }

    @Override
    public CompletableFuture<PartitionExecutionStats> executePartition(
        final RegionKey regionKey,
        final List<BlockEditOp> ops,
        final boolean triggerRelight,
        final boolean notifyClients
    ) {
        final ServerLevel level = resolveLevel(regionKey.worldName());
        if (level == null) {
            return GoldLeafBulkBlockEditService.defaultInMemoryPartitionExecutor(
                regionKey, ops, triggerRelight, notifyClients
            );
        }

        final HolderLookup<Block> blockLookup = level.holderLookup(Registries.BLOCK);
        final Map<String, BlockState> stateCache = new HashMap<>();
        final Map<Long, List<ResolvedBlockOp>> byChunk = new LinkedHashMap<>();
        try {
            for (final BlockEditOp op : ops) {
                final BlockState state = parseBlockState(blockLookup, op.blockStateSpec(), stateCache);
                final long chunkKey = CoordinateUtils.getChunkKey(op.chunkX(), op.chunkZ());
                byChunk.computeIfAbsent(chunkKey, ignored -> new ArrayList<>())
                    .add(new ResolvedBlockOp(op.x(), op.y(), op.z(), state));
            }
        } catch (final IllegalArgumentException ex) {
            return CompletableFuture.failedFuture(ex);
        }

        final AtomicInteger appliedTotal = new AtomicInteger();
        final AtomicInteger epochsTotal = new AtomicInteger();
        final Set<ChunkPos> relightChunks = ConcurrentHashMap.newKeySet();
        final List<ChunkWorkItem> workItems = new ArrayList<>(byChunk.size());
        final boolean suppressAudit = Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
        final long bulkCauseId = (!suppressAudit && io.papermc.paper.spi.PaperHistorySpi.isActionsActive())
            ? io.papermc.paper.spi.PaperHistorySpi.allocateRootCauseId()
            : 0L;
        final UUID batchActorUuid = GoldLeafBulkBlockEditService.CURRENT_BATCH_ACTOR.get();
        final String batchActorName = resolveBulkActorName(batchActorUuid);

        for (final Map.Entry<Long, List<ResolvedBlockOp>> entry : byChunk.entrySet()) {
            final long chunkKey = entry.getKey();
            final int chunkX = CoordinateUtils.getChunkX(chunkKey);
            final int chunkZ = CoordinateUtils.getChunkZ(chunkKey);
            final List<ResolvedBlockOp> chunkOps = entry.getValue();

            final ColdChunkAttempt coldAttempt = () -> ColdLcaDirectBlockEditExecutor.tryApplyOpsAsync(
                level, chunkX, chunkZ, chunkOps, triggerRelight
            ).thenApply(res -> {
                if (bulkCauseId != 0L
                    && res.outcome() == ColdLcaDirectBlockEditExecutor.Outcome.APPLIED
                    && res.appliedBlocks() > 0) {
                    recordColdOpsAudit(level, chunkOps, batchActorUuid, batchActorName, bulkCauseId);
                }
                return res;
            });
            workItems.add(new ChunkWorkItem(chunkX, chunkZ, chunk -> {
                final ChunkApplyStats stats = applyOpsToLoadedChunk(
                    level, chunk, chunkOps, notifyClients, batchActorUuid, batchActorName, bulkCauseId
                );
                appliedTotal.addAndGet(stats.appliedBlocks());
                epochsTotal.addAndGet(stats.sectionsTouched());
                if (stats.appliedBlocks() > 0 && stats.lightDirty()) {
                    relightChunks.add(chunk.getPos());
                }
            }, coldAttempt, appliedTotal, epochsTotal));
        }

        return finalizeWithRelight(
            level,
            runBatchedByRegion(level, workItems),
            relightChunks,
            triggerRelight,
            appliedTotal,
            epochsTotal
        );
    }

    @Override
    public CompletableFuture<CuboidChunkResult> executeCuboidPartition(
        final RegionKey regionKey,
        final @Nullable UUID actorId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final String blockStateSpec,
        final ClaimVerifier claimVerifier,
        final boolean triggerRelight,
        final boolean notifyClients
    ) {
        final ServerLevel level = resolveLevel(regionKey.worldName());
        if (level == null) {
            return GoldLeafBulkBlockEditService.defaultInMemoryCuboidExecutor(
                regionKey, actorId, minX, minY, minZ, maxX, maxY, maxZ,
                blockStateSpec, claimVerifier, triggerRelight, notifyClients
            );
        }

        final BlockState targetState;
        try {
            targetState = parseBlockState(level.holderLookup(Registries.BLOCK), blockStateSpec, new HashMap<>());
        } catch (final IllegalArgumentException ex) {
            return CompletableFuture.failedFuture(ex);
        }

        final int clampedMinY = Math.max(minY, level.getMinY());
        final int clampedMaxY = Math.min(maxY, level.getMaxY());
        if (clampedMinY > clampedMaxY) {
            return CompletableFuture.completedFuture(new CuboidChunkResult(0, 0, 0, 0));
        }

        final int minChunkX = minX >> 4;
        final int maxChunkX = maxX >> 4;
        final int minChunkZ = minZ >> 4;
        final int maxChunkZ = maxZ >> 4;

        final AtomicInteger appliedTotal = new AtomicInteger();
        final AtomicInteger deniedTotal = new AtomicInteger();
        final AtomicInteger epochsTotal = new AtomicInteger();
        final Set<ChunkPos> relightChunks = ConcurrentHashMap.newKeySet();
        final List<ChunkWorkItem> workItems = new ArrayList<>(
            Math.max(1, (maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1))
        );
        final boolean suppressAudit = Boolean.TRUE.equals(GoldLeafBulkBlockEditService.SUPPRESS_AUDIT_FOR_RESTORE.get());
        final long cuboidCauseId = (!suppressAudit && io.papermc.paper.spi.PaperHistorySpi.isActionsActive())
            ? io.papermc.paper.spi.PaperHistorySpi.allocateRootCauseId()
            : 0L;
        final String cuboidActorName = resolveBulkActorName(actorId);
        final long totalCuboidVolume = (long) (maxX - minX + 1)
            * (long) (clampedMaxY - clampedMinY + 1)
            * (long) (maxZ - minZ + 1);
        final boolean logEachCuboidBlock = cuboidCauseId != 0L && totalCuboidVolume <= 4_096L;

        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            final int cMinZ = Math.max(minZ, cz << 4);
            final int cMaxZ = Math.min(maxZ, (cz << 4) + 15);
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                final int cMinX = Math.max(minX, cx << 4);
                final int cMaxX = Math.min(maxX, (cx << 4) + 15);
                final int fCx = cx;
                final int fCz = cz;
                final ColdChunkAttempt coldAttempt = (claimVerifier == ClaimVerifier.ALLOW_ALL
                    && !targetState.hasBlockEntity())
                    ? () -> ColdLcaDirectBlockEditExecutor.tryApplyCuboidAsync(
                        level, fCx, fCz, cMinX, clampedMinY, cMinZ, cMaxX, clampedMaxY, cMaxZ,
                        targetState, triggerRelight
                    ).thenApply(res -> {
                        if (cuboidCauseId != 0L
                            && res.outcome() == ColdLcaDirectBlockEditExecutor.Outcome.APPLIED
                            && res.appliedBlocks() > 0) {
                            recordCuboidAuditSummary(
                                level, cMinX, clampedMinY, cMinZ, cMaxX, clampedMaxY, cMaxZ,
                                targetState, actorId, cuboidActorName, cuboidCauseId, logEachCuboidBlock
                            );
                        }
                        return res;
                    })
                    : null;
                workItems.add(new ChunkWorkItem(cx, cz, chunk -> {
                    final CuboidApplyStats stats = applyCuboidToLoadedChunk(
                        level,
                        chunk,
                        regionKey.worldName(),
                        actorId,
                        cMinX,
                        clampedMinY,
                        cMinZ,
                        cMaxX,
                        clampedMaxY,
                        cMaxZ,
                        targetState,
                        claimVerifier,
                        notifyClients
                    );
                    if (cuboidCauseId != 0L && stats.appliedBlocks() > 0) {
                        recordCuboidAuditSummary(
                            level, cMinX, clampedMinY, cMinZ, cMaxX, clampedMaxY, cMaxZ,
                            targetState, actorId, cuboidActorName, cuboidCauseId, logEachCuboidBlock
                        );
                    }
                    appliedTotal.addAndGet(stats.appliedBlocks());
                    deniedTotal.addAndGet(stats.claimDeniedBlocks());
                    epochsTotal.addAndGet(stats.sectionsTouched());
                    if (stats.appliedBlocks() > 0 && stats.lightDirty()) {
                        relightChunks.add(chunk.getPos());
                    }
                }, coldAttempt, appliedTotal, epochsTotal));
            }
        }

        return finalizeWithRelight(
            level,
            runBatchedByRegion(level, workItems),
            relightChunks,
            triggerRelight,
            appliedTotal,
            epochsTotal
        ).thenApply(stats -> new CuboidChunkResult(
            stats.appliedBlocks(),
            deniedTotal.get(),
            stats.sectionsEpochIncremented(),
            stats.relightSectionsQueued()
        ));
    }

    /**
     * Applies a {@link CrossRegionBlockEditPipe} chunk batch strictly on the chunk's owning Folia
     * region tick thread ({@code F-001}), using O(1) uniform overwrite whenever a section buffer
     * filled all 4,096 voxels with a single state and coalescing Starlight relight at region
     * tick-end only when light properties actually changed.
     */
    static ChunkApplyStats applyDirectSectionBatch(
        final ServerLevel level,
        final LevelChunk chunk,
        final ChunkBatch batch
    ) {
        final LevelChunkSection[] sections = chunk.getSections();
        final @Nullable SectionEditBuffer[] buffers = batch.sections();
        final int chunkBaseX = chunk.getPos().x() << 4;
        final int chunkBaseZ = chunk.getPos().z() << 4;
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        int applied = 0;
        int sectionsTouched = 0;
        boolean lightDirty = false;

        final int limit = Math.min(sections.length, buffers.length);
        for (int secIdx = 0; secIdx < limit; secIdx++) {
            final SectionEditBuffer buf = buffers[secIdx];
            if (buf == null) {
                continue;
            }
            final LevelChunkSection section = sections[secIdx];
            final int secBaseY = chunk.getSectionYFromSectionIndex(secIdx) << 4;
            final boolean wasEmpty = section.hasOnlyAir();

            final BlockState uniformState = buf.uniformState();
            if (uniformState != null
                && !uniformState.isRandomlyTicking()
                && !uniformState.hasBlockEntity()
                && !CollisionUtil.isSpecialCollidingBlock(uniformState)) {
                removeBlockEntitiesInSection(chunk, secBaseY);
                final short nonEmpty = uniformState.isAir() ? (short) 0 : (short) 4096;
                final FluidState fluid = uniformState.getFluidState();
                final short fluidCount = fluid.isEmpty() ? (short) 0 : (short) 4096;
                final short tickingFluid = (!fluid.isEmpty() && fluid.isRandomlyTicking()) ? (short) 4096 : (short) 0;
                final int outcome = section.paper$replaceUniformBlockSection(
                    uniformState, nonEmpty, fluidCount, tickingFluid
                );
                if (outcome == LevelChunkSection.UNIFORM_REPLACE_NOOP) {
                    continue;
                }
                if (outcome != LevelChunkSection.UNIFORM_REPLACE_INELIGIBLE) {
                    applied += 4096;
                    sectionsTouched++;
                    if (outcome == LevelChunkSection.UNIFORM_REPLACE_LIGHT_DIRTY) {
                        lightDirty = true;
                    }
                    final boolean isEmpty = section.hasOnlyAir();
                    if (wasEmpty != isEmpty) {
                        lightDirty = true;
                        level.getChunkSource().onSectionEmptinessChanged(
                            chunk.getPos().x(), chunk.getSectionYFromSectionIndex(secIdx), chunk.getPos().z(), isEmpty
                        );
                    }
                    chunk.goldleaf$updateHeightmapsCuboid(0, 15, secBaseY, secBaseY + 15, 0, 15, uniformState);
                    continue;
                }
            }

            boolean secChanged = false;
            final boolean checkBe = !chunk.getBlockEntities().isEmpty();
            if (buf.isDense()) {
                final @Nullable BlockState[] dense = buf.denseStates();
                if (dense != null) {
                    for (int pos12 = 0; pos12 < dense.length; pos12++) {
                        final BlockState target = dense[pos12];
                        if (target == null) {
                            continue;
                        }
                        final int lx = pos12 & 15;
                        final int lz = (pos12 >>> 4) & 15;
                        final int ly = (pos12 >>> 8) & 15;
                        final int y = secBaseY + ly;
                        if (section.hasOnlyAir() && target.isAir()) {
                            continue;
                        }
                        final BlockState prev = section.setBlockState(lx, ly, lz, target, false);
                        if (prev != target) {
                            if (checkBe && prev.hasBlockEntity() && !target.hasBlockEntity()) {
                                mutablePos.set(chunkBaseX + lx, y, chunkBaseZ + lz);
                                chunk.removeBlockEntity(mutablePos);
                            }
                            if (!lightDirty && LightEngine.hasDifferentLightProperties(prev, target)) {
                                lightDirty = true;
                            }
                            chunk.goldleaf$updateHeightmaps(lx, y, lz, target);
                            applied++;
                            secChanged = true;
                        }
                    }
                }
            } else {
                final int count = buf.sparseCount();
                final int[] positions = buf.sparsePos();
                final @Nullable BlockState[] states = buf.sparseStates();
                if (positions != null && states != null) {
                    for (int i = 0; i < count; i++) {
                        final BlockState target = states[i];
                        if (target == null) {
                            continue;
                        }
                        final int pos12 = positions[i];
                        final int lx = pos12 & 15;
                        final int lz = (pos12 >>> 4) & 15;
                        final int ly = (pos12 >>> 8) & 15;
                        final int y = secBaseY + ly;
                        if (section.hasOnlyAir() && target.isAir()) {
                            continue;
                        }
                        final BlockState prev = section.setBlockState(lx, ly, lz, target, false);
                        if (prev != target) {
                            if (checkBe && prev.hasBlockEntity() && !target.hasBlockEntity()) {
                                mutablePos.set(chunkBaseX + lx, y, chunkBaseZ + lz);
                                chunk.removeBlockEntity(mutablePos);
                            }
                            if (!lightDirty && LightEngine.hasDifferentLightProperties(prev, target)) {
                                lightDirty = true;
                            }
                            chunk.goldleaf$updateHeightmaps(lx, y, lz, target);
                            applied++;
                            secChanged = true;
                        }
                    }
                }
            }

            if (secChanged) {
                sectionsTouched++;
                final boolean isEmpty = section.hasOnlyAir();
                if (wasEmpty != isEmpty) {
                    lightDirty = true;
                    level.getChunkSource().onSectionEmptinessChanged(
                        chunk.getPos().x(), chunk.getSectionYFromSectionIndex(secIdx), chunk.getPos().z(), isEmpty
                    );
                }
            }
        }

        if (applied > 0) {
            finishMutatedChunk(level, chunk, batch.notifyClients());
            if (lightDirty) {
                final RegionizedWorldData worldData = level.getCurrentWorldData();
                if (worldData != null) {
                    worldData.goldleaf$recordBurstRelightChunk(chunk.getPos());
                } else {
                    level.getChunkSource().getLightEngine().starlight$serverRelightChunks(
                        List.of(chunk.getPos()), null, null
                    );
                }
            }
        }
        return new ChunkApplyStats(applied, sectionsTouched, lightDirty);
    }

    private static CompletableFuture<PartitionExecutionStats> finalizeWithRelight(
        final ServerLevel level,
        final CompletableFuture<Void> mutationsDone,
        final Collection<ChunkPos> relightChunks,
        final boolean triggerRelight,
        final AtomicInteger appliedTotal,
        final AtomicInteger epochsTotal
    ) {
        if (mutationsDone.isDone() && !mutationsDone.isCompletedExceptionally()) {
            return completeRelightStage(level, relightChunks, triggerRelight, appliedTotal, epochsTotal);
        }
        return mutationsDone.thenCompose(ignored ->
            completeRelightStage(level, relightChunks, triggerRelight, appliedTotal, epochsTotal)
        );
    }

    private static CompletableFuture<PartitionExecutionStats> completeRelightStage(
        final ServerLevel level,
        final Collection<ChunkPos> relightChunks,
        final boolean triggerRelight,
        final AtomicInteger appliedTotal,
        final AtomicInteger epochsTotal
    ) {
        final int applied = appliedTotal.get();
        final int epochs = epochsTotal.get();
        if (!triggerRelight || relightChunks.isEmpty()) {
            return CompletableFuture.completedFuture(new PartitionExecutionStats(applied, epochs, 0));
        }
        final CompletableFuture<PartitionExecutionStats> relightDone = new CompletableFuture<>();
        try {
            level.getChunkSource().getLightEngine().starlight$serverRelightChunks(
                relightChunks,
                null,
                relitChunks -> relightDone.complete(new PartitionExecutionStats(applied, epochs, epochs))
            );
        } catch (final Throwable t) {
            LOGGER.warn("Batched Starlight relight failed for world {}", level.getWorld().getName(), t);
            relightDone.completeExceptionally(t);
        }
        return relightDone;
    }

    @FunctionalInterface
    private interface LoadedChunkMutation {
        void apply(LevelChunk chunk);
    }

    @FunctionalInterface
    private interface ColdChunkAttempt {
        CompletableFuture<ColdLcaDirectBlockEditExecutor.ColdEditResult> tryApply();
    }

    private record ChunkWorkItem(
        int chunkX,
        int chunkZ,
        LoadedChunkMutation mutation,
        @Nullable ColdChunkAttempt coldAttempt,
        @Nullable AtomicInteger appliedTotal,
        @Nullable AtomicInteger epochsTotal
    ) {
    }

    private static CompletableFuture<Void> runColdOrFallbackLive(
        final ServerLevel level,
        final ChunkWorkItem item
    ) {
        final ColdChunkAttempt attempt = item.coldAttempt();
        if (attempt == null) {
            return runOnOwningChunkThread(level, item.chunkX(), item.chunkZ(), item.mutation());
        }
        return attempt.tryApply().thenCompose(res -> {
            if (res.outcome() == ColdLcaDirectBlockEditExecutor.Outcome.APPLIED) {
                if (item.appliedTotal() != null && res.appliedBlocks() > 0) {
                    item.appliedTotal().addAndGet(res.appliedBlocks());
                }
                if (item.epochsTotal() != null && res.sectionsTouched() > 0) {
                    item.epochsTotal().addAndGet(res.sectionsTouched());
                }
                return CompletableFuture.completedFuture(null);
            }
            return runOnOwningChunkThread(level, item.chunkX(), item.chunkZ(), item.mutation());
        });
    }

    private static CompletableFuture<Void> runBatchedByRegion(
        final ServerLevel level,
        final List<ChunkWorkItem> items
    ) {
        if (items.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        List<CompletableFuture<Void>> pendingFutures = null;
        Map<Object, List<ChunkWorkItem>> remoteByRegion = null;
        final int rawShift = TickRegions.getRegionChunkShift();
        final int regionShift = rawShift >= 31 ? 4 : rawShift;

        for (final ChunkWorkItem item : items) {
            final int cx = item.chunkX();
            final int cz = item.chunkZ();
            // Fast path 1: already on owning Folia region tick thread with chunk loaded -> run inline.
            if (TickThread.isTickThreadFor(level, cx, cz)) {
                final LevelChunk loaded = level.getChunkIfLoaded(cx, cz);
                if (loaded != null) {
                    try {
                        item.mutation().apply(loaded);
                    } catch (final Throwable t) {
                        return CompletableFuture.failedFuture(t);
                    }
                    continue;
                }
            }
            // Fast path 2: loaded chunk in another Folia region -> batch 1 task per owning region.
            final LevelChunk remoteLoaded = level.getChunkSource().moonrise$getFullChunkIfLoaded(cx, cz);
            if (remoteLoaded != null) {
                final ThreadedRegionizer.ThreadedRegion<?, ?> region =
                    level.regioniser.getRegionAtUnsynchronised(cx, cz);
                @SuppressWarnings("java:S2583") // getRegionAtUnsynchronised can return null between region splits
                final Object groupKey = region != null
                    ? region
                    : CoordinateUtils.getChunkKey(cx >> regionShift, cz >> regionShift);
                if (remoteByRegion == null) {
                    remoteByRegion = new HashMap<>();
                }
                remoteByRegion.computeIfAbsent(groupKey, ignored -> new ArrayList<>()).add(item);
                continue;
            }
            // Path 3: unloaded chunk -> try direct cold .lca CoW section mutation off-tick when no
            // live NewChunkHolder exists (S-005), failing closed to async chunk hydration otherwise.
            if (pendingFutures == null) {
                pendingFutures = new ArrayList<>();
            }
            pendingFutures.add(runColdOrFallbackLive(level, item));
        }

        if (remoteByRegion != null) {
            if (pendingFutures == null) {
                pendingFutures = new ArrayList<>(remoteByRegion.size());
            }
            for (final List<ChunkWorkItem> regionBatch : remoteByRegion.values()) {
                pendingFutures.add(dispatchRemoteRegionBatch(level, regionBatch));
            }
        }

        if (pendingFutures == null || pendingFutures.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        if (pendingFutures.size() == 1) {
            return pendingFutures.get(0);
        }
        return CompletableFuture.allOf(pendingFutures.toArray(CompletableFuture[]::new));
    }

    private static CompletableFuture<Void> dispatchRemoteRegionBatch(
        final ServerLevel level,
        final List<ChunkWorkItem> regionBatch
    ) {
        final ChunkWorkItem anchor = regionBatch.get(0);
        final CompletableFuture<Void> done = new CompletableFuture<>();
        RegionizedServer.getInstance().taskQueue.queueChunkTask(level, anchor.chunkX(), anchor.chunkZ(), () -> {
            List<CompletableFuture<Void>> migratedFutures = null;
            try {
                for (final ChunkWorkItem item : regionBatch) {
                    final int cx = item.chunkX();
                    final int cz = item.chunkZ();
                    if (TickThread.isTickThreadFor(level, cx, cz)) {
                        final LevelChunk loaded = level.getChunkIfLoaded(cx, cz);
                        if (loaded != null) {
                            item.mutation().apply(loaded);
                            continue;
                        }
                    }
                    // Region split or chunk unload migrated this chunk: safely re-dispatch on its owner (F-001).
                    if (migratedFutures == null) {
                        migratedFutures = new ArrayList<>();
                    }
                    migratedFutures.add(runOnOwningChunkThread(level, cx, cz, item.mutation()));
                }
            } catch (final Throwable t) {
                done.completeExceptionally(t);
                return;
            }
            if (migratedFutures == null || migratedFutures.isEmpty()) {
                done.complete(null);
                return;
            }
            CompletableFuture.allOf(migratedFutures.toArray(CompletableFuture[]::new))
                .whenComplete((ignored, err) -> {
                    if (err != null) {
                        done.completeExceptionally(err);
                    } else {
                        done.complete(null);
                    }
                });
        });
        return done;
    }

    private static CompletableFuture<Void> runOnOwningChunkThread(
        final ServerLevel level,
        final int chunkX,
        final int chunkZ,
        final LoadedChunkMutation mutation
    ) {
        if (TickThread.isTickThreadFor(level, chunkX, chunkZ)) {
            final LevelChunk loaded = level.getChunkIfLoaded(chunkX, chunkZ);
            if (loaded != null) {
                try {
                    mutation.apply(loaded);
                    return CompletableFuture.completedFuture(null);
                } catch (final Throwable t) {
                    return CompletableFuture.failedFuture(t);
                }
            }
        }
        return level.getWorld().getChunkAtAsync(chunkX, chunkZ, true).thenCompose(ignoredChunk -> {
            if (TickThread.isTickThreadFor(level, chunkX, chunkZ)) {
                final LevelChunk loaded = level.getChunkIfLoaded(chunkX, chunkZ);
                if (loaded != null) {
                    try {
                        mutation.apply(loaded);
                        return CompletableFuture.completedFuture(null);
                    } catch (final Throwable t) {
                        return CompletableFuture.failedFuture(t);
                    }
                }
            }
            final CompletableFuture<Void> done = new CompletableFuture<>();
            RegionizedServer.getInstance().taskQueue.queueChunkTask(level, chunkX, chunkZ, () -> {
                try {
                    if (!TickThread.isTickThreadFor(level, chunkX, chunkZ)) {
                        runOnOwningChunkThread(level, chunkX, chunkZ, mutation).whenComplete((v, err) -> {
                            if (err != null) {
                                done.completeExceptionally(err);
                            } else {
                                done.complete(null);
                            }
                        });
                        return;
                    }
                    final LevelChunk loaded = level.getChunkIfLoaded(chunkX, chunkZ);
                    if (loaded == null) {
                        done.completeExceptionally(new IllegalStateException(
                            "Chunk (" + chunkX + "," + chunkZ + ") unloaded before region-thread bulk edit ran"
                        ));
                        return;
                    }
                    mutation.apply(loaded);
                    done.complete(null);
                } catch (final Throwable t) {
                    done.completeExceptionally(t);
                }
            });
            return done;
        });
    }

    private static ChunkApplyStats applyOpsToLoadedChunk(
        final ServerLevel level,
        final LevelChunk chunk,
        final List<ResolvedBlockOp> ops,
        final boolean notifyClients,
        final @Nullable UUID actorUuid,
        final String actorName,
        final long bulkCauseId
    ) {
        final int minY = level.getMinY();
        final int maxY = level.getMaxY();
        final LevelChunkSection[] sections = chunk.getSections();
        final boolean[] touchedSections = new boolean[sections.length];
        final boolean[] wasEmptySections = new boolean[sections.length];
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        final boolean checkBe = !chunk.getBlockEntities().isEmpty();
        final boolean auditBulk = bulkCauseId != 0L && io.papermc.paper.spi.PaperHistorySpi.isActionsActive();
        int applied = 0;
        boolean lightDirty = false;

        for (final ResolvedBlockOp op : ops) {
            final int y = op.y();
            if (y < minY || y > maxY) {
                continue;
            }
            final int sectionIdx = chunk.getSectionIndex(y);
            if (sectionIdx < 0 || sectionIdx >= sections.length) {
                continue;
            }
            final LevelChunkSection section = sections[sectionIdx];
            final BlockState target = op.state();
            if (section.hasOnlyAir() && target.isAir()) {
                continue;
            }
            if (!touchedSections[sectionIdx]) {
                wasEmptySections[sectionIdx] = section.hasOnlyAir();
            }
            final int lx = op.x() & 15;
            final int ly = y & 15;
            final int lz = op.z() & 15;
            final BlockState previous = section.setBlockState(lx, ly, lz, target, false);
            if (previous != target) {
                if (checkBe && previous.hasBlockEntity() && !target.hasBlockEntity()) {
                    mutablePos.set(op.x(), y, op.z());
                    chunk.removeBlockEntity(mutablePos);
                }
                if (!lightDirty && LightEngine.hasDifferentLightProperties(previous, target)) {
                    lightDirty = true;
                }
                chunk.goldleaf$updateHeightmaps(lx, y, lz, target);
                if (auditBulk) {
                    mutablePos.set(op.x(), y, op.z());
                    if (target.isAir()) {
                        io.papermc.paper.spi.PaperHistorySpi.onBlockBreak(
                            level, mutablePos, actorUuid, actorName, previous, target, bulkCauseId
                        );
                    } else {
                        io.papermc.paper.spi.PaperHistorySpi.onBlockPlace(
                            level, mutablePos, actorUuid, actorName, previous, target, bulkCauseId
                        );
                    }
                }
                touchedSections[sectionIdx] = true;
                applied++;
            }
        }

        int sectionCount = 0;
        for (int i = 0; i < touchedSections.length; i++) {
            if (touchedSections[i]) {
                sectionCount++;
                final boolean isEmpty = sections[i].hasOnlyAir();
                if (wasEmptySections[i] != isEmpty) {
                    lightDirty = true;
                    level.getChunkSource().onSectionEmptinessChanged(
                        chunk.getPos().x(), chunk.getSectionYFromSectionIndex(i), chunk.getPos().z(), isEmpty
                    );
                }
            }
        }
        if (applied > 0) {
            finishMutatedChunk(level, chunk, notifyClients);
        }
        return new ChunkApplyStats(applied, sectionCount, lightDirty);
    }

    private static String resolveBulkActorName(final @Nullable UUID actorUuid) {
        if (actorUuid == null) {
            return "#bulk_edit";
        }
        final String known = dev.leafcraft.goldleaf.audit.GoldLeafAuditService.global()
            .resolveActorNameByUuid(actorUuid);
        if (known != null && !known.isBlank()) {
            return known;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            final net.minecraft.server.level.ServerPlayer online = server.getPlayerList().getPlayer(actorUuid);
            if (online != null) {
                return online.getScoreboardName();
            }
        }
        return actorUuid.toString();
    }

    private static void recordColdOpsAudit(
        final ServerLevel level,
        final List<ResolvedBlockOp> ops,
        final @Nullable UUID actorUuid,
        final String actorName,
        final long bulkCauseId
    ) {
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        final BlockState air = Blocks.AIR.defaultBlockState();
        for (final ResolvedBlockOp op : ops) {
            mutablePos.set(op.x(), op.y(), op.z());
            final BlockState target = op.state();
            if (target.isAir()) {
                io.papermc.paper.spi.PaperHistorySpi.onBlockBreak(
                    level, mutablePos, actorUuid, actorName, air, target, bulkCauseId
                );
            } else {
                io.papermc.paper.spi.PaperHistorySpi.onBlockPlace(
                    level, mutablePos, actorUuid, actorName, air, target, bulkCauseId
                );
            }
        }
    }

    private static void recordCuboidAuditSummary(
        final ServerLevel level,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final BlockState target,
        final @Nullable UUID actorUuid,
        final String actorName,
        final long bulkCauseId,
        final boolean perBlock
    ) {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        if (perBlock) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int x = minX; x <= maxX; x++) {
                        mutablePos.set(x, y, z);
                        if (target.isAir()) {
                            io.papermc.paper.spi.PaperHistorySpi.onBlockBreak(
                                level, mutablePos, actorUuid, actorName, air, target, bulkCauseId
                            );
                        } else {
                            io.papermc.paper.spi.PaperHistorySpi.onBlockPlace(
                                level, mutablePos, actorUuid, actorName, air, target, bulkCauseId
                            );
                        }
                    }
                }
            }
            return;
        }
        // Large cuboid fills emit one anchor record per touched chunk under shared bulkCauseId to keep rings bounded.
        mutablePos.set(minX, minY, minZ);
        io.papermc.paper.spi.PaperHistorySpi.onBlockChange(
            level, mutablePos, actorUuid, actorName, air, target, bulkCauseId
        );
    }

    private static CuboidApplyStats applyCuboidToLoadedChunk(
        final ServerLevel level,
        final LevelChunk chunk,
        final String worldName,
        final @Nullable UUID actorId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final BlockState target,
        final ClaimVerifier claimVerifier,
        final boolean notifyClients
    ) {
        final LevelChunkSection[] sections = chunk.getSections();
        final boolean allowAll = claimVerifier == ClaimVerifier.ALLOW_ALL;
        final boolean targetIsAir = target.isAir();
        final boolean uniformEligible = !target.isRandomlyTicking()
            && !target.hasBlockEntity()
            && !CollisionUtil.isSpecialCollidingBlock(target);
        final short uniformNonEmpty = targetIsAir ? (short) 0 : (short) 4096;
        final FluidState targetFluid = target.getFluidState();
        final short uniformFluid = targetFluid.isEmpty() ? (short) 0 : (short) 4096;
        final short uniformTickingFluid = (!targetFluid.isEmpty() && targetFluid.isRandomlyTicking())
            ? (short) 4096
            : (short) 0;

        final int chunkBaseX = chunk.getPos().x() << 4;
        final int chunkBaseZ = chunk.getPos().z() << 4;
        final int minSecIdx = chunk.getSectionIndex(minY);
        final int maxSecIdx = chunk.getSectionIndex(maxY);
        final int lxStart = minX & 15;
        final int lxEnd = maxX & 15;
        final int lzStart = minZ & 15;
        final int lzEnd = maxZ & 15;
        final boolean fullHorizontal = lxStart == 0 && lxEnd == 15 && lzStart == 0 && lzEnd == 15;
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        final boolean checkBe = !target.hasBlockEntity() && !chunk.getBlockEntities().isEmpty();

        int applied = 0;
        int denied = 0;
        int sectionsTouched = 0;
        boolean lightDirty = false;

        for (int secIdx = minSecIdx; secIdx <= maxSecIdx; secIdx++) {
            if (secIdx < 0 || secIdx >= sections.length) {
                continue;
            }
            final LevelChunkSection section = sections[secIdx];
            final int secBaseY = chunk.getSectionYFromSectionIndex(secIdx) << 4;
            final int yStart = Math.max(minY, secBaseY);
            final int yEnd = Math.min(maxY, secBaseY + 15);
            final int lyStart = yStart & 15;
            final int lyEnd = yEnd & 15;
            final boolean wasEmpty = section.hasOnlyAir();

            // O(1) skip for air-into-air sections
            if (wasEmpty && targetIsAir) {
                if (!allowAll) {
                    for (int y = yStart; y <= yEnd; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            for (int x = minX; x <= maxX; x++) {
                                if (!claimVerifier.canModifyBlock(actorId, worldName, x, y, z)) {
                                    denied++;
                                }
                            }
                        }
                    }
                }
                continue;
            }

            // O(1) uniform full-section overwrite for BOTH air and non-air sections (4,096 blocks in one call)
            if (allowAll
                && fullHorizontal
                && lyStart == 0
                && lyEnd == 15
                && uniformEligible) {
                if (checkBe) {
                    removeBlockEntitiesInSection(chunk, secBaseY);
                }
                final int outcome = section.paper$replaceUniformBlockSection(
                    target, uniformNonEmpty, uniformFluid, uniformTickingFluid
                );
                if (outcome == LevelChunkSection.UNIFORM_REPLACE_NOOP) {
                    continue;
                }
                if (outcome != LevelChunkSection.UNIFORM_REPLACE_INELIGIBLE) {
                    applied += 4096;
                    sectionsTouched++;
                    if (outcome == LevelChunkSection.UNIFORM_REPLACE_LIGHT_DIRTY) {
                        lightDirty = true;
                    }
                    final boolean isEmpty = section.hasOnlyAir();
                    if (wasEmpty != isEmpty) {
                        lightDirty = true;
                        level.getChunkSource().onSectionEmptinessChanged(
                            chunk.getPos().x(), chunk.getSectionYFromSectionIndex(secIdx), chunk.getPos().z(), isEmpty
                        );
                    }
                    continue;
                }
            }

            boolean sectionChanged = false;
            if (allowAll) {
                final long boxResult = section.paper$fillBox(
                    lxStart, lyStart, lzStart, lxEnd, lyEnd, lzEnd,
                    target, chunk, chunkBaseX, secBaseY, chunkBaseZ
                );
                final int secApplied = (int) boxResult;
                if (secApplied > 0) {
                    applied += secApplied;
                    sectionChanged = true;
                    if ((boxResult & LevelChunkSection.FILL_BOX_LIGHT_DIRTY_MASK) != 0L) {
                        lightDirty = true;
                    }
                }
            } else {
                for (int y = yStart; y <= yEnd; y++) {
                    final int ly = y & 15;
                    for (int z = minZ; z <= maxZ; z++) {
                        final int lz = z & 15;
                        for (int x = minX; x <= maxX; x++) {
                            if (!claimVerifier.canModifyBlock(actorId, worldName, x, y, z)) {
                                denied++;
                                continue;
                            }
                            final BlockState previous = section.setBlockState(x & 15, ly, lz, target, false);
                            if (previous != target) {
                                if (checkBe && previous.hasBlockEntity()) {
                                    mutablePos.set(x, y, z);
                                    chunk.removeBlockEntity(mutablePos);
                                }
                                if (!lightDirty && LightEngine.hasDifferentLightProperties(previous, target)) {
                                    lightDirty = true;
                                }
                                applied++;
                                sectionChanged = true;
                            }
                        }
                    }
                }
            }

            if (sectionChanged) {
                sectionsTouched++;
                final boolean isEmpty = section.hasOnlyAir();
                if (wasEmpty != isEmpty) {
                    lightDirty = true;
                    level.getChunkSource().onSectionEmptinessChanged(
                        chunk.getPos().x(), chunk.getSectionYFromSectionIndex(secIdx), chunk.getPos().z(), isEmpty
                    );
                }
            }
        }

        if (applied > 0) {
            if (allowAll || denied == 0) {
                chunk.goldleaf$updateHeightmapsCuboid(lxStart, lxEnd, minY, maxY, lzStart, lzEnd, target);
            } else {
                // Partial claim denials inside the cuboid: recompute exact columns touched.
                for (int z = minZ; z <= maxZ; z++) {
                    final int lz = z & 15;
                    for (int x = minX; x <= maxX; x++) {
                        final int lx = x & 15;
                        for (int y = maxY; y >= minY; y--) {
                            chunk.goldleaf$updateHeightmaps(lx, y, lz, chunk.getBlockState(x, y, z));
                        }
                    }
                }
            }
            finishMutatedChunk(level, chunk, notifyClients);
        }
        return new CuboidApplyStats(applied, denied, sectionsTouched, lightDirty);
    }

    private static void removeBlockEntitiesInSection(final LevelChunk chunk, final int secBaseY) {
        if (chunk.getBlockEntities().isEmpty()) {
            return;
        }
        final int secMaxY = secBaseY + 15;
        List<BlockPos> toRemove = null;
        for (final BlockPos pos : chunk.getBlockEntities().keySet()) {
            final int y = pos.getY();
            if (y >= secBaseY && y <= secMaxY) {
                if (toRemove == null) {
                    toRemove = new ArrayList<>();
                }
                toRemove.add(pos);
            }
        }
        if (toRemove != null) {
            for (final BlockPos pos : toRemove) {
                chunk.removeBlockEntity(pos);
            }
        }
    }

    private static void finishMutatedChunk(
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean notifyClients
    ) {
        chunk.markUnsaved();
        PlayerWorkingSetPagerSpi.notifyChunkMutated(level, chunk.coordinateKey);
        if (!notifyClients || level == null) {
            return;
        }
        final ChunkPos pos = chunk.getPos();
        final var chunkTaskScheduler = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler();
        if (chunkTaskScheduler == null || chunkTaskScheduler.chunkHolderManager == null) {
            return;
        }
        final NewChunkHolder chunkHolder =
            chunkTaskScheduler.chunkHolderManager.getChunkHolder(pos.x(), pos.z());
        if (chunkHolder == null || chunkHolder.vanillaChunkHolder == null) {
            return;
        }
        final List<ServerPlayer> players =
            ((ChunkSystemChunkHolder) chunkHolder.vanillaChunkHolder).moonrise$getPlayers(false);
        if (players.isEmpty()) {
            return;
        }
        final ClientboundLevelChunkWithLightPacket packet =
            new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, true);
        for (final ServerPlayer player : players) {
            final ServerGamePacketListenerImpl conn = player.connection;
            if (conn != null) {
                conn.send(packet);
            }
        }
    }

    record ResolvedBlockOp(int x, int y, int z, BlockState state) {
    }

    record ChunkApplyStats(int appliedBlocks, int sectionsTouched, boolean lightDirty) {
    }

    private record CuboidApplyStats(int appliedBlocks, int claimDeniedBlocks, int sectionsTouched, boolean lightDirty) {
    }
}
