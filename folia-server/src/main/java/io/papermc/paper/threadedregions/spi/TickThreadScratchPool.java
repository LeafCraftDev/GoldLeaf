package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 {@link TickThread}-scoped scratch pool for pathfinding, collision, and entity-push
 * hot loops ({@code goldleaf-ADR-037}).
 *
 * <p>Each Folia {@link TickThread} owns one pool instance (bounded strictly by tick-thread count).
 * Independent per-subsystem re-entrancy guards ensure nested plugin callbacks or off-tick callers
 * fall back transparently to local allocations without aliasing or cross-thread sharing. Periodic
 * high-water-mark trimming shrinks overgrown buffers back to bounded floor capacities so transient
 * workload spikes are never retained permanently in Old Gen.</p>
 */
public final class TickThreadScratchPool {

    public static final int DEFAULT_SHRINK_INTERVAL_TICKS = 1_200;
    public static final int MIN_SHRINK_INTERVAL_TICKS = 20;

    public static final int PATH_MAP_FLOOR_CAPACITY = 256;
    public static final int HEAP_FLOOR_CAPACITY = 128;
    public static final int LIST_FLOOR_CAPACITY = 64;
    public static final int BLOCK_STEP_FLOOR_CAPACITY = 64;
    public static final int SHRINK_TRIGGER_MULTIPLIER = 4;
    public static final int CHUNK_CACHE_SLOTS = 16;

    private static volatile boolean enabled = true;
    private static volatile int shrinkIntervalTicks = DEFAULT_SHRINK_INTERVAL_TICKS;

    private @Nullable PathScratch pathScratch;
    private int pathDepth;

    private @Nullable CollisionScratch collisionScratch;
    private int collisionDepth;

    private @Nullable ArrayList<Entity> pushList;
    private int pushDepth;
    private int pushListPeak;

    private @Nullable BlockStepScratch blockStepScratch;
    private int blockStepDepth;

    private @Nullable CollisionContextScratch collisionContextScratch;
    private int collisionContextDepth;

    private @Nullable ServerLevel chunkCacheWorld;
    private final long[] chunkCacheKeys = new long[CHUNK_CACHE_SLOTS];
    private final @Nullable LevelChunk[] chunkCacheValues = new LevelChunk[CHUNK_CACHE_SLOTS];
    private boolean chunkCacheDirty;

    private long tickCounter;
    private long lastShrinkTick;

    private long pathHits;
    private long pathReentryFallbacks;
    private long collisionHits;
    private long collisionReentryFallbacks;
    private long pushHits;
    private long pushReentryFallbacks;
    private long blockStepHits;
    private long blockStepReentryFallbacks;
    private long collisionContextHits;
    private long collisionContextReentryFallbacks;
    private long chunkCacheHits;
    private long chunkCacheMisses;
    private long shrinkCount;

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(final boolean enabled) {
        TickThreadScratchPool.enabled = enabled;
    }

    public static int getShrinkIntervalTicks() {
        return shrinkIntervalTicks;
    }

    public static void setShrinkIntervalTicks(final int ticks) {
        if (ticks < MIN_SHRINK_INTERVAL_TICKS) {
            throw new IllegalArgumentException(
                "scratch-pool-shrink-interval-ticks must be >= " + MIN_SHRINK_INTERVAL_TICKS + ", got " + ticks
            );
        }
        shrinkIntervalTicks = ticks;
    }

    /**
     * Returns the scratch pool bound to the current {@link TickThread}, or {@code null} when
     * invoked from a non-tick thread or while pooling is disabled.
     *
     * @return the current tick thread's scratch pool, or {@code null} if unavailable or disabled
     */
    public static @Nullable TickThreadScratchPool current() {
        if (!enabled) {
            return null;
        }
        final Thread current = Thread.currentThread();
        if (current instanceof TickThread tickThread) {
            return tickThread.getScratchPool();
        }
        return null;
    }

    public @Nullable PathScratch tryAcquirePathScratch() {
        if (this.pathDepth > 0) {
            this.pathReentryFallbacks++;
            return null;
        }
        this.pathDepth = 1;
        this.pathHits++;
        if (this.pathScratch == null) {
            this.pathScratch = new PathScratch();
        }
        return this.pathScratch;
    }

    public void releasePathScratch(final @Nullable PathScratch scratch) {
        if (scratch == null || scratch != this.pathScratch) {
            return;
        }
        try {
            scratch.reset();
        } finally {
            this.pathDepth = 0;
        }
    }

    public @Nullable CollisionScratch tryAcquireCollisionScratch() {
        if (this.collisionDepth > 0) {
            this.collisionReentryFallbacks++;
            return null;
        }
        this.collisionDepth = 1;
        this.collisionHits++;
        if (this.collisionScratch == null) {
            this.collisionScratch = new CollisionScratch();
        }
        return this.collisionScratch;
    }

    public void releaseCollisionScratch(final @Nullable CollisionScratch scratch) {
        if (scratch == null || scratch != this.collisionScratch) {
            return;
        }
        try {
            scratch.reset();
        } finally {
            this.collisionDepth = 0;
        }
    }

    public @Nullable ArrayList<Entity> tryAcquirePushList() {
        if (this.pushDepth > 0) {
            this.pushReentryFallbacks++;
            return null;
        }
        this.pushDepth = 1;
        this.pushHits++;
        if (this.pushList == null) {
            this.pushList = new ArrayList<>(LIST_FLOOR_CAPACITY);
        }
        return this.pushList;
    }

    public void releasePushList(final @Nullable ArrayList<Entity> list) {
        if (list == null || list != this.pushList) {
            return;
        }
        try {
            final int sz = list.size();
            if (sz > this.pushListPeak) {
                this.pushListPeak = sz;
            }
            list.clear();
        } finally {
            this.pushDepth = 0;
        }
    }

    public @Nullable BlockStepScratch tryAcquireBlockStepScratch() {
        if (this.blockStepDepth > 0) {
            this.blockStepReentryFallbacks++;
            return null;
        }
        this.blockStepDepth = 1;
        this.blockStepHits++;
        if (this.blockStepScratch == null) {
            this.blockStepScratch = new BlockStepScratch();
        }
        return this.blockStepScratch;
    }

    public void releaseBlockStepScratch(final @Nullable BlockStepScratch scratch) {
        if (scratch == null || scratch != this.blockStepScratch) {
            return;
        }
        try {
            scratch.reset();
        } finally {
            this.blockStepDepth = 0;
        }
    }

    public @Nullable CollisionContextScratch tryAcquireCollisionContextScratch(final @Nullable Entity entity) {
        if (this.collisionContextDepth > 0) {
            this.collisionContextReentryFallbacks++;
            return null;
        }
        this.collisionContextDepth = 1;
        this.collisionContextHits++;
        if (this.collisionContextScratch == null) {
            this.collisionContextScratch = new CollisionContextScratch();
        }
        this.collisionContextScratch.collisionContext.paper$reset(entity);
        return this.collisionContextScratch;
    }

    public void releaseCollisionContextScratch(final @Nullable CollisionContextScratch scratch) {
        if (scratch == null || scratch != this.collisionContextScratch) {
            return;
        }
        try {
            scratch.collisionContext.paper$reset(null);
        } finally {
            this.collisionContextDepth = 0;
        }
    }

    public @Nullable LevelChunk getCachedFullChunk(final ServerLevel world, final int chunkX, final int chunkZ) {
        if (this.chunkCacheWorld != world) {
            this.chunkCacheMisses++;
            return null;
        }
        final int slot = (chunkX & 3) | ((chunkZ & 3) << 2);
        final LevelChunk cached = this.chunkCacheValues[slot];
        if (cached != null) {
            final long key = ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
            if (this.chunkCacheKeys[slot] == key) {
                if (cached.isLoaded()) {
                    this.chunkCacheHits++;
                    return cached;
                }
                this.chunkCacheValues[slot] = null;
            }
        }
        this.chunkCacheMisses++;
        return null;
    }

    public void putCachedFullChunk(final ServerLevel world, final int chunkX, final int chunkZ, final @Nullable LevelChunk chunk) {
        if (chunk == null || !chunk.isLoaded()) {
            return;
        }
        if (this.chunkCacheWorld != world) {
            if (this.chunkCacheDirty) {
                Arrays.fill(this.chunkCacheValues, null);
                this.chunkCacheDirty = false;
            }
            this.chunkCacheWorld = world;
        }
        final int slot = (chunkX & 3) | ((chunkZ & 3) << 2);
        this.chunkCacheKeys[slot] = ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
        this.chunkCacheValues[slot] = chunk;
        this.chunkCacheDirty = true;
    }

    public void invalidateCachedFullChunk(final ServerLevel world, final int chunkX, final int chunkZ) {
        if (this.chunkCacheWorld != world) {
            return;
        }
        final int slot = (chunkX & 3) | ((chunkZ & 3) << 2);
        final long key = ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
        if (this.chunkCacheValues[slot] != null && this.chunkCacheKeys[slot] == key) {
            this.chunkCacheValues[slot] = null;
        }
    }

    public void clearChunkCache() {
        if (this.chunkCacheDirty) {
            Arrays.fill(this.chunkCacheValues, null);
            this.chunkCacheDirty = false;
        }
        this.chunkCacheWorld = null;
    }

    public void onTickEnd() {
        this.clearChunkCache();
        this.maybeShrink(++this.tickCounter);
    }

    public void maybeShrink(final long nowTick) {
        final int interval = shrinkIntervalTicks;
        if (nowTick <= 0L || (nowTick - this.lastShrinkTick) < interval) {
            return;
        }
        this.lastShrinkTick = nowTick;
        boolean didShrink = false;
        if (this.pathDepth == 0 && this.pathScratch != null) {
            didShrink |= this.pathScratch.shrinkToFloor();
        }
        if (this.collisionDepth == 0 && this.collisionScratch != null) {
            didShrink |= this.collisionScratch.shrinkToFloor();
        }
        if (this.pushDepth == 0 && this.pushList != null) {
            if (this.pushListPeak > LIST_FLOOR_CAPACITY * SHRINK_TRIGGER_MULTIPLIER) {
                this.pushList.trimToSize();
                this.pushList.ensureCapacity(LIST_FLOOR_CAPACITY);
                didShrink = true;
            }
            this.pushListPeak = 0;
        }
        if (this.blockStepDepth == 0 && this.blockStepScratch != null) {
            didShrink |= this.blockStepScratch.shrinkToFloor();
        }
        if (didShrink) {
            this.shrinkCount++;
        }
    }

    public long pathHits() {
        return this.pathHits;
    }

    public long pathReentryFallbacks() {
        return this.pathReentryFallbacks;
    }

    public long collisionHits() {
        return this.collisionHits;
    }

    public long collisionReentryFallbacks() {
        return this.collisionReentryFallbacks;
    }

    public long pushHits() {
        return this.pushHits;
    }

    public long pushReentryFallbacks() {
        return this.pushReentryFallbacks;
    }

    public long blockStepHits() {
        return this.blockStepHits;
    }

    public long blockStepReentryFallbacks() {
        return this.blockStepReentryFallbacks;
    }

    public long collisionContextHits() {
        return this.collisionContextHits;
    }

    public long collisionContextReentryFallbacks() {
        return this.collisionContextReentryFallbacks;
    }

    public long chunkCacheHits() {
        return this.chunkCacheHits;
    }

    public long chunkCacheMisses() {
        return this.chunkCacheMisses;
    }

    public long shrinkCount() {
        return this.shrinkCount;
    }

    public long tickCounter() {
        return this.tickCounter;
    }

    public static final class PathScratch {
        private final BinaryHeap openSet = new BinaryHeap();
        private final Node[] neighbors = new Node[32];
        private final Node[] walkNeighbors = new Node[4];
        private final Node[] swimNeighbors = new Node[6];
        private final Int2ObjectOpenHashMap<Node> nodes = new Int2ObjectOpenHashMap<>(PATH_MAP_FLOOR_CAPACITY);
        private final Long2ObjectOpenHashMap<PathType> walkPathTypes = new Long2ObjectOpenHashMap<>(PATH_MAP_FLOOR_CAPACITY);
        private final Long2ObjectOpenHashMap<PathType> flyPathTypes = new Long2ObjectOpenHashMap<>(PATH_MAP_FLOOR_CAPACITY);
        private final Object2BooleanOpenHashMap<AABB> collisionCache = new Object2BooleanOpenHashMap<>(PATH_MAP_FLOOR_CAPACITY);
        private final ArrayList<Map.Entry<Target, BlockPos>> targets = new ArrayList<>(LIST_FLOOR_CAPACITY);
        private final ArrayList<Map.Entry<Target, BlockPos>> reachedTargets = new ArrayList<>(LIST_FLOOR_CAPACITY);

        private int peakNodes;
        private int peakWalkPathTypes;
        private int peakFlyPathTypes;
        private int peakCollisionCache;
        private int peakTargets;
        private int peakReachedTargets;

        public BinaryHeap openSet() {
            return this.openSet;
        }

        public Node[] neighbors() {
            return this.neighbors;
        }

        public Node[] walkNeighbors() {
            return this.walkNeighbors;
        }

        public Node[] swimNeighbors() {
            return this.swimNeighbors;
        }

        public Int2ObjectOpenHashMap<Node> nodes() {
            return this.nodes;
        }

        public Long2ObjectOpenHashMap<PathType> walkPathTypes() {
            return this.walkPathTypes;
        }

        public Long2ObjectOpenHashMap<PathType> flyPathTypes() {
            return this.flyPathTypes;
        }

        public Object2BooleanOpenHashMap<AABB> collisionCache() {
            return this.collisionCache;
        }

        public ArrayList<Map.Entry<Target, BlockPos>> targets() {
            return this.targets;
        }

        public ArrayList<Map.Entry<Target, BlockPos>> reachedTargets() {
            return this.reachedTargets;
        }

        public void reset() {
            if (this.nodes.size() > this.peakNodes) {
                this.peakNodes = this.nodes.size();
            }
            if (this.walkPathTypes.size() > this.peakWalkPathTypes) {
                this.peakWalkPathTypes = this.walkPathTypes.size();
            }
            if (this.flyPathTypes.size() > this.peakFlyPathTypes) {
                this.peakFlyPathTypes = this.flyPathTypes.size();
            }
            if (this.collisionCache.size() > this.peakCollisionCache) {
                this.peakCollisionCache = this.collisionCache.size();
            }
            if (this.targets.size() > this.peakTargets) {
                this.peakTargets = this.targets.size();
            }
            if (this.reachedTargets.size() > this.peakReachedTargets) {
                this.peakReachedTargets = this.reachedTargets.size();
            }

            this.openSet.clear();
            Arrays.fill(this.neighbors, null);
            Arrays.fill(this.walkNeighbors, null);
            Arrays.fill(this.swimNeighbors, null);
            this.nodes.clear();
            this.walkPathTypes.clear();
            this.flyPathTypes.clear();
            this.collisionCache.clear();
            this.targets.clear();
            this.reachedTargets.clear();
        }

        boolean shrinkToFloor() {
            boolean shrunk = false;
            if (this.openSet.capacity() > HEAP_FLOOR_CAPACITY) {
                this.openSet.shrinkToFloor(HEAP_FLOOR_CAPACITY);
                shrunk = true;
            }
            if (this.peakNodes > PATH_MAP_FLOOR_CAPACITY) {
                this.nodes.trim(PATH_MAP_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakNodes = 0;

            if (this.peakWalkPathTypes > PATH_MAP_FLOOR_CAPACITY) {
                this.walkPathTypes.trim(PATH_MAP_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakWalkPathTypes = 0;

            if (this.peakFlyPathTypes > PATH_MAP_FLOOR_CAPACITY) {
                this.flyPathTypes.trim(PATH_MAP_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakFlyPathTypes = 0;

            if (this.peakCollisionCache > PATH_MAP_FLOOR_CAPACITY) {
                this.collisionCache.trim(PATH_MAP_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakCollisionCache = 0;

            final int listLimit = LIST_FLOOR_CAPACITY * SHRINK_TRIGGER_MULTIPLIER;
            if (this.peakTargets > listLimit) {
                this.targets.trimToSize();
                this.targets.ensureCapacity(LIST_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakTargets = 0;

            if (this.peakReachedTargets > listLimit) {
                this.reachedTargets.trimToSize();
                this.reachedTargets.ensureCapacity(LIST_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakReachedTargets = 0;

            return shrunk;
        }
    }

    public static final class CollisionScratch {
        private final ArrayList<VoxelShape> voxels = new ArrayList<>(LIST_FLOOR_CAPACITY);
        private final ArrayList<VoxelShape> stepVoxels = new ArrayList<>(LIST_FLOOR_CAPACITY);
        private final ArrayList<AABB> aabbs = new ArrayList<>(LIST_FLOOR_CAPACITY);
        private final ArrayList<AABB> entityAABBs = new ArrayList<>(LIST_FLOOR_CAPACITY);

        private int peakVoxels;
        private int peakStepVoxels;
        private int peakAabbs;
        private int peakEntityAabbs;

        public ArrayList<VoxelShape> voxels() {
            return this.voxels;
        }

        public ArrayList<VoxelShape> stepVoxels() {
            return this.stepVoxels;
        }

        public ArrayList<AABB> aabbs() {
            return this.aabbs;
        }

        public ArrayList<AABB> entityAABBs() {
            return this.entityAABBs;
        }

        public void reset() {
            if (this.voxels.size() > this.peakVoxels) {
                this.peakVoxels = this.voxels.size();
            }
            if (this.stepVoxels.size() > this.peakStepVoxels) {
                this.peakStepVoxels = this.stepVoxels.size();
            }
            if (this.aabbs.size() > this.peakAabbs) {
                this.peakAabbs = this.aabbs.size();
            }
            if (this.entityAABBs.size() > this.peakEntityAabbs) {
                this.peakEntityAabbs = this.entityAABBs.size();
            }

            this.voxels.clear();
            this.stepVoxels.clear();
            this.aabbs.clear();
            this.entityAABBs.clear();
        }

        boolean shrinkToFloor() {
            boolean shrunk = false;
            final int listLimit = LIST_FLOOR_CAPACITY * SHRINK_TRIGGER_MULTIPLIER;
            if (this.peakVoxels > listLimit) {
                this.voxels.trimToSize();
                this.voxels.ensureCapacity(LIST_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakVoxels = 0;

            if (this.peakStepVoxels > listLimit) {
                this.stepVoxels.trimToSize();
                this.stepVoxels.ensureCapacity(LIST_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakStepVoxels = 0;

            if (this.peakAabbs > listLimit) {
                this.aabbs.trimToSize();
                this.aabbs.ensureCapacity(LIST_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakAabbs = 0;

            if (this.peakEntityAabbs > listLimit) {
                this.entityAABBs.trimToSize();
                this.entityAABBs.ensureCapacity(LIST_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakEntityAabbs = 0;

            return shrunk;
        }
    }

    public static final class BlockStepScratch {
        private final LongOpenHashSet visitedBlocks = new LongOpenHashSet(32);
        private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        private int peakVisitedBlocks;

        public LongOpenHashSet visitedBlocks() {
            return this.visitedBlocks;
        }

        public BlockPos.MutableBlockPos mutablePos() {
            return this.mutablePos;
        }

        public void reset() {
            if (this.visitedBlocks.size() > this.peakVisitedBlocks) {
                this.peakVisitedBlocks = this.visitedBlocks.size();
            }
            this.visitedBlocks.clear();
        }

        boolean shrinkToFloor() {
            boolean shrunk = false;
            if (this.peakVisitedBlocks > BLOCK_STEP_FLOOR_CAPACITY) {
                this.visitedBlocks.trim(BLOCK_STEP_FLOOR_CAPACITY);
                shrunk = true;
            }
            this.peakVisitedBlocks = 0;
            return shrunk;
        }
    }

    public static final class CollisionContextScratch {
        private final CollisionUtil.LazyEntityCollisionContext collisionContext = new CollisionUtil.LazyEntityCollisionContext(null);
        private final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        public CollisionUtil.LazyEntityCollisionContext collisionContext() {
            return this.collisionContext;
        }

        public BlockPos.MutableBlockPos mutablePos() {
            return this.mutablePos;
        }
    }
}
