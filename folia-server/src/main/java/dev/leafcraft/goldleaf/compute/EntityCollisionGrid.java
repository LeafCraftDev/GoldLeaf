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

    private final Long2ObjectOpenHashMap<int[]> chunkCellHeads = new Long2ObjectOpenHashMap<>(32);
    private final ArrayList<int[]> headPool = new ArrayList<>(32);
    private final ArrayList<int[]> activeHeads = new ArrayList<>(32);

    private Entity[] slotEntities = new Entity[INITIAL_CAPACITY];
    private int[] slotNext = new int[INITIAL_CAPACITY];
    private int slotCount;
    private double maxHalfWidthX;
    private double maxHalfWidthZ;
    private long activeTickId = Long.MIN_VALUE;

    public EntityCollisionGrid() {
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
        if (this.chunkCellHeads.containsKey(chunkKey)) {
            return false;
        }
        final int[] heads = this.acquireChunkHeads();
        this.chunkCellHeads.put(chunkKey, heads);
        this.activeHeads.add(heads);
        return true;
    }

    /** Inserts a batch of entities from one section into {@code 1x1}-block per-chunk cells. */
    public void indexSectionBatch(final Entity[] raw, final int count) {
        if (count <= 0) {
            return;
        }
        this.ensureCapacity(this.slotCount + count);
        double maxHx = this.maxHalfWidthX;
        double maxHz = this.maxHalfWidthZ;
        long cachedChunkKey = Long.MIN_VALUE;
        int[] cachedHeads = null;
        for (int i = 0; i < count; i++) {
            final Entity e = raw[i];
            if (e == null || e.isRemoved()) {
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
        this.slotNext[slot] = heads[cellIdx];
        heads[cellIdx] = slot;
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
    }
}
