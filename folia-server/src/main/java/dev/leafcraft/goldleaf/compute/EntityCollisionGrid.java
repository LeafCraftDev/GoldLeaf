package dev.leafcraft.goldleaf.compute;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

/**
 * Per-region zero-hash {@code 1x1}-block spatial cell grid accelerating dense entity push and
 * hard-collision sweeps ({@code LivingEntity#pushEntities}, {@code AbstractBoat},
 * {@code AbstractMinecart}) from {@code O(P^2)} to {@code O(P)}
 * ({@code goldleaf-ADR-049}, {@code goldleaf-ADR-051}).
 *
 * <p>Activates lazily per chunk only when a chunk's entity count exceeds
 * {@link #DENSITY_THRESHOLD} ({@code 32}). Each indexed chunk owns one pooled flat {@code int[256]}
 * cell head array for zero-hash lookups inside {@link #queryChunk}, checking live entity AABBs
 * and the exact vanilla predicate to guarantee bit-exact vanilla collision parity ({@code S-001}).</p>
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} ({@code F-001}). All
 * {@link Entity} references are cleared at the end of every entity-tick phase and on region
 * merge/split/reset ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-051, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class EntityCollisionGrid {

    /** Minimum pushable entities in a chunk slice before spatial grid indexing engages. */
    public static final int DENSITY_THRESHOLD = 32;
    private static final int INITIAL_CAPACITY = 256;
    private static final int NO_ENTRY = -1;
    private static final int CELLS_PER_CHUNK = 256;
    private static final int MAX_POOLED_CHUNKS = 128;
    private static final byte FLAG_BOAT = 1;
    private static final byte FLAG_MINECART = 2;
    private static final byte FLAG_FURNACE_CART = 4;

    private final Long2ObjectOpenHashMap<int[]> chunkCellHeads = new Long2ObjectOpenHashMap<>(32);
    private final ArrayList<int[]> headPool = new ArrayList<>(32);
    private final ArrayList<int[]> activeHeads = new ArrayList<>(32);

    private Entity[] slotEntities = new Entity[INITIAL_CAPACITY];
    private int[] slotNext = new int[INITIAL_CAPACITY];
    private byte[] slotFlags = new byte[INITIAL_CAPACITY];
    private int slotCount;
    private double maxHalfWidthX;
    private double maxHalfWidthZ;
    private long activeTickId = Long.MIN_VALUE;
    private @org.jspecify.annotations.Nullable EntityCollisionGrid nonItemCompanion;
    private @org.jspecify.annotations.Nullable EntityCollisionGrid allItemsCompanion;

    public EntityCollisionGrid() {
    }

    /**
     * Returns a lazily allocated companion grid bound to the same region lifecycle and cleared
     * automatically alongside this grid in {@link #clear()} ({@code S-002}, {@code F-001}).
     */
    public EntityCollisionGrid nonItemCompanion() {
        EntityCollisionGrid companion = this.nonItemCompanion;
        if (companion == null) {
            companion = new EntityCollisionGrid();
            this.nonItemCompanion = companion;
        }
        return companion;
    }

    /**
     * Returns a lazily allocated companion grid for unfiltered {@code ItemEntity} queries
     * (hoppers, villager sensors, merges) isolated from the pickable-only grid ({@code S-001}, {@code S-002}).
     */
    public EntityCollisionGrid allItemsCompanion() {
        EntityCollisionGrid companion = this.allItemsCompanion;
        if (companion == null) {
            companion = new EntityCollisionGrid();
            this.allItemsCompanion = companion;
        }
        return companion;
    }

    /** Packs a chunk coordinate {@code (chunkX, chunkZ)} matching {@code CoordinateUtils.getChunkKey}. */
    public static long packChunkKey(final int chunkX, final int chunkZ) {
        return (((long) chunkZ) << 32) | (chunkX & 0xFFFFFFFFL);
    }

    /** Packs a horizontal cell coordinate {@code (cellX, cellZ)} into a {@code long} key. */
    public static long packCellKey(final int cellX, final int cellZ) {
        return (((long) cellX) << 32) | (cellZ & 0xFFFFFFFFL);
    }

    /**
     * Ensures the grid is bound to {@code tickId}; resets stale entries automatically on tick advance.
     */
    public void ensureTick(final long tickId) {
        if (this.activeTickId != tickId) {
            this.clear();
            this.activeTickId = tickId;
        }
    }

    private int[] acquireChunkHeads() {
        final int n = this.headPool.size();
        if (n > 0) {
            return this.headPool.remove(n - 1);
        }
        final int[] arr = new int[CELLS_PER_CHUNK];
        Arrays.fill(arr, NO_ENTRY);
        return arr;
    }

    private int[] getOrCreateChunkHeads(final long chunkKey) {
        int[] heads = this.chunkCellHeads.get(chunkKey);
        if (heads == null) {
            heads = this.acquireChunkHeads();
            this.chunkCellHeads.put(chunkKey, heads);
            this.activeHeads.add(heads);
        }
        return heads;
    }

    /** Returns {@code true} if {@code chunkKey} has already been indexed for the current tick. */
    public boolean isChunkIndexed(final long chunkKey) {
        return this.chunkCellHeads.containsKey(chunkKey);
    }

    /** Marks {@code chunkKey} as indexed for the current tick; returns {@code true} if newly marked. */
    public boolean beginChunkIndex(final long chunkKey) {
        return this.beginChunkIndexAndGetHeads(chunkKey) != null;
    }

    /**
     * Marks {@code chunkKey} as indexed and returns its newly acquired {@code int[256]} head array,
     * or {@code null} if {@code chunkKey} was already indexed for the current tick.
     */
    public int @org.jspecify.annotations.Nullable [] beginChunkIndexAndGetHeads(final long chunkKey) {
        if (this.chunkCellHeads.containsKey(chunkKey)) {
            return null;
        }
        final int[] heads = this.acquireChunkHeads();
        this.chunkCellHeads.put(chunkKey, heads);
        this.activeHeads.add(heads);
        return heads;
    }

    /** Inserts a batch of entities from one section into {@code 1x1}-block per-chunk cells. */
    public void indexSectionBatch(final Entity[] raw, final int count) {
        this.indexSectionBatchForChunk(Long.MIN_VALUE, null, raw, count, false);
    }

    /**
     * Inserts a batch of entities owned by {@code ownerChunkKey} directly into {@code ownerHeads}
     * without per-entity {@code chunkCellHeads} hash lookups ({@code S-001}).
     */
    public void indexSectionBatchForChunk(
        final long ownerChunkKey,
        final int[] ownerHeads,
        final Entity[] raw,
        final int count
    ) {
        this.indexSectionBatchForChunk(ownerChunkKey, ownerHeads, raw, count, false);
    }

    /**
     * Inserts only pickable {@link net.minecraft.world.entity.item.ItemEntity} instances
     * ({@code pickupDelay <= 0}) owned by {@code ownerChunkKey} into {@code ownerHeads}
     * so unpickable dupe-pile items never pollute player pickup sweeps ({@code S-001}).
     */
    public void indexPickableItemBatchForChunk(
        final long ownerChunkKey,
        final int[] ownerHeads,
        final Entity[] raw,
        final int count
    ) {
        this.indexSectionBatchForChunk(ownerChunkKey, ownerHeads, raw, count, true);
    }

    private void indexSectionBatchForChunk(
        final long ownerChunkKey,
        final int @org.jspecify.annotations.Nullable [] ownerHeads,
        final Entity[] raw,
        final int count,
        final boolean pickableItemsOnly
    ) {
        if (count <= 0) {
            return;
        }
        this.ensureCapacity(this.slotCount + count);
        double maxHx = this.maxHalfWidthX;
        double maxHz = this.maxHalfWidthZ;
        long cachedChunkKey = ownerHeads != null ? ownerChunkKey : Long.MIN_VALUE;
        int[] cachedHeads = ownerHeads;
        for (int i = 0; i < count; i++) {
            final Entity e = raw[i];
            if (e == null || e.isRemoved()) {
                continue;
            }
            if (pickableItemsOnly
                && (!(e instanceof net.minecraft.world.entity.item.ItemEntity item) || item.pickupDelay > 0)) {
                continue;
            }
            final AABB bb = e.getBoundingBox();
            final double hx = (bb.maxX - bb.minX) * 0.5D;
            final double hz = (bb.maxZ - bb.minZ) * 0.5D;
            if (hx > maxHx) maxHx = hx;
            if (hz > maxHz) maxHz = hz;
            final int bx = Mth.floor(e.getX());
            final int bz = Mth.floor(e.getZ());
            final long cKey = packChunkKey(bx >> 4, bz >> 4);
            if (cKey != cachedChunkKey || cachedHeads == null) {
                cachedChunkKey = cKey;
                cachedHeads = this.getOrCreateChunkHeads(cKey);
            }
            final int cellIdx = ((bz & 15) << 4) | (bx & 15);
            final int slot = this.slotCount++;
            this.slotEntities[slot] = e;
            this.slotFlags[slot] = classifyEntityFlags(e);
            this.slotNext[slot] = cachedHeads[cellIdx];
            cachedHeads[cellIdx] = slot;
        }
        this.maxHalfWidthX = maxHx;
        this.maxHalfWidthZ = maxHz;
    }

    /**
     * Marks {@code chunkKey} as indexed for the current tick and inserts {@code raw[0..count-1]}
     * into {@code 1x1}-block spatial cells in {@code O(count)} time.
     */
    public void indexChunkEntities(final long chunkKey, final Entity[] raw, final int count) {
        if (!this.beginChunkIndex(chunkKey)) {
            return;
        }
        this.indexSectionBatch(raw, count);
    }

    /**
     * Inserts a single entity into the grid (useful for direct indexing and deterministic unit tests).
     */
    public void insertEntity(final Entity entity) {
        if (entity == null || entity.isRemoved()) {
            return;
        }
        this.ensureCapacity(this.slotCount + 1);
        final AABB bb = entity.getBoundingBox();
        final double hx = (bb.maxX - bb.minX) * 0.5D;
        final double hz = (bb.maxZ - bb.minZ) * 0.5D;
        if (hx > this.maxHalfWidthX) this.maxHalfWidthX = hx;
        if (hz > this.maxHalfWidthZ) this.maxHalfWidthZ = hz;
        final int bx = Mth.floor(entity.getX());
        final int bz = Mth.floor(entity.getZ());
        final int[] heads = this.getOrCreateChunkHeads(packChunkKey(bx >> 4, bz >> 4));
        final int cellIdx = ((bz & 15) << 4) | (bx & 15);
        final int slot = this.slotCount++;
        this.slotEntities[slot] = entity;
        this.slotFlags[slot] = classifyEntityFlags(entity);
        this.slotNext[slot] = heads[cellIdx];
        heads[cellIdx] = slot;
    }

    private static byte classifyEntityFlags(final Entity entity) {
        if (entity instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat) {
            return FLAG_BOAT;
        }
        if (entity instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart cart) {
            return cart.isFurnace() ? (byte) (FLAG_MINECART | FLAG_FURNACE_CART) : FLAG_MINECART;
        }
        return 0;
    }

    /**
     * Queries all indexed entities intersecting {@code queryBox} (excluding {@code except})
     * matching {@code predicate} across all overlapping chunks in the grid.
     */
    public void query(
        final Entity except,
        final AABB queryBox,
        final List<Entity> into,
        final Predicate<? super Entity> predicate
    ) {
        if (this.slotCount == 0) {
            return;
        }
        final double padX = this.maxHalfWidthX + 0.5D;
        final double padZ = this.maxHalfWidthZ + 0.5D;
        final int minBx = Mth.floor(queryBox.minX - padX);
        final int maxBx = Mth.floor(queryBox.maxX + padX);
        final int minBz = Mth.floor(queryBox.minZ - padZ);
        final int maxBz = Mth.floor(queryBox.maxZ + padZ);

        final int minChunkX = minBx >> 4;
        final int maxChunkX = maxBx >> 4;
        final int minChunkZ = minBz >> 4;
        final int maxChunkZ = maxBz >> 4;

        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            final int cBaseZ = cz << 4;
            final int lzMin = Math.max(0, minBz - cBaseZ);
            final int lzMax = Math.min(15, maxBz - cBaseZ);
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                final int[] heads = this.chunkCellHeads.get(packChunkKey(cx, cz));
                if (heads == null) {
                    continue;
                }
                final int cBaseX = cx << 4;
                final int lxMin = Math.max(0, minBx - cBaseX);
                final int lxMax = Math.min(15, maxBx - cBaseX);
                this.scanChunkHeads(heads, lxMin, lxMax, lzMin, lzMax, except, queryBox, into, predicate);
            }
        }
    }

    /**
     * Zero-hash per-chunk query probing only {@code (targetChunkX, targetChunkZ)}'s flat
     * {@code int[256]} cell array so multi-chunk AABB queries never duplicate candidates.
     */
    public void queryChunk(
        final int targetChunkX,
        final int targetChunkZ,
        final Entity except,
        final AABB queryBox,
        final List<Entity> into,
        final Predicate<? super Entity> predicate
    ) {
        if (this.slotCount == 0) {
            return;
        }
        final int[] heads = this.chunkCellHeads.get(packChunkKey(targetChunkX, targetChunkZ));
        if (heads == null) {
            return;
        }
        final double padX = this.maxHalfWidthX + 0.5D;
        final double padZ = this.maxHalfWidthZ + 0.5D;
        final int cBaseX = targetChunkX << 4;
        final int cBaseZ = targetChunkZ << 4;
        final int lxMin = Math.max(0, Mth.floor(queryBox.minX - padX) - cBaseX);
        final int lxMax = Math.min(15, Mth.floor(queryBox.maxX + padX) - cBaseX);
        if (lxMin > lxMax) {
            return;
        }
        final int lzMin = Math.max(0, Mth.floor(queryBox.minZ - padZ) - cBaseZ);
        final int lzMax = Math.min(15, Mth.floor(queryBox.maxZ + padZ) - cBaseZ);
        if (lzMin > lzMax) {
            return;
        }
        this.scanChunkHeads(heads, lxMin, lxMax, lzMin, lzMax, except, queryBox, into, predicate);
    }

    /**
     * Short-circuit existence probe returning {@code true} on the very first entity in
     * {@code (targetChunkX, targetChunkZ)} intersecting {@code queryBox} and matching
     * {@code predicate} (zero list allocation, {@code S-001}).
     */
    public boolean hasAnyInChunk(
        final int targetChunkX,
        final int targetChunkZ,
        final Entity except,
        final AABB queryBox,
        final Predicate<? super Entity> predicate
    ) {
        if (this.slotCount == 0) {
            return false;
        }
        final int[] heads = this.chunkCellHeads.get(packChunkKey(targetChunkX, targetChunkZ));
        if (heads == null) {
            return false;
        }
        final double padX = this.maxHalfWidthX + 0.5D;
        final double padZ = this.maxHalfWidthZ + 0.5D;
        final int cBaseX = targetChunkX << 4;
        final int cBaseZ = targetChunkZ << 4;
        final int lxMin = Math.max(0, Mth.floor(queryBox.minX - padX) - cBaseX);
        final int lxMax = Math.min(15, Mth.floor(queryBox.maxX + padX) - cBaseX);
        if (lxMin > lxMax) {
            return false;
        }
        final int lzMin = Math.max(0, Mth.floor(queryBox.minZ - padZ) - cBaseZ);
        final int lzMax = Math.min(15, Mth.floor(queryBox.maxZ + padZ) - cBaseZ);
        if (lzMin > lzMax) {
            return false;
        }
        final Entity[] entities = this.slotEntities;
        final int[] next = this.slotNext;
        for (int lz = lzMin; lz <= lzMax; lz++) {
            final int rowBase = lz << 4;
            for (int lx = lxMin; lx <= lxMax; lx++) {
                int slot = heads[rowBase | lx];
                while (slot != NO_ENTRY) {
                    final Entity candidate = entities[slot];
                    slot = next[slot];
                    if (candidate == null || candidate == except || candidate.isRemoved()) {
                        continue;
                    }
                    if (!candidate.getBoundingBox().intersects(queryBox)) {
                        continue;
                    }
                    if (predicate == null || predicate.test(candidate)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Zero-lambda, center-cell-first hard-collision existence probe inlining
     * {@code CollisionUtil#getEntityHardCollisions} semantics ({@code S-001}).
     */
    public boolean hasAnyHardCollisionInChunk(
        final int targetChunkX,
        final int targetChunkZ,
        final Entity except,
        final AABB queryBox,
        final Predicate<? super Entity> predicate
    ) {
        if (this.slotCount == 0) {
            return false;
        }
        final int[] heads = this.chunkCellHeads.get(packChunkKey(targetChunkX, targetChunkZ));
        if (heads == null) {
            return false;
        }
        final double padX = this.maxHalfWidthX + 0.5D;
        final double padZ = this.maxHalfWidthZ + 0.5D;
        final int cBaseX = targetChunkX << 4;
        final int cBaseZ = targetChunkZ << 4;
        final int lxMin = Math.max(0, Mth.floor(queryBox.minX - padX) - cBaseX);
        final int lxMax = Math.min(15, Mth.floor(queryBox.maxX + padX) - cBaseX);
        if (lxMin > lxMax) {
            return false;
        }
        final int lzMin = Math.max(0, Mth.floor(queryBox.minZ - padZ) - cBaseZ);
        final int lzMax = Math.min(15, Mth.floor(queryBox.maxZ + padZ) - cBaseZ);
        if (lzMin > lzMax) {
            return false;
        }
        final Entity[] entities = this.slotEntities;
        final int[] next = this.slotNext;
        final int centerLx = Mth.clamp(Mth.floor((queryBox.minX + queryBox.maxX) * 0.5D) - cBaseX, lxMin, lxMax);
        final int centerLz = Mth.clamp(Mth.floor((queryBox.minZ + queryBox.maxZ) * 0.5D) - cBaseZ, lzMin, lzMax);
        if (probeHardCollisionCell(entities, next, heads[(centerLz << 4) | centerLx], except, queryBox, predicate)) {
            return true;
        }
        for (int lz = lzMin; lz <= lzMax; lz++) {
            final int rowBase = lz << 4;
            for (int lx = lxMin; lx <= lxMax; lx++) {
                if (lx == centerLx && lz == centerLz) {
                    continue;
                }
                if (probeHardCollisionCell(entities, next, heads[rowBase | lx], except, queryBox, predicate)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean probeHardCollisionCell(
        final Entity[] entities,
        final int[] next,
        int slot,
        final Entity except,
        final AABB queryBox,
        final Predicate<? super Entity> predicate
    ) {
        while (slot != NO_ENTRY) {
            final Entity candidate = entities[slot];
            slot = next[slot];
            if (candidate == null || candidate == except || candidate.isRemoved() || candidate.isSpectator()) {
                continue;
            }
            if (!candidate.getBoundingBox().intersects(queryBox)) {
                continue;
            }
            if (predicate != null && !predicate.test(candidate)) {
                continue;
            }
            if (except == null ? candidate.canBeCollidedWith(null) : except.canCollideWith(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Zero-lambda fast-path pushable entity query used when scoreboard player teams are empty
     * (matching {@code EntitySelector.pushableBy} fast-path, {@code S-001}).
     *
     * <p>Inlines {@code AbstractBoat}/{@code AbstractMinecart} pushability without per-candidate
     * virtual/lambda dispatch, optionally filters to {@code AbstractMinecart} instances only,
     * and optionally caps unridden non-furnace vehicles ({@code maxUnriddenVehicles > 0}, or
     * {@code < 0} to skip all unridden non-furnace vehicles while still collecting living/ridden
     * entities). Returns the number of unridden non-furnace vehicles added from this chunk.</p>
     */
    public int queryChunkPushableFast(
        final int targetChunkX,
        final int targetChunkZ,
        final Entity except,
        final AABB queryBox,
        final List<Entity> into,
        final boolean playerCollisionsEnabled,
        final boolean minecartsOnly,
        final int maxUnriddenVehicles,
        final boolean hasLivingInChunk
    ) {
        if (this.slotCount == 0 || except == null) {
            return 0;
        }
        final boolean exceptIsVehicle = except instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat
            || except instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
        if (!exceptIsVehicle && !except.isPushable()) {
            return 0;
        }
        if (maxUnriddenVehicles < 0 && (minecartsOnly || !hasLivingInChunk)) {
            return 0;
        }
        final int[] heads = this.chunkCellHeads.get(packChunkKey(targetChunkX, targetChunkZ));
        if (heads == null) {
            return 0;
        }
        final double padX = this.maxHalfWidthX + 0.5D;
        final double padZ = this.maxHalfWidthZ + 0.5D;
        final int cBaseX = targetChunkX << 4;
        final int cBaseZ = targetChunkZ << 4;
        final int lxMin = Math.max(0, Mth.floor(queryBox.minX - padX) - cBaseX);
        final int lxMax = Math.min(15, Mth.floor(queryBox.maxX + padX) - cBaseX);
        if (lxMin > lxMax) {
            return 0;
        }
        final int lzMin = Math.max(0, Mth.floor(queryBox.minZ - padZ) - cBaseZ);
        final int lzMax = Math.min(15, Mth.floor(queryBox.maxZ + padZ) - cBaseZ);
        if (lzMin > lzMax) {
            return 0;
        }
        final Entity[] entities = this.slotEntities;
        final int[] next = this.slotNext;
        final byte[] flags = this.slotFlags;
        final double qMinX = queryBox.minX;
        final double qMinY = queryBox.minY;
        final double qMinZ = queryBox.minZ;
        final double qMaxX = queryBox.maxX;
        final double qMaxY = queryBox.maxY;
        final double qMaxZ = queryBox.maxZ;
        final boolean capUnridden = maxUnriddenVehicles != 0;
        final int unriddenLimit = Math.max(0, maxUnriddenVehicles);
        final boolean canEarlyExit = capUnridden && (minecartsOnly || !hasLivingInChunk);
        int unriddenAdded = 0;

        for (int lz = lzMin; lz <= lzMax; lz++) {
            final int rowBase = lz << 4;
            for (int lx = lxMin; lx <= lxMax; lx++) {
                int slot = heads[rowBase | lx];
                while (slot != NO_ENTRY) {
                    final int curSlot = slot;
                    final Entity candidate = entities[curSlot];
                    slot = next[curSlot];
                    if (candidate == null || candidate == except || candidate.isRemoved()) {
                        continue;
                    }
                    final byte f = flags[curSlot];
                    if (minecartsOnly) {
                        if ((f & FLAG_MINECART) == 0) {
                            continue;
                        }
                        final boolean isUnriddenNonFurnace = (f & FLAG_FURNACE_CART) == 0 && !candidate.isVehicle();
                        if (capUnridden && isUnriddenNonFurnace && unriddenAdded >= unriddenLimit) {
                            continue;
                        }
                        final AABB cb = candidate.getBoundingBox();
                        if (qMinX >= cb.maxX || qMaxX <= cb.minX || qMinZ >= cb.maxZ || qMaxZ <= cb.minZ || qMinY >= cb.maxY || qMaxY <= cb.minY) {
                            continue;
                        }
                        if (!exceptIsVehicle && !except.canCollideWithBukkit(candidate)) {
                            continue;
                        }
                        into.add(candidate);
                        if (isUnriddenNonFurnace) {
                            unriddenAdded++;
                            if (canEarlyExit && unriddenAdded >= unriddenLimit) {
                                return unriddenAdded;
                            }
                        }
                        continue;
                    }

                    if ((f & (FLAG_BOAT | FLAG_MINECART)) != 0) {
                        final boolean isUnriddenNonFurnace = (f & FLAG_FURNACE_CART) == 0 && !candidate.isVehicle();
                        if (capUnridden && isUnriddenNonFurnace && unriddenAdded >= unriddenLimit) {
                            continue;
                        }
                        final AABB cb = candidate.getBoundingBox();
                        if (qMinX >= cb.maxX || qMaxX <= cb.minX || qMinZ >= cb.maxZ || qMaxZ <= cb.minZ || qMinY >= cb.maxY || qMaxY <= cb.minY) {
                            continue;
                        }
                        if (!exceptIsVehicle && !except.canCollideWithBukkit(candidate)) {
                            continue;
                        }
                        into.add(candidate);
                        if (isUnriddenNonFurnace) {
                            unriddenAdded++;
                            if (canEarlyExit && unriddenAdded >= unriddenLimit) {
                                return unriddenAdded;
                            }
                        }
                        continue;
                    }

                    final AABB cb = candidate.getBoundingBox();
                    if (qMinX >= cb.maxX || qMaxX <= cb.minX || qMinZ >= cb.maxZ || qMaxZ <= cb.minZ || qMinY >= cb.maxY || qMaxY <= cb.minY) {
                        continue;
                    }
                    if (candidate.isSpectator()
                        || !candidate.isPushable()
                        || !candidate.canCollideWithBukkit(except)) {
                        continue;
                    }
                    if (!exceptIsVehicle && !except.canCollideWithBukkit(candidate)) {
                        continue;
                    }
                    if (!playerCollisionsEnabled && candidate instanceof net.minecraft.world.entity.player.Player) {
                        continue;
                    }
                    into.add(candidate);
                }
            }
        }
        return unriddenAdded;
    }

    /**
     * Zero-allocation single-pass collector appending colliding entity {@link AABB}s in
     * {@code (targetChunkX, targetChunkZ)} directly into {@code into} without intermediate
     * {@code ArrayList<Entity>} staging ({@code S-001}).
     */
    public boolean collectHardCollisionAABBsInChunk(
        final int targetChunkX,
        final int targetChunkZ,
        final Entity except,
        final AABB queryBox,
        final List<AABB> into,
        final Predicate<? super Entity> predicate
    ) {
        if (this.slotCount == 0) {
            return false;
        }
        final int[] heads = this.chunkCellHeads.get(packChunkKey(targetChunkX, targetChunkZ));
        if (heads == null) {
            return false;
        }
        final double padX = this.maxHalfWidthX + 0.5D;
        final double padZ = this.maxHalfWidthZ + 0.5D;
        final int cBaseX = targetChunkX << 4;
        final int cBaseZ = targetChunkZ << 4;
        final int lxMin = Math.max(0, Mth.floor(queryBox.minX - padX) - cBaseX);
        final int lxMax = Math.min(15, Mth.floor(queryBox.maxX + padX) - cBaseX);
        if (lxMin > lxMax) {
            return false;
        }
        final int lzMin = Math.max(0, Mth.floor(queryBox.minZ - padZ) - cBaseZ);
        final int lzMax = Math.min(15, Mth.floor(queryBox.maxZ + padZ) - cBaseZ);
        if (lzMin > lzMax) {
            return false;
        }
        final Entity[] entities = this.slotEntities;
        final int[] next = this.slotNext;
        final byte[] flags = this.slotFlags;
        final double qMinX = queryBox.minX;
        final double qMinY = queryBox.minY;
        final double qMinZ = queryBox.minZ;
        final double qMaxX = queryBox.maxX;
        final double qMaxY = queryBox.maxY;
        final double qMaxZ = queryBox.maxZ;
        final boolean exceptIsBoat = except instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat;
        final boolean exceptIsCart = !exceptIsBoat && except instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
        final boolean exceptIsVehicle = exceptIsBoat || exceptIsCart;
        final boolean noCartListeners = !exceptIsCart
            || org.bukkit.event.vehicle.VehicleEntityCollisionEvent.getHandlerList().getRegisteredListeners().length == 0;
        final boolean exceptUnlinked = except != null && !except.isPassenger() && !except.isVehicle();
        boolean ret = false;
        for (int lz = lzMin; lz <= lzMax; lz++) {
            final int rowBase = lz << 4;
            for (int lx = lxMin; lx <= lxMax; lx++) {
                int slot = heads[rowBase | lx];
                while (slot != NO_ENTRY) {
                    final int curSlot = slot;
                    final Entity candidate = entities[curSlot];
                    slot = next[curSlot];
                    if (candidate == null || candidate == except || candidate.isRemoved()) {
                        continue;
                    }
                    final AABB candBox = candidate.getBoundingBox();
                    if (qMinX >= candBox.maxX || qMaxX <= candBox.minX || qMinZ >= candBox.maxZ || qMaxZ <= candBox.minZ || qMinY >= candBox.maxY || qMaxY <= candBox.minY) {
                        continue;
                    }
                    final byte f = flags[curSlot];
                    if ((f & (FLAG_BOAT | FLAG_MINECART)) != 0) {
                        if (predicate != null && !predicate.test(candidate)) {
                            continue;
                        }
                        if (exceptIsVehicle) {
                            if (noCartListeners && (exceptUnlinked || (!candidate.isPassenger() && !candidate.isVehicle()))) {
                                into.add(candBox);
                                ret = true;
                                continue;
                            }
                        } else if ((f & FLAG_BOAT) != 0 && except == null) {
                            into.add(candBox);
                            ret = true;
                            continue;
                        }
                    } else {
                        if (candidate.isSpectator()) {
                            continue;
                        }
                        if (predicate != null && !predicate.test(candidate)) {
                            continue;
                        }
                    }
                    if (except == null ? candidate.canBeCollidedWith(null) : except.canCollideWith(candidate)) {
                        into.add(candBox);
                        ret = true;
                    }
                }
            }
        }
        return ret;
    }

    private void scanChunkHeads(
        final int[] heads,
        final int lxMin,
        final int lxMax,
        final int lzMin,
        final int lzMax,
        final Entity except,
        final AABB queryBox,
        final List<Entity> into,
        final Predicate<? super Entity> predicate
    ) {
        final Entity[] entities = this.slotEntities;
        final int[] next = this.slotNext;
        for (int lz = lzMin; lz <= lzMax; lz++) {
            final int rowBase = lz << 4;
            for (int lx = lxMin; lx <= lxMax; lx++) {
                int slot = heads[rowBase | lx];
                while (slot != NO_ENTRY) {
                    final Entity candidate = entities[slot];
                    slot = next[slot];
                    if (candidate == null || candidate == except || candidate.isRemoved()) {
                        continue;
                    }
                    if (!candidate.getBoundingBox().intersects(queryBox)) {
                        continue;
                    }
                    if (predicate == null || predicate.test(candidate)) {
                        into.add(candidate);
                    }
                }
            }
        }
    }

    /** Returns the number of entities currently indexed in this tick's grid. */
    public int indexedEntityCount() {
        return this.slotCount;
    }

    /** Clears all entity references and returns per-chunk cell arrays to pool ({@code S-002}). */
    public void clear() {
        if (this.slotCount > 0) {
            Arrays.fill(this.slotEntities, 0, this.slotCount, null);
            this.slotCount = 0;
        }
        this.maxHalfWidthX = 0.0D;
        this.maxHalfWidthZ = 0.0D;
        if (!this.activeHeads.isEmpty()) {
            for (int i = this.activeHeads.size() - 1; i >= 0; i--) {
                final int[] arr = this.activeHeads.get(i);
                if (this.headPool.size() < MAX_POOLED_CHUNKS) {
                    Arrays.fill(arr, NO_ENTRY);
                    this.headPool.add(arr);
                }
            }
            this.activeHeads.clear();
        }
        if (!this.chunkCellHeads.isEmpty()) {
            this.chunkCellHeads.clear();
        }
        this.activeTickId = Long.MIN_VALUE;
        if (this.nonItemCompanion != null) {
            this.nonItemCompanion.clear();
        }
        if (this.allItemsCompanion != null) {
            this.allItemsCompanion.clear();
        }
    }

    private void ensureCapacity(final int needed) {
        if (needed <= this.slotEntities.length) {
            return;
        }
        int newCap = this.slotEntities.length;
        while (newCap < needed) {
            newCap <<= 1;
        }
        this.slotEntities = Arrays.copyOf(this.slotEntities, newCap);
        this.slotNext = Arrays.copyOf(this.slotNext, newCap);
        this.slotFlags = Arrays.copyOf(this.slotFlags, newCap);
    }
}
