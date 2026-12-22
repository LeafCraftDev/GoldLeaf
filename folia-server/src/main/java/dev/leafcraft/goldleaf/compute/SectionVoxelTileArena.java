package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.papermc.paper.spi.PaperVoxelArenaSpi;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathType;
import org.jspecify.annotations.Nullable;

/**
 * Persistent off-heap C11 voxel tile arena for {@code WalkNodeEvaluator} whole-A* pathfinding
 * and batched {@code K5} air/fluid/collision pre-checks ({@code goldleaf-ADR-039} Pillar 4).
 *
 * <p>Each active {@link LevelChunkSection} lazily populates a 2,048-byte (4 bits/voxel)
 * {@link NativeOffHeapAllocator.NativeBlock} ({@code GlobalSession}) tagged with
 * {@link LevelChunkSection#paper$getSectionEpoch()}. Stale tiles rebuild lazily on query;
 * total off-heap usage is hard-capped by {@code entities.voxel-arena-max-mib} via LRU eviction,
 * and every block is freed deterministically on chunk unload and server shutdown ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-039, goldleaf-ADR-008, goldleaf-ADR-028
 * @trace F-001, S-002, S-004, S-005
 */
public final class SectionVoxelTileArena implements PaperVoxelArenaSpi.Provider, AutoCloseable {

    public static final int TILE_BYTES = 2048;
    public static final int MAX_GRID_SECTIONS = 5 * 3 * 5; // 75 sections max per local A* query
    public static final int MAX_ASTAR_OUT_NODES = 512;

    public static final byte VOXEL_SOLID_FULL = 0x1;
    public static final byte VOXEL_FLUID = 0x2;
    public static final byte VOXEL_HAZARD_SPECIAL = 0x4;
    public static final byte VOXEL_NON_EMPTY_COL = 0x8;

    public static final byte TILE_SUMMARY_ALL_AIR = 0x1;
    public static final byte TILE_SUMMARY_HAS_FLUID = 0x2;
    public static final byte TILE_SUMMARY_HAS_SPECIAL = 0x4;

    public static final byte TILE_MODE_EMPTY = 0;
    public static final byte TILE_MODE_NIBBLE_2KIB = 1;
    public static final byte TILE_MODE_LIVE_FLAT_BITPACK = 2;
    public static final byte TILE_MODE_UNIFORM = 3;
    public static final byte TILE_MODE_LIVE_DELTA_ROARING = 4;
    public static final long LIVE_DESC_BYTES = 32L;

    // GlVoxelGridView C struct layout (64-bit LP64/LLP64):
    // 0: int32 origin_sec_x, 4: origin_sec_y, 8: origin_sec_z
    // 12: int32 dim_x, 16: dim_y, 20: dim_z
    // 24: ptr tile_ptrs, 32: ptr tile_summary_masks, 40: ptr live_descs -> total 48 bytes (64 B reserved)
    public static final long GRID_VIEW_BYTES = 64L;

    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final SectionVoxelTileArena GLOBAL = new SectionVoxelTileArena(false, 64);

    public static final class VoxelTileEntry {
        final NativeOffHeapAllocator.NativeBlock block;
        volatile int syncedEpoch;
        volatile byte summaryMask;
        volatile long lastAccessSeq;
        volatile boolean freed;

        VoxelTileEntry(final NativeOffHeapAllocator.NativeBlock block, final int epoch, final byte summaryMask, final long seq) {
            this.block = block;
            this.syncedEpoch = epoch;
            this.summaryMask = summaryMask;
            this.lastAccessSeq = seq;
        }

        public MemorySegment segment() {
            return this.block.segment();
        }

        public long address() {
            return this.block.segment().address();
        }

        public int syncedEpoch() {
            return this.syncedEpoch;
        }

        public byte summaryMask() {
            return this.summaryMask;
        }

        public boolean isFreed() {
            return this.freed;
        }

        synchronized void freeOnce() {
            if (!this.freed) {
                this.freed = true;
                this.block.freeNow();
            }
        }
    }

    /**
     * RAII pin scope owning every {@link GoldLeafOffHeapBlockSectionBacking#tryPinForGatherWrite()}
     * pin acquired while building a live {@code GlVoxelGridView} ({@code goldleaf-ADR-040}, {@code DSN-2},
     * {@code S-002}). Must be closed via {@code try-with-resources} immediately after the C11 call returns.
     */
    public static final class LiveGridPinScope implements AutoCloseable {
        private final @Nullable MemorySegment gridView;
        private final @Nullable List<GoldLeafOffHeapBlockSectionBacking> pinnedBackings;
        private boolean closed;

        LiveGridPinScope(
            final @Nullable MemorySegment gridView,
            final @Nullable List<GoldLeafOffHeapBlockSectionBacking> pinnedBackings
        ) {
            this.gridView = gridView;
            this.pinnedBackings = pinnedBackings;
        }

        public @Nullable MemorySegment gridView() {
            return this.gridView;
        }

        public int pinnedCount() {
            return this.pinnedBackings == null ? 0 : this.pinnedBackings.size();
        }

        @Override
        public void close() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            if (this.pinnedBackings != null) {
                for (int i = this.pinnedBackings.size() - 1; i >= 0; i--) {
                    this.pinnedBackings.get(i).releaseGatherWritePin();
                }
            }
        }
    }

    private static final class ThreadScratch implements AutoCloseable {
        final NativeOffHeapAllocator.NativeBlock gridViewBlock;
        final NativeOffHeapAllocator.NativeBlock ptrsBlock;
        final NativeOffHeapAllocator.NativeBlock masksBlock;
        final NativeOffHeapAllocator.NativeBlock liveDescsBlock;
        final NativeOffHeapAllocator.NativeBlock outXyzBlock;
        final NativeOffHeapAllocator.NativeBlock outLenBlock;
        final byte[] stage2048 = new byte[TILE_BYTES];
        final Reference2ByteOpenHashMap<BlockState> stateClassCache = new Reference2ByteOpenHashMap<>(64);
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView liveViewTmp =
            new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView();
        boolean closed;

        ThreadScratch() {
            this.gridViewBlock = NativeOffHeapAllocator.allocateZeroed(GRID_VIEW_BYTES, 64L, true);
            this.ptrsBlock = NativeOffHeapAllocator.allocateZeroed((long) MAX_GRID_SECTIONS * 8L, 64L, true);
            this.masksBlock = NativeOffHeapAllocator.allocateZeroed(MAX_GRID_SECTIONS, 64L, true);
            this.liveDescsBlock = NativeOffHeapAllocator.allocateZeroed((long) MAX_GRID_SECTIONS * LIVE_DESC_BYTES, 64L, true);
            this.outXyzBlock = NativeOffHeapAllocator.allocateZeroed((long) MAX_ASTAR_OUT_NODES * 12L, 64L, true);
            this.outLenBlock = NativeOffHeapAllocator.allocateZeroed(64L, 64L, true);
        }

        @Override
        public synchronized void close() {
            if (!this.closed) {
                this.closed = true;
                this.gridViewBlock.freeNow();
                this.ptrsBlock.freeNow();
                this.masksBlock.freeNow();
                this.liveDescsBlock.freeNow();
                this.outXyzBlock.freeNow();
                this.outLenBlock.freeNow();
            }
        }
    }

    private volatile boolean enabled;
    private volatile int maxTiles;

    private final ConcurrentHashMap<Object, ConcurrentHashMap<Long, VoxelTileEntry>> worldTiles = new ConcurrentHashMap<>();
    private final AtomicInteger liveTiles = new AtomicInteger();
    private final AtomicLong accessSeq = new AtomicLong();
    private final AtomicLong tileBuilds = new AtomicLong();
    private final AtomicLong tileHits = new AtomicLong();
    private final AtomicLong tileEvictions = new AtomicLong();
    private final AtomicLong astarHits = new AtomicLong();
    private final AtomicLong astarFallbacks = new AtomicLong();
    private final AtomicLong liveFlatSlabReads = new AtomicLong();
    private final AtomicLong liveDeltaRoaringReads = new AtomicLong();
    private final AtomicLong liveUniformReads = new AtomicLong();

    private final List<ThreadScratch> allScratches = new ArrayList<>();
    private final ThreadLocal<ThreadScratch> threadScratch = ThreadLocal.withInitial(() -> {
        final ThreadScratch ts = new ThreadScratch();
        synchronized (this.allScratches) {
            this.allScratches.add(ts);
        }
        return ts;
    });

    public SectionVoxelTileArena(final boolean enabled, final int maxMiB) {
        this.reconfigure(enabled, maxMiB);
    }

    public static SectionVoxelTileArena global() {
        return GLOBAL;
    }

    public void reconfigure(final boolean enabled, final int maxMiB) {
        this.enabled = enabled;
        final int clampedMiB = Math.max(8, Math.min(512, maxMiB));
        this.maxTiles = (int) (((long) clampedMiB * 1024L * 1024L) / TILE_BYTES);
        if (!enabled) {
            this.clearAllTiles();
        } else {
            this.enforceCap();
        }
    }

    public void setMaxTilesForTesting(final int maxTiles) {
        this.maxTiles = Math.max(1, maxTiles);
        this.enforceCap();
    }

    @Override
    public boolean isEnabled() {
        return this.enabled;
    }

    public int liveTileCount() {
        return this.liveTiles.get();
    }

    public long liveOffHeapBytes() {
        return (long) this.liveTiles.get() * TILE_BYTES;
    }

    public long tileBuilds() {
        return this.tileBuilds.get();
    }

    public long tileHits() {
        return this.tileHits.get();
    }

    public long tileEvictions() {
        return this.tileEvictions.get();
    }

    public long astarHits() {
        return this.astarHits.get();
    }

    public long astarFallbacks() {
        return this.astarFallbacks.get();
    }

    public long liveFlatSlabReads() {
        return this.liveFlatSlabReads.get();
    }

    public long liveDeltaRoaringReads() {
        return this.liveDeltaRoaringReads.get();
    }

    public long liveUniformReads() {
        return this.liveUniformReads.get();
    }

    private static final Object CLASS_LUT_LOCK = new Object();
    private static volatile boolean blockTagsBoundSnapshot;
    private static volatile byte[] blockStateClassLut = new byte[0];

    /**
     * Clears the cached {@link #classifyBlockState(BlockState)} lookup table (e.g. on datapack
     * tag reload, {@code S-004}).
     */
    public static void clearBlockStateClassCache() {
        synchronized (CLASS_LUT_LOCK) {
            blockStateClassLut = new byte[0];
            blockTagsBoundSnapshot = false;
        }
    }

    /**
     * Classifies a single {@link BlockState} into its 4-bit voxel nibble.
     * Any door, fence, slab, stair, hazard, fluid, or non-full collision block sets
     * {@link #VOXEL_HAZARD_SPECIAL} or {@link #VOXEL_FLUID} so C11 fails closed to vanilla Java.
     *
     * <p>Uses a bounds-checked copy-on-grow {@code volatile byte[]} LUT indexed by
     * {@link Block#getId(BlockState)} once block tags are bound, eliminating repeated
     * {@link BlockTags} hash-set lookups on {@code putDirty()} hot paths ({@code S-004}).</p>
     */
    public static byte classifyBlockState(final BlockState state) {
        if (state == null || state.isAir()) {
            return 0;
        }
        if (!blockTagsBoundSnapshot) {
            if (!Blocks.OAK_DOOR.defaultBlockState().is(BlockTags.DOORS)) {
                return classifyBlockStateUncached(state);
            }
            synchronized (CLASS_LUT_LOCK) {
                if (!blockTagsBoundSnapshot) {
                    blockStateClassLut = new byte[0];
                    blockTagsBoundSnapshot = true;
                }
            }
        }
        final int id = Block.getId(state);
        if (id < 0) {
            return classifyBlockStateUncached(state);
        }
        byte[] lut = blockStateClassLut;
        if (id < lut.length) {
            final byte cached = lut[id];
            if (cached >= 0) {
                return cached;
            }
            final byte computed = classifyBlockStateUncached(state);
            lut[id] = computed;
            return computed;
        }
        final byte computed = classifyBlockStateUncached(state);
        synchronized (CLASS_LUT_LOCK) {
            lut = blockStateClassLut;
            if (id >= lut.length) {
                final int regSize = Math.max(id + 1, Block.BLOCK_STATE_REGISTRY.size());
                final int nextLen = Math.max(regSize, lut.length + 1024);
                final byte[] next = new byte[nextLen];
                Arrays.fill(next, (byte) -1);
                if (lut.length > 0) {
                    System.arraycopy(lut, 0, next, 0, lut.length);
                }
                next[id] = computed;
                blockStateClassLut = next;
            } else {
                lut[id] = computed;
            }
        }
        return computed;
    }

    /**
     * Uncached reference classifier for {@link #classifyBlockState(BlockState)}.
     */
    public static byte classifyBlockStateUncached(final BlockState state) {
        if (state == null || state.isAir()) {
            return 0;
        }
        final FluidState fluid = state.getFluidState();
        final boolean hasFluid = !fluid.isEmpty();
        if (hasFluid && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
            return VOXEL_FLUID;
        }
        if (state.is(Blocks.MAGMA_BLOCK)
            || state.is(Blocks.CACTUS)
            || state.is(Blocks.SWEET_BERRY_BUSH)
            || state.is(Blocks.POWDER_SNOW)
            || state.is(Blocks.SOUL_SAND)
            || state.is(Blocks.HONEY_BLOCK)
            || state.is(Blocks.SLIME_BLOCK)
            || state.is(Blocks.ICE)
            || state.is(Blocks.PACKED_ICE)
            || state.is(Blocks.BLUE_ICE)
            || state.is(Blocks.FROSTED_ICE)
            || state.is(Blocks.COBWEB)
            || state.is(Blocks.WITHER_ROSE)
            || state.is(Blocks.POINTED_DRIPSTONE)
            || state.is(BlockTags.FIRE)
            || state.is(BlockTags.CAMPFIRES)
            || state.is(BlockTags.DOORS)
            || state.is(BlockTags.TRAPDOORS)
            || state.is(BlockTags.FENCES)
            || state.is(BlockTags.FENCE_GATES)
            || state.is(BlockTags.WALLS)
            || state.is(BlockTags.SLABS)
            || state.is(BlockTags.STAIRS)
            || state.is(BlockTags.LEAVES)
            || state.is(BlockTags.CLIMBABLE)) {
            return (byte) (VOXEL_HAZARD_SPECIAL | VOXEL_NON_EMPTY_COL | (hasFluid ? VOXEL_FLUID : 0));
        }
        if (!hasFluid && state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return (byte) (VOXEL_SOLID_FULL | VOXEL_NON_EMPTY_COL);
        }
        if (state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
            // Non-solid plants/torches/buttons/tripwires: mark special so WalkNodeEvaluator malus rules apply verbatim
            return (byte) (VOXEL_HAZARD_SPECIAL | (hasFluid ? VOXEL_FLUID : 0));
        }
        return (byte) (VOXEL_HAZARD_SPECIAL | VOXEL_NON_EMPTY_COL | (hasFluid ? VOXEL_FLUID : 0));
    }

    /**
     * Returns an up-to-date off-heap tile for {@code (worldKey, chunkX, sectionY, chunkZ)},
     * lazily building or rebuilding whenever {@code section.paper$getSectionEpoch()} advances.
     */
    public @Nullable VoxelTileEntry getOrSyncTile(
        final Object worldKey,
        final int chunkX,
        final int sectionY,
        final int chunkZ,
        final LevelChunkSection section
    ) {
        if (!this.enabled || worldKey == null || section == null) {
            return null;
        }
        final int currentEpoch = section.paper$getSectionEpoch();
        final long key = SectionPos.asLong(chunkX, sectionY, chunkZ);
        final ConcurrentHashMap<Long, VoxelTileEntry> map =
            this.worldTiles.computeIfAbsent(worldKey, ignored -> new ConcurrentHashMap<>());
        final long seq = this.accessSeq.incrementAndGet();

        final VoxelTileEntry existing = map.get(key);
        if (existing != null && !existing.isFreed() && existing.syncedEpoch == currentEpoch) {
            existing.lastAccessSeq = seq;
            this.tileHits.incrementAndGet();
            return existing;
        }

        final ThreadScratch ts = this.threadScratch.get();
        final byte summary = encodeSectionIntoBytes(section, ts.stage2048, ts.stateClassCache);

        if (existing != null && !existing.isFreed()) {
            synchronized (existing) {
                if (!existing.isFreed()) {
                    MemorySegment.copy(ts.stage2048, 0, existing.block.segment(), ValueLayout.JAVA_BYTE, 0L, TILE_BYTES);
                    existing.summaryMask = summary;
                    existing.syncedEpoch = currentEpoch;
                    existing.lastAccessSeq = seq;
                    this.tileBuilds.incrementAndGet();
                    return existing;
                }
            }
        }

        // Allocate new tile and enforce LRU cap
        this.enforceCap();
        final NativeOffHeapAllocator.NativeBlock block = NativeOffHeapAllocator.allocateZeroed(TILE_BYTES, 64L, true);
        MemorySegment.copy(ts.stage2048, 0, block.segment(), ValueLayout.JAVA_BYTE, 0L, TILE_BYTES);
        final VoxelTileEntry created = new VoxelTileEntry(block, currentEpoch, summary, seq);
        final VoxelTileEntry prev = map.put(key, created);
        if (prev != null) {
            prev.freeOnce();
        } else {
            this.liveTiles.incrementAndGet();
        }
        this.tileBuilds.incrementAndGet();
        this.enforceCap();
        return created;
    }

    static byte encodeSectionIntoBytes(
        final LevelChunkSection section,
        final byte[] out2048,
        final Reference2ByteOpenHashMap<BlockState> cache
    ) {
        if (section.hasOnlyAir()) {
            java.util.Arrays.fill(out2048, (byte) 0);
            return TILE_SUMMARY_ALL_AIR;
        }
        cache.clear();
        cache.defaultReturnValue((byte) -1);
        boolean anyNonAir = false;
        boolean anyFluid = false;
        boolean anySpecial = false;

        int byteIdx = 0;
        for (int y = 0; y < 16; y++) {
            final int yBase = y << 8;
            for (int z = 0; z < 16; z++) {
                final int yzBase = yBase | (z << 4);
                for (int x = 0; x < 16; x += 2) {
                    final BlockState s0 = section.paper$getBlockStateByIndex(yzBase | x);
                    byte n0 = cache.getByte(s0);
                    if (n0 == -1) {
                        n0 = classifyBlockState(s0);
                        cache.put(s0, n0);
                    }
                    final BlockState s1 = section.paper$getBlockStateByIndex(yzBase | (x + 1));
                    byte n1 = cache.getByte(s1);
                    if (n1 == -1) {
                        n1 = classifyBlockState(s1);
                        cache.put(s1, n1);
                    }
                    final int combined = (n0 & 0x0F) | ((n1 & 0x0F) << 4);
                    out2048[byteIdx++] = (byte) combined;
                    if (combined != 0) {
                        anyNonAir = true;
                        final int orBits = n0 | n1;
                        if ((orBits & VOXEL_FLUID) != 0) {
                            anyFluid = true;
                        }
                        if ((orBits & VOXEL_HAZARD_SPECIAL) != 0) {
                            anySpecial = true;
                        }
                    }
                }
            }
        }
        byte mask = 0;
        if (!anyNonAir) {
            mask |= TILE_SUMMARY_ALL_AIR;
        }
        if (anyFluid) {
            mask |= TILE_SUMMARY_HAS_FLUID;
        }
        if (anySpecial) {
            mask |= TILE_SUMMARY_HAS_SPECIAL;
        }
        return mask;
    }

    private void enforceCap() {
        final int cap = this.maxTiles;
        while (this.liveTiles.get() > cap) {
            Object oldestWorld = null;
            long oldestKey = 0L;
            long oldestSeq = Long.MAX_VALUE;
            for (final Map.Entry<Object, ConcurrentHashMap<Long, VoxelTileEntry>> we : this.worldTiles.entrySet()) {
                for (final Map.Entry<Long, VoxelTileEntry> te : we.getValue().entrySet()) {
                    final long s = te.getValue().lastAccessSeq;
                    if (s < oldestSeq) {
                        oldestSeq = s;
                        oldestWorld = we.getKey();
                        oldestKey = te.getKey();
                    }
                }
            }
            if (oldestWorld == null) {
                break;
            }
            final ConcurrentHashMap<Long, VoxelTileEntry> map = this.worldTiles.get(oldestWorld);
            if (map == null) {
                break;
            }
            final VoxelTileEntry removed = map.remove(oldestKey);
            if (removed != null) {
                removed.freeOnce();
                this.liveTiles.decrementAndGet();
                this.tileEvictions.incrementAndGet();
            } else {
                break;
            }
        }
    }

    public int evictChunkTiles(final Object worldKey, final int chunkX, final int chunkZ, final int minSectionY, final int maxSectionY) {
        final ConcurrentHashMap<Long, VoxelTileEntry> map = this.worldTiles.get(worldKey);
        if (map == null || map.isEmpty()) {
            return 0;
        }
        int freed = 0;
        for (int sy = minSectionY; sy <= maxSectionY; sy++) {
            final VoxelTileEntry removed = map.remove(SectionPos.asLong(chunkX, sy, chunkZ));
            if (removed != null) {
                removed.freeOnce();
                this.liveTiles.decrementAndGet();
                freed++;
            }
        }
        return freed;
    }

    @Override
    public void onChunkUnloaded(final ServerLevel world, final LevelChunk chunk) {
        if (world == null || chunk == null) {
            return;
        }
        this.evictChunkTiles(world, chunk.locX, chunk.locZ, chunk.getMinSectionY(), chunk.getMaxSectionY());
    }

    /**
     * Populates a thread-local {@code GlVoxelGridView} covering {@code [originSecX..originSecX+dimX-1]}
     * x {@code [originSecY..originSecY+dimY-1]} x {@code [originSecZ..originSecZ+dimZ-1]} and invokes
     * {@link GoldLeafNativeBridge#voxelAStarWalk}.
     */
    public int runNativeAStarOnGrid(
        final int originSecX, final int originSecY, final int originSecZ,
        final int dimX, final int dimY, final int dimZ,
        final @Nullable VoxelTileEntry[] tiles,
        final int startX, final int startY, final int startZ,
        final int goalX, final int goalY, final int goalZ,
        final float mobWidth, final float mobHeight, final int maxFall,
        final int maxNodes, final int reachDist,
        final int[] outXyzDest, final int[] outLenDest
    ) {
        final int totalSecs = dimX * dimY * dimZ;
        if (totalSecs <= 0 || totalSecs > MAX_GRID_SECTIONS || tiles == null || tiles.length < totalSecs) {
            return GoldLeafNativeBridge.GL_ASTAR_FALLBACK_BOUNDS;
        }
        final ThreadScratch ts = this.threadScratch.get();
        final MemorySegment ptrsSeg = ts.ptrsBlock.segment();
        final MemorySegment masksSeg = ts.masksBlock.segment();
        for (int i = 0; i < totalSecs; i++) {
            final VoxelTileEntry te = tiles[i];
            if (te == null || te.isFreed()) {
                ptrsSeg.set(LONG_LE, (long) i * 8L, 0L);
                masksSeg.set(ValueLayout.JAVA_BYTE, i, (byte) 0);
            } else {
                ptrsSeg.set(LONG_LE, (long) i * 8L, te.address());
                masksSeg.set(ValueLayout.JAVA_BYTE, i, te.summaryMask);
            }
        }
        final MemorySegment gv = ts.gridViewBlock.segment();
        gv.set(INT_LE, 0L, originSecX);
        gv.set(INT_LE, 4L, originSecY);
        gv.set(INT_LE, 8L, originSecZ);
        gv.set(INT_LE, 12L, dimX);
        gv.set(INT_LE, 16L, dimY);
        gv.set(INT_LE, 20L, dimZ);
        gv.set(LONG_LE, 24L, ptrsSeg.address());
        gv.set(LONG_LE, 32L, masksSeg.address());
        gv.set(LONG_LE, 40L, 0L);

        final int maxOut = Math.min(MAX_ASTAR_OUT_NODES, outXyzDest.length / 3);
        final NativeComputeRing ring = NativeComputeRing.forCurrentThread();
        int rc = ring.enqueueSingleVoxelAStar(
            40L,
            gv,
            startX, startY, startZ,
            goalX, goalY, goalZ,
            mobWidth, mobHeight, maxFall,
            maxNodes, reachDist,
            ts.outXyzBlock.segment(), maxOut, ts.outLenBlock.segment()
        ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
        if (rc < 0) {
            rc = GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL;
        }
        final int len = ts.outLenBlock.segment().get(INT_LE, 0L);
        outLenDest[0] = len;
        if (rc == GoldLeafNativeBridge.GL_ASTAR_OK && len > 0 && len <= maxOut) {
            MemorySegment.copy(ts.outXyzBlock.segment(), INT_LE, 0L, outXyzDest, 0, len * 3);
            this.astarHits.incrementAndGet();
        } else {
            this.astarFallbacks.incrementAndGet();
        }
        return rc;
    }

    /**
     * Populates the thread-local {@code GlVoxelGridView} for batched {@code K5} pre-pass evaluation
     * inside {@link EntityComputeSlab#evalCpu}.
     */
    public @Nullable MemorySegment buildLocalK5Grid(
        final int originSecX, final int originSecY, final int originSecZ,
        final int dimX, final int dimY, final int dimZ,
        final @Nullable VoxelTileEntry[] tiles
    ) {
        final int totalSecs = dimX * dimY * dimZ;
        if (!this.enabled || totalSecs <= 0 || totalSecs > MAX_GRID_SECTIONS || tiles == null || tiles.length < totalSecs) {
            return null;
        }
        final ThreadScratch ts = this.threadScratch.get();
        final MemorySegment ptrsSeg = ts.ptrsBlock.segment();
        final MemorySegment masksSeg = ts.masksBlock.segment();
        for (int i = 0; i < totalSecs; i++) {
            final VoxelTileEntry te = tiles[i];
            if (te == null || te.isFreed()) {
                ptrsSeg.set(LONG_LE, (long) i * 8L, 0L);
                masksSeg.set(ValueLayout.JAVA_BYTE, i, (byte) 0);
            } else {
                ptrsSeg.set(LONG_LE, (long) i * 8L, te.address());
                masksSeg.set(ValueLayout.JAVA_BYTE, i, te.summaryMask);
            }
        }
        final MemorySegment gv = ts.gridViewBlock.segment();
        gv.set(INT_LE, 0L, originSecX);
        gv.set(INT_LE, 4L, originSecY);
        gv.set(INT_LE, 8L, originSecZ);
        gv.set(INT_LE, 12L, dimX);
        gv.set(INT_LE, 16L, dimY);
        gv.set(INT_LE, 20L, dimZ);
        gv.set(LONG_LE, 24L, ptrsSeg.address());
        gv.set(LONG_LE, 32L, masksSeg.address());
        gv.set(LONG_LE, 40L, 0L);
        return gv;
    }

    private static void writeEmptyLiveDesc(final MemorySegment liveDescsSeg, final int idx) {
        final long base = (long) idx * LIVE_DESC_BYTES;
        liveDescsSeg.set(LONG_LE, base, 0L);
        liveDescsSeg.set(LONG_LE, base + 8L, 0L);
        liveDescsSeg.set(LONG_LE, base + 16L, 0L);
        liveDescsSeg.set(SHORT_LE, base + 24L, (short) 0);
        liveDescsSeg.set(SHORT_LE, base + 26L, (short) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, TILE_MODE_EMPTY);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, (byte) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    private static void writeUniformLiveDesc(final MemorySegment liveDescsSeg, final int idx, final byte uniformFlags4) {
        final long base = (long) idx * LIVE_DESC_BYTES;
        liveDescsSeg.set(LONG_LE, base, 0L);
        liveDescsSeg.set(LONG_LE, base + 8L, 0L);
        liveDescsSeg.set(LONG_LE, base + 16L, 0L);
        liveDescsSeg.set(SHORT_LE, base + 24L, (short) 0);
        liveDescsSeg.set(SHORT_LE, base + 26L, (short) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, TILE_MODE_UNIFORM);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, uniformFlags4);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    private static void writeLiveFlatDesc(
        final MemorySegment liveDescsSeg,
        final int idx,
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view
    ) {
        final long base = (long) idx * LIVE_DESC_BYTES;
        liveDescsSeg.set(LONG_LE, base, view.payloadAddr);
        liveDescsSeg.set(LONG_LE, base + 8L, view.paletteFlagsAddr);
        liveDescsSeg.set(LONG_LE, base + 16L, view.dirtyEntriesAddr);
        liveDescsSeg.set(SHORT_LE, base + 24L, (short) view.dirtySlotCap);
        liveDescsSeg.set(SHORT_LE, base + 26L, (short) view.palLen);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) view.flatBits);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, view.tileMode);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, view.summaryMask);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, view.dirtyIsLinear);
    }

    private static void writeShadowTileDesc(final MemorySegment liveDescsSeg, final int idx) {
        final long base = (long) idx * LIVE_DESC_BYTES;
        liveDescsSeg.set(LONG_LE, base, 0L);
        liveDescsSeg.set(LONG_LE, base + 8L, 0L);
        liveDescsSeg.set(LONG_LE, base + 16L, 0L);
        liveDescsSeg.set(SHORT_LE, base + 24L, (short) 0);
        liveDescsSeg.set(SHORT_LE, base + 26L, (short) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, TILE_MODE_NIBBLE_2KIB);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, (byte) 0);
        liveDescsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    private boolean bindChunkSectionToLiveGrid(
        final @Nullable Object worldKey,
        final ChunkAccess chunk,
        final int cx,
        final int secY,
        final int cz,
        final int secIdx,
        final int gridIdx,
        final ThreadScratch ts,
        final List<GoldLeafOffHeapBlockSectionBacking> pinnedOut
    ) {
        final MemorySegment liveDescsSeg = ts.liveDescsBlock.segment();
        final MemorySegment ptrsSeg = ts.ptrsBlock.segment();
        final MemorySegment masksSeg = ts.masksBlock.segment();
        if (secIdx < 0 || secIdx >= chunk.paper$getSectionCountRaw()) {
            writeEmptyLiveDesc(liveDescsSeg, gridIdx);
            ptrsSeg.set(LONG_LE, (long) gridIdx * 8L, 0L);
            masksSeg.set(ValueLayout.JAVA_BYTE, gridIdx, (byte) 0);
            return false;
        }
        // 1. Empty air section -> zero LevelChunkSection materialization, zero shadow tile
        if (chunk.paper$isSectionEmpty(secIdx)) {
            writeUniformLiveDesc(liveDescsSeg, gridIdx, (byte) 0);
            ptrsSeg.set(LONG_LE, (long) gridIdx * 8L, 0L);
            masksSeg.set(ValueLayout.JAVA_BYTE, gridIdx, TILE_SUMMARY_ALL_AIR);
            this.liveUniformReads.incrementAndGet();
            return true;
        }
        // 2. Direct live off-heap `.lca` slab (FLAT_BITPACK, DELTA_ROARING, or collapsed UNIFORM) -> RAII pin with zero shadow tile
        final ColdSectionBackingSpi<BlockState> directSpi = chunk.paper$getDirectBacking(secIdx);
        if (directSpi instanceof GoldLeafOffHeapBlockSectionBacking offHeap
            && offHeap.tryPinForNativeRead(ts.liveViewTmp)) {
            pinnedOut.add(offHeap);
            writeLiveFlatDesc(liveDescsSeg, gridIdx, ts.liveViewTmp);
            ptrsSeg.set(LONG_LE, (long) gridIdx * 8L, 0L);
            masksSeg.set(ValueLayout.JAVA_BYTE, gridIdx, ts.liveViewTmp.summaryMask);
            if (ts.liveViewTmp.tileMode == TILE_MODE_LIVE_DELTA_ROARING) {
                this.liveDeltaRoaringReads.incrementAndGet();
            } else if (ts.liveViewTmp.tileMode == TILE_MODE_UNIFORM) {
                this.liveUniformReads.incrementAndGet();
            } else {
                this.liveFlatSlabReads.incrementAndGet();
            }
            return true;
        }
        // 3. Non-air uniform section -> zero shadow tile & zero section materialization
        final BlockState uniformState = chunk.paper$getUniformState(secIdx);
        if (uniformState != null) {
            final byte flags = classifyBlockState(uniformState);
            writeUniformLiveDesc(liveDescsSeg, gridIdx, flags);
            ptrsSeg.set(LONG_LE, (long) gridIdx * 8L, 0L);
            masksSeg.set(ValueLayout.JAVA_BYTE, gridIdx, (byte) 0);
            this.liveUniformReads.incrementAndGet();
            return true;
        }
        // 4. Fallback for Delta-Roaring or vanilla SimpleBitStorage -> 2 KiB shadow tile
        final LevelChunkSection matSec = chunk.paper$getSectionIfMaterialized(secIdx);
        final LevelChunkSection section = matSec != null ? matSec : chunk.getSection(secIdx);
        final VoxelTileEntry entry = worldKey != null ? this.getOrSyncTile(worldKey, cx, secY, cz, section) : null;
        if (entry == null) {
            writeEmptyLiveDesc(liveDescsSeg, gridIdx);
            ptrsSeg.set(LONG_LE, (long) gridIdx * 8L, 0L);
            masksSeg.set(ValueLayout.JAVA_BYTE, gridIdx, (byte) 0);
            return false;
        }
        writeShadowTileDesc(liveDescsSeg, gridIdx);
        ptrsSeg.set(LONG_LE, (long) gridIdx * 8L, entry.address());
        masksSeg.set(ValueLayout.JAVA_BYTE, gridIdx, entry.summaryMask);
        return true;
    }

    /**
     * Opens a live-pinned 5x3x5 {@code GlVoxelGridView} around {@code (centerSecX, centerSecY, centerSecZ)}
     * reading directly from {@link ChunkAccess#paper$getDirectBacking(int)} /
     * {@link ChunkAccess#paper$getUniformState(int)} without materializing {@link LevelChunkSection}s
     * or allocating duplicate 2 KiB shadow tiles ({@code goldleaf-ADR-040}, {@code DSN-2}, {@code S-002}).
     */
    public LiveGridPinScope openCenteredK5Grid(
        final ServerLevel level,
        final int centerSecX,
        final int centerSecY,
        final int centerSecZ
    ) {
        if (!this.enabled || level == null) {
            return new LiveGridPinScope(null, null);
        }
        return openLiveGridOnSparseChunks(
            level,
            (cx, cz) -> level.getChunkSource().getChunkAtIfLoadedImmediately(cx, cz),
            centerSecX - 2,
            centerSecY - 1,
            centerSecZ - 2,
            5, 3, 5
        );
    }

    /**
     * Opens a live-pinned {@code GlVoxelGridView} over arbitrary sparse {@link ChunkAccess} lookup
     * (used by {@link #openCenteredK5Grid} and unit parity tests).
     */
    public LiveGridPinScope openLiveGridOnSparseChunks(
        final @Nullable Object worldKey,
        final java.util.function.BiFunction<Integer, Integer, @Nullable ChunkAccess> chunkLookup,
        final int originX,
        final int originY,
        final int originZ,
        final int dimX,
        final int dimY,
        final int dimZ
    ) {
        final int totalSecs = dimX * dimY * dimZ;
        if (!this.enabled || chunkLookup == null || totalSecs <= 0 || totalSecs > MAX_GRID_SECTIONS) {
            return new LiveGridPinScope(null, null);
        }
        final int strideY = dimX * dimZ;
        final ThreadScratch ts = this.threadScratch.get();
        final MemorySegment liveDescsSeg = ts.liveDescsBlock.segment();
        final MemorySegment ptrsSeg = ts.ptrsBlock.segment();
        final MemorySegment masksSeg = ts.masksBlock.segment();
        final List<GoldLeafOffHeapBlockSectionBacking> pinned = new ArrayList<>(16);
        int populated = 0;
        boolean success = false;
        try {
            for (int i = 0; i < totalSecs; i++) {
                writeEmptyLiveDesc(liveDescsSeg, i);
                ptrsSeg.set(LONG_LE, (long) i * 8L, 0L);
                masksSeg.set(ValueLayout.JAVA_BYTE, i, (byte) 0);
            }
            for (int sz = 0; sz < dimZ; sz++) {
                final int cz = originZ + sz;
                for (int sx = 0; sx < dimX; sx++) {
                    final int cx = originX + sx;
                    final ChunkAccess chunk = chunkLookup.apply(cx, cz);
                    if (chunk == null) {
                        continue;
                    }
                    for (int sy = 0; sy < dimY; sy++) {
                        final int secY = originY + sy;
                        final int secIdx = chunk.getSectionIndexFromSectionY(secY);
                        final int gridIdx = sy * strideY + sz * dimX + sx;
                        if (bindChunkSectionToLiveGrid(worldKey, chunk, cx, secY, cz, secIdx, gridIdx, ts, pinned)) {
                            populated++;
                        }
                    }
                }
            }
            if (populated == 0) {
                return new LiveGridPinScope(null, null);
            }
            final MemorySegment gv = ts.gridViewBlock.segment();
            gv.set(INT_LE, 0L, originX);
            gv.set(INT_LE, 4L, originY);
            gv.set(INT_LE, 8L, originZ);
            gv.set(INT_LE, 12L, dimX);
            gv.set(INT_LE, 16L, dimY);
            gv.set(INT_LE, 20L, dimZ);
            gv.set(LONG_LE, 24L, ptrsSeg.address());
            gv.set(LONG_LE, 32L, masksSeg.address());
            gv.set(LONG_LE, 40L, liveDescsSeg.address());
            success = true;
            return new LiveGridPinScope(gv, pinned);
        } finally {
            if (!success) {
                for (int i = pinned.size() - 1; i >= 0; i--) {
                    pinned.get(i).releaseGatherWritePin();
                }
            }
        }
    }

    /**
     * Runs {@link GoldLeafNativeBridge#voxelAStarWalk} directly against sparse {@link ChunkAccess}
     * slices using RAII-pinned live {@code FLAT_BITPACK} and {@code UNIFORM} descriptors with zero
     * {@link LevelChunkSection} materialization ({@code goldleaf-ADR-040}, {@code DSN-2}, {@code S-002}).
     */
    public int runNativeAStarOnSparseChunks(
        final @Nullable Object worldKey,
        final java.util.function.BiFunction<Integer, Integer, @Nullable ChunkAccess> chunkLookup,
        final int originSecX, final int originSecY, final int originSecZ,
        final int dimX, final int dimY, final int dimZ,
        final int startX, final int startY, final int startZ,
        final int goalX, final int goalY, final int goalZ,
        final float mobWidth, final float mobHeight, final int maxFall,
        final int maxNodes, final int reachDist,
        final int[] outXyzDest, final int[] outLenDest
    ) {
        final int totalSecs = dimX * dimY * dimZ;
        if (!this.enabled || totalSecs <= 0 || totalSecs > MAX_GRID_SECTIONS || chunkLookup == null) {
            return GoldLeafNativeBridge.GL_ASTAR_FALLBACK_BOUNDS;
        }
        final ThreadScratch ts = this.threadScratch.get();
        final List<GoldLeafOffHeapBlockSectionBacking> pinned = new ArrayList<>(Math.min(totalSecs, 16));
        final int strideY = dimX * dimZ;
        try {
            for (int sz = 0; sz < dimZ; sz++) {
                final int cz = originSecZ + sz;
                for (int sx = 0; sx < dimX; sx++) {
                    final int cx = originSecX + sx;
                    final ChunkAccess chunk = chunkLookup.apply(cx, cz);
                    if (chunk == null) {
                        this.astarFallbacks.incrementAndGet();
                        return GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL;
                    }
                    for (int sy = 0; sy < dimY; sy++) {
                        final int secY = originSecY + sy;
                        final int secIdx = chunk.getSectionIndexFromSectionY(secY);
                        final int gridIdx = sy * strideY + sz * dimX + sx;
                        if (!bindChunkSectionToLiveGrid(worldKey, chunk, cx, secY, cz, secIdx, gridIdx, ts, pinned)) {
                            this.astarFallbacks.incrementAndGet();
                            return GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL;
                        }
                    }
                }
            }
            final MemorySegment gv = ts.gridViewBlock.segment();
            gv.set(INT_LE, 0L, originSecX);
            gv.set(INT_LE, 4L, originSecY);
            gv.set(INT_LE, 8L, originSecZ);
            gv.set(INT_LE, 12L, dimX);
            gv.set(INT_LE, 16L, dimY);
            gv.set(INT_LE, 20L, dimZ);
            gv.set(LONG_LE, 24L, ts.ptrsBlock.segment().address());
            gv.set(LONG_LE, 32L, ts.masksBlock.segment().address());
            gv.set(LONG_LE, 40L, ts.liveDescsBlock.segment().address());

            final int maxOut = Math.min(MAX_ASTAR_OUT_NODES, outXyzDest.length / 3);
            final NativeComputeRing ring = NativeComputeRing.forCurrentThread();
            int rc = ring.enqueueSingleVoxelAStar(
                41L,
                gv,
                startX, startY, startZ,
                goalX, goalY, goalZ,
                mobWidth, mobHeight, maxFall,
                maxNodes, reachDist,
                ts.outXyzBlock.segment(), maxOut, ts.outLenBlock.segment()
            ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
            if (rc < 0) {
                rc = GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL;
            }
            final int len = ts.outLenBlock.segment().get(INT_LE, 0L);
            outLenDest[0] = len;
            if (rc == GoldLeafNativeBridge.GL_ASTAR_OK && len > 0 && len <= maxOut) {
                MemorySegment.copy(ts.outXyzBlock.segment(), INT_LE, 0L, outXyzDest, 0, len * 3);
                this.astarHits.incrementAndGet();
            } else {
                this.astarFallbacks.incrementAndGet();
            }
            return rc;
        } finally {
            for (int i = pinned.size() - 1; i >= 0; i--) {
                pinned.get(i).releaseGatherWritePin();
            }
        }
    }

    /**
     * Builds a compact 5x3x5 local {@code GlVoxelGridView} centered around
     * {@code (centerSecX, centerSecY, centerSecZ)} (legacy 2 KiB shadow-tile entrypoint).
     */
    public @Nullable MemorySegment buildCenteredK5Grid(
        final ServerLevel level,
        final int centerSecX,
        final int centerSecY,
        final int centerSecZ
    ) {
        if (!this.enabled || level == null) {
            return null;
        }
        final int dimX = 5;
        final int dimY = 3;
        final int dimZ = 5;
        final int originX = centerSecX - 2;
        final int originY = centerSecY - 1;
        final int originZ = centerSecZ - 2;
        final VoxelTileEntry[] tiles = new VoxelTileEntry[dimX * dimY * dimZ];
        final int strideY = dimX * dimZ;
        int populated = 0;
        for (int sz = 0; sz < dimZ; sz++) {
            final int cz = originZ + sz;
            for (int sx = 0; sx < dimX; sx++) {
                final int cx = originX + sx;
                final LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(cx, cz);
                if (chunk == null) {
                    continue;
                }
                final LevelChunkSection[] sections = chunk.getSections();
                for (int sy = 0; sy < dimY; sy++) {
                    final int secY = originY + sy;
                    final int secIdx = chunk.getSectionIndexFromSectionY(secY);
                    if (secIdx >= 0 && secIdx < sections.length) {
                        final VoxelTileEntry entry = this.getOrSyncTile(level, cx, secY, cz, sections[secIdx]);
                        if (entry != null) {
                            tiles[sy * strideY + sz * dimX + sx] = entry;
                            populated++;
                        }
                    }
                }
            }
        }
        if (populated == 0) {
            return null;
        }
        return this.buildLocalK5Grid(originX, originY, originZ, dimX, dimY, dimZ, tiles);
    }

    @Override
    public @Nullable Path tryFindWalkPath(
        final PathNavigationRegion region,
        final Mob mob,
        final BlockPos target,
        final float maxRange,
        final int reachRange,
        final int maxVisitedNodes
    ) {
        if (!this.enabled || !GoldLeafNativeBridge.isAvailable() || mob == null || target == null) {
            return null;
        }
        if (!(mob.level() instanceof ServerLevel serverLevel)) {
            return null;
        }
        if (mob.isInWater() || mob.isInLava() || mob.isPassenger() || mob.paper$hasCustomPathfindingMalus()) {
            return null;
        }
        final BlockPos start = mob.blockPosition();
        final int minSecX = Math.min(start.getX(), target.getX()) >> 4;
        final int maxSecX = Math.max(start.getX(), target.getX()) >> 4;
        final int minSecY = Math.min(start.getY() - 4, target.getY() - 4) >> 4;
        final int maxSecY = Math.max(start.getY() + 3, target.getY() + 3) >> 4;
        final int minSecZ = Math.min(start.getZ(), target.getZ()) >> 4;
        final int maxSecZ = Math.max(start.getZ(), target.getZ()) >> 4;

        // Expand 1 section padding horizontally if within 5x3x5 budget
        final int dimX = (maxSecX - minSecX) + 1;
        final int dimY = (maxSecY - minSecY) + 1;
        final int dimZ = (maxSecZ - minSecZ) + 1;
        if (dimX > 5 || dimY > 3 || dimZ > 5) {
            this.astarFallbacks.incrementAndGet();
            return null;
        }

        final int[] outXyz = new int[MAX_ASTAR_OUT_NODES * 3];
        final int[] outLen = new int[1];
        final int rc = this.runNativeAStarOnSparseChunks(
            serverLevel,
            (cx, cz) -> serverLevel.getChunkSource().getChunkAtIfLoadedImmediately(cx, cz),
            minSecX, minSecY, minSecZ,
            dimX, dimY, dimZ,
            start.getX(), start.getY(), start.getZ(),
            target.getX(), target.getY(), target.getZ(),
            mob.getBbWidth(), mob.getBbHeight(),
            mob.getMaxFallDistance(),
            Math.min(maxVisitedNodes, 2048),
            reachRange,
            outXyz,
            outLen
        );
        if (rc != GoldLeafNativeBridge.GL_ASTAR_OK || outLen[0] <= 0) {
            return null;
        }

        final int len = outLen[0];
        final List<Node> nodes = new ArrayList<>(len);
        for (int i = 0; i < len; i++) {
            final Node n = new Node(outXyz[i * 3], outXyz[i * 3 + 1], outXyz[i * 3 + 2]);
            n.type = PathType.WALKABLE;
            nodes.add(n);
        }
        return new Path(nodes, target, true);
    }

    @Override
    public boolean isEntityFluidFree(final Entity entity) {
        return EntitySlabTickCoordinator.isEntityK5FluidFree(entity);
    }

    @Override
    public boolean isEntityCollisionFree(final Entity entity) {
        return EntitySlabTickCoordinator.isEntityK5CollisionFree(entity);
    }

    public void clearAllTiles() {
        for (final ConcurrentHashMap<Long, VoxelTileEntry> map : this.worldTiles.values()) {
            for (final Map.Entry<Long, VoxelTileEntry> entry : map.entrySet()) {
                if (map.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().freeOnce();
                    this.liveTiles.decrementAndGet();
                }
            }
        }
        this.worldTiles.clear();
        this.liveTiles.set(0);
    }

    @Override
    public void shutdown() {
        this.enabled = false;
        this.clearAllTiles();
        synchronized (this.allScratches) {
            for (final ThreadScratch ts : this.allScratches) {
                ts.close();
            }
            this.allScratches.clear();
        }
        this.threadScratch.remove();
    }

    @Override
    public void close() {
        this.shutdown();
    }
}
