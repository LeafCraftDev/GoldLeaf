package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import com.mojang.logging.LogUtils;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathType;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Phase-Split Read-Only parallel C11 {@code GlSparseVoxelGrid} A* pathfinding pre-pass for
 * standard {@link GroundPathNavigation} mobs ({@code goldleaf-ADR-039}, {@code goldleaf-ADR-041}).
 *
 * <p>Solves pending {@code hasDelayedRecomputation} paths and active target-pursuit requests
 * concurrently across borrowed idle tick threads over RAII-pinned live {@code .lca} slabs
 * ({@code FLAT_BITPACK}, {@code DELTA_ROARING}, {@code UNIFORM}, and cached {@code 2 KiB} fallback
 * tiles). Any special terrain (fluid, door, fence, hazard, ice, slime, slab/stair floor) fails
 * closed with {@code GL_ASTAR_FALLBACK_SPECIAL} so vanilla {@code PathFinder} handles it verbatim.
 * Installed 1-tick paths are consumed inside {@link PathNavigation#createPath} strictly
 * <em>after</em> {@code EntityPathfindEvent} fires on the owning {@code TickThread}, and any
 * unconsumed slots are cleared unconditionally in {@link #clearTickPrecomputedSlots()} ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-039, goldleaf-ADR-041, goldleaf-ADR-028, goldleaf-ADR-008
 * @trace F-001, S-001, S-002, S-004, S-005
 */
public final class ParallelPathfindingCoordinator {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final int MIN_SLICE_REQS = 4;
    private static final int STRIDE_NODES = 96;
    private static final int INITIAL_REQ_CAP = 128;
    private static final int INITIAL_GRID_CAP = 512;
    private static final int INITIAL_FALLBACK_TILES = 128;
    private static final int MAX_CACHED_FALLBACK_TILES = 16384;
    private static final int MAX_SECTION_SPAN = 3;

    private static final ParallelPathfindingCoordinator GLOBAL = new ParallelPathfindingCoordinator(false, 8, 256, null);

    @FunctionalInterface
    public interface RangeDispatcher {
        boolean dispatch(int totalWork, int minSlice, RegionReadFanOutSpi.RangeTask task);
    }

    private volatile boolean enabled;
    private volatile int minMobs;
    private volatile int maxNodes;
    private final @Nullable RangeDispatcher customDispatcher;

    private final List<ThreadScratch> allScratches = new ArrayList<>();
    private final ThreadLocal<ThreadScratch> threadScratch = ThreadLocal.withInitial(() -> {
        final ThreadScratch ts = new ThreadScratch();
        synchronized (this.allScratches) {
            this.allScratches.add(ts);
        }
        return ts;
    });

    private final AtomicLong totalPasses = new AtomicLong();
    private final AtomicLong totalPathsPreSolved = new AtomicLong();
    private final AtomicLong totalFallbackSpecial = new AtomicLong();
    private final AtomicLong totalFailedClosed = new AtomicLong();

    private static final class ThreadScratch {
        NativeOffHeapAllocator.NativeBlock reqsBlock;
        NativeOffHeapAllocator.NativeBlock resBlock;
        NativeOffHeapAllocator.NativeBlock outPoolBlock;
        int reqCap;

        NativeOffHeapAllocator.NativeBlock sparseKeysBlock;
        NativeOffHeapAllocator.NativeBlock sparseDescsBlock;
        NativeOffHeapAllocator.NativeBlock sparseGridBlock;
        int gridTableCap;

        NativeOffHeapAllocator.NativeBlock nibbleFallbackBlock;
        int fallbackTileCap;
        int fallbackTileUsed;
        long[] fallbackEpochs;
        byte[] fallbackSummaries;
        final Long2IntOpenHashMap fallbackSlotBySecPos = new Long2IntOpenHashMap(256);

        final ArrayList<GroundPathNavigation> reqNavs = new ArrayList<>(128);
        final LongArrayList reqFromLongs = new LongArrayList(128);
        final LongArrayList reqTargetLongs = new LongArrayList(128);
        final ArrayList<BlockPos> reqGoalPositions = new ArrayList<>(128);
        int[] reqReaches = new int[128];

        final ArrayList<GoldLeafOffHeapBlockSectionBacking> pinnedBackings = new ArrayList<>(128);
        final LongOpenHashSet seenSectionKeys = new LongOpenHashSet(512);
        final LongArrayList sectionCoords = new LongArrayList(512);
        final byte[] stage2048 = new byte[SectionVoxelTileArena.TILE_BYTES];
        final Reference2ByteOpenHashMap<BlockState> classifyCache = new Reference2ByteOpenHashMap<>(64);
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView liveViewTmp =
            new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView();

        final ArrayList<PathNavigation> installedNavs = new ArrayList<>(128);
        boolean closed;

        ThreadScratch() {
            this.reqCap = INITIAL_REQ_CAP;
            this.reqsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.reqCap * GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES, 64L, true
            );
            this.resBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.reqCap * GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES, 64L, true
            );
            this.outPoolBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.reqCap * STRIDE_NODES * 3L * 4L, 64L, true
            );
            this.gridTableCap = INITIAL_GRID_CAP;
            this.sparseKeysBlock = NativeOffHeapAllocator.allocateZeroed((long) this.gridTableCap * 8L, 64L, true);
            this.sparseDescsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.gridTableCap * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES, 64L, true
            );
            this.sparseGridBlock = NativeOffHeapAllocator.allocateZeroed(
                GoldLeafNativeBridge.GL_SPARSE_VOXEL_GRID_BYTES, 64L, true
            );
            this.fallbackTileCap = INITIAL_FALLBACK_TILES;
            this.nibbleFallbackBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.fallbackTileCap * SectionVoxelTileArena.TILE_BYTES, 64L, true
            );
            this.fallbackEpochs = new long[this.fallbackTileCap];
            this.fallbackSummaries = new byte[this.fallbackTileCap];
            this.fallbackSlotBySecPos.defaultReturnValue(-1);
        }

        void ensureReqCapacity(final int needed) {
            if (needed <= this.reqCap) {
                return;
            }
            int next = this.reqCap;
            while (next < needed) {
                next <<= 1;
            }
            this.reqsBlock.freeNow();
            this.resBlock.freeNow();
            this.outPoolBlock.freeNow();
            this.reqCap = next;
            this.reqsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES, 64L, true
            );
            this.resBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES, 64L, true
            );
            this.outPoolBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * STRIDE_NODES * 3L * 4L, 64L, true
            );
            if (this.reqReaches.length < next) {
                this.reqReaches = java.util.Arrays.copyOf(this.reqReaches, next);
            }
        }

        void ensureGridTableCapacity(final int neededSlots) {
            if (neededSlots <= this.gridTableCap) {
                return;
            }
            int next = this.gridTableCap;
            while (next < neededSlots) {
                next <<= 1;
            }
            this.sparseKeysBlock.freeNow();
            this.sparseDescsBlock.freeNow();
            this.gridTableCap = next;
            this.sparseKeysBlock = NativeOffHeapAllocator.allocateZeroed((long) next * 8L, 64L, true);
            this.sparseDescsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES, 64L, true
            );
        }

        void ensureFallbackTileCapacity(final int neededTiles) {
            if (neededTiles <= this.fallbackTileCap) {
                return;
            }
            int next = this.fallbackTileCap;
            while (next < neededTiles) {
                next <<= 1;
            }
            final NativeOffHeapAllocator.NativeBlock newBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * SectionVoxelTileArena.TILE_BYTES, 64L, true
            );
            if (this.fallbackTileUsed > 0) {
                MemorySegment.copy(
                    this.nibbleFallbackBlock.segment(), 0L,
                    newBlock.segment(), 0L,
                    (long) this.fallbackTileUsed * SectionVoxelTileArena.TILE_BYTES
                );
            }
            this.nibbleFallbackBlock.freeNow();
            this.nibbleFallbackBlock = newBlock;
            this.fallbackEpochs = java.util.Arrays.copyOf(this.fallbackEpochs, next);
            this.fallbackSummaries = java.util.Arrays.copyOf(this.fallbackSummaries, next);
            this.fallbackTileCap = next;
        }

        int getOrBuildCachedFallbackSlot(final long secPosLong, final LevelChunkSection section) {
            final long epoch = section.paper$getSectionEpoch();
            final int existing = this.fallbackSlotBySecPos.get(secPosLong);
            if (existing >= 0 && this.fallbackEpochs[existing] == epoch) {
                return existing;
            }
            final int slot;
            if (existing >= 0) {
                slot = existing;
            } else {
                if (this.fallbackTileUsed >= MAX_CACHED_FALLBACK_TILES) {
                    return -1;
                }
                slot = this.fallbackTileUsed++;
                this.ensureFallbackTileCapacity(this.fallbackTileUsed);
                this.fallbackSlotBySecPos.put(secPosLong, slot);
            }
            this.classifyCache.clear();
            final byte summary = SectionVoxelTileArena.encodeSectionIntoBytes(section, this.stage2048, this.classifyCache);
            this.fallbackEpochs[slot] = epoch;
            this.fallbackSummaries[slot] = summary;
            final long off = (long) slot * SectionVoxelTileArena.TILE_BYTES;
            MemorySegment.copy(this.stage2048, 0, this.nibbleFallbackBlock.segment(), ValueLayout.JAVA_BYTE, off, SectionVoxelTileArena.TILE_BYTES);
            return slot;
        }

        void close() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            this.reqsBlock.freeNow();
            this.resBlock.freeNow();
            this.outPoolBlock.freeNow();
            this.sparseKeysBlock.freeNow();
            this.sparseDescsBlock.freeNow();
            this.sparseGridBlock.freeNow();
            this.nibbleFallbackBlock.freeNow();
        }
    }

    public ParallelPathfindingCoordinator(
        final boolean enabled,
        final int minMobs,
        final int maxNodes,
        final @Nullable RangeDispatcher customDispatcher
    ) {
        this.customDispatcher = customDispatcher;
        this.reconfigure(enabled, minMobs, maxNodes);
    }

    public static ParallelPathfindingCoordinator global() {
        return GLOBAL;
    }

    public void reconfigure(final boolean enabled, final int minMobs, final int maxNodes) {
        this.enabled = enabled;
        this.minMobs = Math.max(2, minMobs);
        this.maxNodes = Math.max(32, Math.min(2048, maxNodes));
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public long totalPasses() {
        return this.totalPasses.get();
    }

    public long totalPathsPreSolved() {
        return this.totalPathsPreSolved.get();
    }

    public long totalFallbackSpecial() {
        return this.totalFallbackSpecial.get();
    }

    public long totalFailedClosed() {
        return this.totalFailedClosed.get();
    }

    /**
     * Runs one Phase-Split Read-Only C11 A* pathfinding pre-pass for eligible
     * {@link GroundPathNavigation} mobs in the current region.
     *
     * @return number of 1-tick {@link Path} results installed on {@link PathNavigation} instances
     */
    public int runPrePass(final @Nullable ServerLevel level, final @Nullable RegionizedWorldData worldData) {
        if (!this.enabled || level == null || worldData == null || !GoldLeafNativeBridge.isAvailable()) {
            return 0;
        }
        if (this.customDispatcher == null
            && !RegionReadFanOutSpi.isFanOutActive(level, Math.max(this.minMobs, worldData.getEntityCount()))) {
            return 0;
        }

        final ThreadScratch ts = this.threadScratch.get();
        if (ts.closed) {
            return 0;
        }
        this.clearInstalledNavs(ts);
        ts.reqNavs.clear();
        ts.reqFromLongs.clear();
        ts.reqTargetLongs.clear();
        ts.reqGoalPositions.clear();
        ts.seenSectionKeys.clear();
        ts.sectionCoords.clear();

        final TickRateManager tickRateManager = level.tickRateManager();
        final int minSecY = level.getMinSectionY();
        final int maxSecY = level.getMaxSectionY();
        final int maxNodeBudget = this.maxNodes;

        // Serial TickThread snapshot (F-001): scan loaded LivingEntities directly so dupe piles
        // of items/orbs/vehicles are skipped without iterating every ticking entity.
        final int loadedLivingCount = worldData.goldleaf$getLoadedLivingEntityCount();
        final LivingEntity[] loadedLivingRaw =
            loadedLivingCount > 0 ? worldData.goldleaf$getLoadedLivingEntitiesRaw() : null;
        if (loadedLivingRaw != null) {
            for (int li = 0; li < loadedLivingCount; li++) {
                final LivingEntity entity = loadedLivingRaw[li];
                if (!(entity instanceof Mob mob)
                    || mob.goldleaf$dormant
                    || !mob.isAlive()
                    || mob.isRemoved()
                    || mob.isNoAi()
                    || !mob.onGround()
                    || mob.isInLiquid()
                    || mob.isPassenger()
                    || mob.paper$isParallelC11Ticked()) {
                    continue;
                }
                if (tickRateManager.isEntityFrozen(mob)) {
                    continue;
                }
                if (mob.getBbWidth() > 0.99F || mob.getBbHeight() > 2.0F) {
                    continue;
                }
                if (!(mob.getNavigation() instanceof GroundPathNavigation nav)) {
                    continue;
                }
                if (nav.goldleaf$avoidsSun() || nav.goldleaf$hasSpecialWalkFlags()) {
                    continue;
                }

                final BlockPos resolvedTarget;
                final int reach;
                if (nav.goldleaf$hasDelayedRecomputation() && nav.goldleaf$getTargetPos() != null) {
                    final BlockPos delayed = nav.goldleaf$getTargetPos();
                    reach = nav.goldleaf$getReachRange();
                    resolvedTarget = nav.goldleaf$resolveSurfaceTargetPos(delayed, reach);
                } else {
                    final LivingEntity combatTarget = mob.getTarget();
                    if (combatTarget == null || !combatTarget.isAlive() || combatTarget.isRemoved()) {
                        continue;
                    }
                    final BlockPos rawGoal = combatTarget.blockPosition();
                    final BlockPos curTarget = nav.goldleaf$getTargetPos();
                    if (!nav.isDone() && curTarget != null && curTarget.equals(rawGoal)) {
                        continue;
                    }
                    final double followRange = Math.min(48.0D, mob.getAttributeValue(Attributes.FOLLOW_RANGE));
                    final double dx = combatTarget.getX() - mob.getX();
                    final double dz = combatTarget.getZ() - mob.getZ();
                    if (dx * dx + dz * dz > followRange * followRange) {
                        continue;
                    }
                    reach = 1;
                    resolvedTarget = nav.goldleaf$resolveSurfaceTargetPos(rawGoal, reach);
                }
                if (resolvedTarget == null) {
                    continue;
                }
                final BlockPos fromPos = mob.blockPosition();
                if (fromPos.equals(resolvedTarget)) {
                    continue;
                }

                final int sSecX = SectionPos.blockToSectionCoord(fromPos.getX());
                final int sSecY = SectionPos.blockToSectionCoord(fromPos.getY());
                final int sSecZ = SectionPos.blockToSectionCoord(fromPos.getZ());
                final int gSecX = SectionPos.blockToSectionCoord(resolvedTarget.getX());
                final int gSecY = SectionPos.blockToSectionCoord(resolvedTarget.getY());
                final int gSecZ = SectionPos.blockToSectionCoord(resolvedTarget.getZ());
                if (Math.abs(gSecX - sSecX) > MAX_SECTION_SPAN
                    || Math.abs(gSecZ - sSecZ) > MAX_SECTION_SPAN
                    || Math.abs(gSecY - sSecY) > 2) {
                    continue;
                }

                final int reqIdx = ts.reqNavs.size();
                ts.ensureReqCapacity(reqIdx + 1);
                ts.reqNavs.add(nav);
                ts.reqFromLongs.add(fromPos.asLong());
                ts.reqTargetLongs.add(resolvedTarget.asLong());
                ts.reqGoalPositions.add(resolvedTarget);
                ts.reqReaches[reqIdx] = reach;

                final MemorySegment reqSeg = ts.reqsBlock.segment();
                final long base = (long) reqIdx * GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES;
                reqSeg.set(INT_LE, base, fromPos.getX());
                reqSeg.set(INT_LE, base + 4L, fromPos.getY());
                reqSeg.set(INT_LE, base + 8L, fromPos.getZ());
                reqSeg.set(INT_LE, base + 12L, resolvedTarget.getX());
                reqSeg.set(INT_LE, base + 16L, resolvedTarget.getY());
                reqSeg.set(INT_LE, base + 20L, resolvedTarget.getZ());
                reqSeg.set(FLOAT_LE, base + 24L, mob.getBbWidth());
                reqSeg.set(FLOAT_LE, base + 28L, mob.getBbHeight());
                reqSeg.set(INT_LE, base + 32L, mob.getMaxFallDistance());
                reqSeg.set(INT_LE, base + 36L, maxNodeBudget);
                reqSeg.set(INT_LE, base + 40L, reach);
                reqSeg.set(INT_LE, base + 44L, STRIDE_NODES);

                final int x0 = Math.min(sSecX, gSecX) - 1;
                final int x1 = Math.max(sSecX, gSecX) + 1;
                final int y0 = Math.max(minSecY, Math.min(sSecY, gSecY) - 1);
                final int y1 = Math.min(maxSecY, Math.max(sSecY, gSecY) + 1);
                final int z0 = Math.min(sSecZ, gSecZ) - 1;
                final int z1 = Math.max(sSecZ, gSecZ) + 1;
                for (int sy = y0; sy <= y1; sy++) {
                    for (int sz = z0; sz <= z1; sz++) {
                        for (int sx = x0; sx <= x1; sx++) {
                            final long packed = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
                            if (ts.seenSectionKeys.add(packed)) {
                                ts.sectionCoords.add(SectionPos.asLong(sx, sy, sz));
                            }
                        }
                    }
                }
            }
        }

        final int nReqs = ts.reqNavs.size();
        if (nReqs < this.minMobs) {
            ts.reqNavs.clear();
            return 0;
        }

        // Build immutable RAII-pinned GlSparseVoxelGrid (S-002)
        final int nSections = ts.sectionCoords.size();
        int tableSize = 64;
        while (tableSize < nSections * 2) {
            tableSize <<= 1;
        }
        ts.ensureGridTableCapacity(tableSize);
        final int tableMask = tableSize - 1;
        final MemorySegment keysSeg = ts.sparseKeysBlock.segment();
        final MemorySegment descsSeg = ts.sparseDescsBlock.segment();
        for (int k = 0; k < tableSize; k++) {
            keysSeg.set(LONG_LE, (long) k * 8L, GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY);
        }

        ts.pinnedBackings.clear();
        if (ts.fallbackTileUsed >= MAX_CACHED_FALLBACK_TILES - 1024) {
            ts.fallbackSlotBySecPos.clear();
            ts.fallbackTileUsed = 0;
        }
        int fallbackTileCount = 0;
        final int worldMinY = level.getMinY();
        final int worldMaxY = worldMinY + level.getHeight();

        try {
            for (int s = 0; s < nSections; s++) {
                final long secPosLong = ts.sectionCoords.getLong(s);
                final int sx = SectionPos.x(secPosLong);
                final int sy = SectionPos.y(secPosLong);
                final int sz = SectionPos.z(secPosLong);
                if (!TickThread.isTickThreadFor(level, sx, sz)) {
                    continue;
                }
                final ChunkAccess rawChunk = level.getChunkIfLoadedImmediately(sx, sz);
                if (!(rawChunk instanceof LevelChunk chunk)) {
                    continue;
                }
                final int secIdx = chunk.getSectionIndexFromSectionY(sy);
                if (secIdx < 0 || secIdx >= chunk.paper$getSectionCountRaw()) {
                    continue;
                }
                final long key = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
                int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 32) & tableMask;
                while (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
                    slot = (slot + 1) & tableMask;
                }
                final long descBase = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;

                if (chunk.paper$isSectionEmpty(secIdx)) {
                    keysSeg.set(LONG_LE, (long) slot * 8L, key);
                    writeUniformDesc(descsSeg, descBase, (byte) 0);
                    continue;
                }
                final ColdSectionBackingSpi<BlockState> directSpi = chunk.paper$getDirectBacking(secIdx);
                if (directSpi instanceof GoldLeafOffHeapBlockSectionBacking lcaBacking
                    && lcaBacking.tryPinForNativeRead(ts.liveViewTmp)) {
                    ts.pinnedBackings.add(lcaBacking);
                    keysSeg.set(LONG_LE, (long) slot * 8L, key);
                    writeLiveDesc(descsSeg, descBase, ts.liveViewTmp);
                    continue;
                }
                final BlockState uniformState = chunk.paper$getUniformState(secIdx);
                if (uniformState != null) {
                    keysSeg.set(LONG_LE, (long) slot * 8L, key);
                    writeUniformDesc(descsSeg, descBase, SectionVoxelTileArena.classifyBlockState(uniformState));
                    continue;
                }
                final LevelChunkSection matSec = chunk.paper$getSectionIfMaterialized(secIdx);
                final LevelChunkSection section = matSec != null ? matSec : chunk.getSection(secIdx);
                final int tileSlot = ts.getOrBuildCachedFallbackSlot(secPosLong, section);
                if (tileSlot < 0) {
                    continue;
                }
                keysSeg.set(LONG_LE, (long) slot * 8L, key);
                writeNibbleDescRelative(
                    descsSeg,
                    descBase,
                    (long) tileSlot * SectionVoxelTileArena.TILE_BYTES,
                    ts.fallbackSummaries[tileSlot]
                );
                fallbackTileCount++;
            }

            if (fallbackTileCount > 0) {
                final long fallbackBaseAddr = ts.nibbleFallbackBlock.segment().address();
                for (int slot = 0; slot < tableSize; slot++) {
                    if (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
                        final long descOff = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;
                        if (descsSeg.get(ValueLayout.JAVA_BYTE, descOff + 29L) == SectionVoxelTileArena.TILE_MODE_NIBBLE_2KIB) {
                            final long relOff = descsSeg.get(LONG_LE, descOff);
                            descsSeg.set(LONG_LE, descOff, fallbackBaseAddr + relOff);
                        }
                    }
                }
            }

            final MemorySegment gridSeg = ts.sparseGridBlock.segment();
            gridSeg.set(LONG_LE, 0L, keysSeg.address());
            gridSeg.set(LONG_LE, 8L, descsSeg.address());
            gridSeg.set(INT_LE, 16L, tableMask);
            gridSeg.set(INT_LE, 20L, 0);

            final MemorySegment reqsSeg = ts.reqsBlock.segment();
            final MemorySegment resSeg = ts.resBlock.segment();
            final MemorySegment outPoolSeg = ts.outPoolBlock.segment();
            final AtomicInteger nativeErr = new AtomicInteger(0);

            // Parallel read-only C11 A* fan-out across borrowed idle tick threads via NativeComputeRing (goldleaf-ADR-039, ADR-041, ADR-049)
            final RegionReadFanOutSpi.RangeTask worker = (startIdx, endIdx) -> {
                final NativeComputeRing ring = NativeComputeRing.forCurrentThread();
                final int rc = ring.enqueueSparseVoxelAStar(
                    3L,
                    gridSeg,
                    worldMinY,
                    worldMaxY,
                    reqsSeg,
                    resSeg,
                    outPoolSeg,
                    STRIDE_NODES,
                    startIdx,
                    endIdx
                ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
                if (rc != GoldLeafNativeBridge.GL_OK) {
                    nativeErr.compareAndSet(0, rc);
                }
            };

            final boolean ok = this.customDispatcher != null
                ? this.customDispatcher.dispatch(nReqs, MIN_SLICE_REQS, worker)
                : RegionReadFanOutSpi.dispatchRange(nReqs, MIN_SLICE_REQS, worker);
            if (!ok || nativeErr.get() != 0) {
                this.totalFailedClosed.incrementAndGet();
                return 0;
            }
        } catch (final Throwable t) {
            this.totalFailedClosed.incrementAndGet();
            LOGGER.warn("[GoldLeafParallelPath] Parallel C11 pathfinding pre-pass failed; failing closed to Java PathFinder", t);
            return 0;
        } finally {
            for (int i = 0, len = ts.pinnedBackings.size(); i < len; i++) {
                ts.pinnedBackings.get(i).releaseGatherWritePin();
            }
            ts.pinnedBackings.clear();
        }

        // Serial TickThread commit (F-001): materialize 1-tick Path objects & install on PathNavigation
        final long gameTime = level.getGameTime();
        final MemorySegment resSeg = ts.resBlock.segment();
        final MemorySegment outPoolSeg = ts.outPoolBlock.segment();
        int installed = 0;
        int fallbackSpecial = 0;
        for (int i = 0; i < nReqs; i++) {
            final long resOff = (long) i * GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES;
            final int status = resSeg.get(INT_LE, resOff);
            final int pathLen = resSeg.get(INT_LE, resOff + 4L);
            if (status != GoldLeafNativeBridge.GL_ASTAR_OK || pathLen <= 0 || pathLen > STRIDE_NODES) {
                if (status == GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL) {
                    fallbackSpecial++;
                }
                continue;
            }
            final ArrayList<Node> nodes = new ArrayList<>(pathLen);
            final long slotBase = (long) i * STRIDE_NODES * 3L * 4L;
            for (int n = 0; n < pathLen; n++) {
                final long off = slotBase + (long) n * 12L;
                final Node node = new Node(
                    outPoolSeg.get(INT_LE, off),
                    outPoolSeg.get(INT_LE, off + 4L),
                    outPoolSeg.get(INT_LE, off + 8L)
                );
                node.type = PathType.WALKABLE;
                nodes.add(node);
            }
            final GroundPathNavigation nav = ts.reqNavs.get(i);
            final Path path = new Path(nodes, ts.reqGoalPositions.get(i), true);
            nav.goldleaf$installPreSolvedPath(
                gameTime,
                ts.reqFromLongs.getLong(i),
                ts.reqTargetLongs.getLong(i),
                ts.reqReaches[i],
                path
            );
            ts.installedNavs.add(nav);
            installed++;
        }

        ts.reqNavs.clear();
        this.totalPasses.incrementAndGet();
        this.totalPathsPreSolved.addAndGet(installed);
        this.totalFallbackSpecial.addAndGet(fallbackSpecial);
        return installed;
    }

    /**
     * Unconditionally clears any unconsumed 1-tick pre-solved paths after
     * {@code forEachTickingEntity} completes ({@code S-002}).
     */
    public void clearTickPrecomputedSlots() {
        final ThreadScratch ts = this.threadScratch.get();
        this.clearInstalledNavs(ts);
    }

    private void clearInstalledNavs(final ThreadScratch ts) {
        final ArrayList<PathNavigation> list = ts.installedNavs;
        for (int i = 0, len = list.size(); i < len; i++) {
            list.get(i).goldleaf$clearPreSolvedPath();
        }
        list.clear();
    }

    private static void writeUniformDesc(final MemorySegment descsSeg, final long base, final byte uniformFlags4) {
        descsSeg.set(LONG_LE, base, 0L);
        descsSeg.set(LONG_LE, base + 8L, 0L);
        descsSeg.set(LONG_LE, base + 16L, 0L);
        descsSeg.set(SHORT_LE, base + 24L, (short) 0);
        descsSeg.set(SHORT_LE, base + 26L, (short) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, SectionVoxelTileArena.TILE_MODE_UNIFORM);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, uniformFlags4);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    private static void writeLiveDesc(
        final MemorySegment descsSeg,
        final long base,
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view
    ) {
        descsSeg.set(LONG_LE, base, view.payloadAddr);
        descsSeg.set(LONG_LE, base + 8L, view.paletteFlagsAddr);
        descsSeg.set(LONG_LE, base + 16L, view.dirtyEntriesAddr);
        descsSeg.set(SHORT_LE, base + 24L, (short) view.dirtySlotCap);
        descsSeg.set(SHORT_LE, base + 26L, (short) view.palLen);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) view.flatBits);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, view.tileMode);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, view.summaryMask);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, view.dirtyIsLinear);
    }

    private static void writeNibbleDescRelative(
        final MemorySegment descsSeg,
        final long base,
        final long relativeOffset,
        final byte summaryMask
    ) {
        descsSeg.set(LONG_LE, base, relativeOffset);
        descsSeg.set(LONG_LE, base + 8L, 0L);
        descsSeg.set(LONG_LE, base + 16L, 0L);
        descsSeg.set(SHORT_LE, base + 24L, (short) 0);
        descsSeg.set(SHORT_LE, base + 26L, (short) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, SectionVoxelTileArena.TILE_MODE_NIBBLE_2KIB);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, summaryMask);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    /**
     * Releases all off-heap scratch blocks across all threads on server shutdown ({@code S-002}).
     */
    public void shutdown() {
        this.enabled = false;
        final long passes = this.totalPasses.get();
        if (passes > 0L || this.totalFailedClosed.get() > 0L) {
            LOGGER.info(
                "[GoldLeafParallelPath] shutdown stats: passes={} pathsPreSolved={} fallbackSpecial={} failedClosed={}",
                passes,
                this.totalPathsPreSolved.get(),
                this.totalFallbackSpecial.get(),
                this.totalFailedClosed.get()
            );
        }
        synchronized (this.allScratches) {
            for (int i = 0, len = this.allScratches.size(); i < len; i++) {
                this.allScratches.get(i).close();
            }
            this.allScratches.clear();
        }
        this.threadScratch.remove();
    }
}
