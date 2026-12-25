package dev.leafcraft.goldleaf.compute;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Per-region {@code O(1)} spatial hash accelerating {@link ItemEntity} partial-stack merging
 * without per-entity {@code Level#getEntitiesOfClass} AABB scans ({@code goldleaf-ADR-049}).
 *
 * <p>Buckets partial stacks into {@code 2x2}-block horizontal sub-cells keyed by packed
 * {@code (subCellX, sectionY, subCellZ, itemRegistryId)}. Unmergeable stacks
 * ({@code maxStackSize <= 1}) and full stacks ({@code count >= maxStackSize}) short-circuit
 * in {@code O(1)} without indexing or neighbor scanning.</p>
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} ({@code F-001}). All
 * references are cleared on entity removal, region merge/split, and {@code resetForPool}
 * ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class ItemMergeSpatialHash {

    /** Maximum merge radius covered by a {@code 3x3} probe of {@code 2x2}-block sub-cells. */
    public static final double MAX_SPATIAL_RADIUS = 2.5D;
    private static final int MAX_CANDIDATES_PER_BUCKET = 64;
    private static final long ABSENT_KEY = Long.MIN_VALUE;

    private final Long2ObjectOpenHashMap<ArrayList<ItemEntity>> buckets = new Long2ObjectOpenHashMap<>(256);
    private final Int2LongOpenHashMap entityToKey = new Int2LongOpenHashMap(256);

    public ItemMergeSpatialHash() {
        this.entityToKey.defaultReturnValue(ABSENT_KEY);
    }

    /**
     * Returns {@code true} when {@code stack} can never participate in vanilla item merging
     * ({@code maxStackSize <= 1} such as shulker boxes/tools, or already at full stack size).
     */
    public static boolean isUnmergeableOrFull(final ItemStack stack) {
        if (stack.isEmpty()) {
            return true;
        }
        final int max = stack.getMaxStackSize();
        return max <= 1 || stack.getCount() >= max;
    }

    /**
     * Packs a {@code 2x2}-block sub-cell coordinate, section Y, and item registry ID into a
     * collision-free hash key (with exact entity/item verification during candidate scan).
     */
    public static long packKey(final int subX, final int sectionY, final int subZ, final int itemId) {
        final long xPart = ((long) subX & 0x3FFFFFL) << 42;
        final long zPart = ((long) subZ & 0x3FFFFFL) << 20;
        final long yPart = ((long) (sectionY + 64) & 0x7FL) << 13;
        final long iPart = (long) itemId & 0x1FFFL;
        final long key = xPart | zPart | yPart | iPart;
        return key == ABSENT_KEY ? (key ^ 1L) : key;
    }

    /**
     * Indexes or updates {@code item} in the spatial hash if it is a mergeable partial stack;
     * removes it if it is removed, unmergeable, or full.
     */
    public void updateCellIfMoved(final ItemEntity item) {
        if (item == null) {
            return;
        }
        final ItemStack stack = item.getItem();
        if (item.isRemoved() || !item.isAlive() || isUnmergeableOrFull(stack)) {
            this.remove(item);
            return;
        }
        final int entityId = item.getId();
        final int subX = Mth.floor(item.getX()) >> 1;
        final int subZ = Mth.floor(item.getZ()) >> 1;
        final int sectionY = Mth.floor(item.getY()) >> 4;
        final int itemId = BuiltInRegistries.ITEM.getId(stack.getItem());
        final long newKey = packKey(subX, sectionY, subZ, itemId);
        final long oldKey = this.entityToKey.get(entityId);
        if (oldKey == newKey) {
            return;
        }
        if (oldKey != ABSENT_KEY) {
            this.unlinkFromBucket(oldKey, item);
        }
        ArrayList<ItemEntity> list = this.buckets.get(newKey);
        if (list == null) {
            list = new ArrayList<>(4);
            this.buckets.put(newKey, list);
        }
        if (list.size() < MAX_CANDIDATES_PER_BUCKET) {
            list.add(item);
            this.entityToKey.put(entityId, newKey);
        } else {
            this.entityToKey.remove(entityId);
        }
    }

    /**
     * Alias for {@link #updateCellIfMoved(ItemEntity)} when indexing a newly spawned item.
     */
    public void index(final ItemEntity item) {
        this.updateCellIfMoved(item);
    }

    /**
     * Removes {@code item} from the spatial hash, releasing all object references ({@code S-002}).
     */
    public void remove(final ItemEntity item) {
        if (item == null) {
            return;
        }
        final long oldKey = this.entityToKey.remove(item.getId());
        if (oldKey != ABSENT_KEY) {
            this.unlinkFromBucket(oldKey, item);
        }
    }

    /**
     * Collects mergeable neighbor candidates around {@code source} within the given horizontal and
     * vertical merge radius using a {@code 3x3} sub-cell probe, avoiding {@code EntityLookup} scans.
     */
    public void collectMergeCandidates(
        final ItemEntity source,
        final double radiusXZ,
        final double radiusY,
        final List<ItemEntity> out
    ) {
        final ItemStack srcStack = source.getItem();
        if (isUnmergeableOrFull(srcStack)) {
            return;
        }
        final double sx = source.getX();
        final double sy = source.getY();
        final double sz = source.getZ();
        final int centerSubX = Mth.floor(sx) >> 1;
        final int centerSubZ = Mth.floor(sz) >> 1;
        final int minSecY = Mth.floor(sy - radiusY) >> 4;
        final int maxSecY = Mth.floor(sy + radiusY) >> 4;
        final int itemId = BuiltInRegistries.ITEM.getId(srcStack.getItem());
        final net.minecraft.world.phys.AABB searchBox = source.getBoundingBox().inflate(radiusXZ, radiusY, radiusXZ);

        for (int secY = minSecY; secY <= maxSecY; secY++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final long key = packKey(centerSubX + dx, secY, centerSubZ + dz, itemId);
                    final ArrayList<ItemEntity> bucket = this.buckets.get(key);
                    if (bucket == null || bucket.isEmpty()) {
                        continue;
                    }
                    for (int i = bucket.size() - 1; i >= 0; i--) {
                        final ItemEntity candidate = bucket.get(i);
                        if (candidate == source) {
                            continue;
                        }
                        if (candidate.isRemoved() || !candidate.isAlive() || isUnmergeableOrFull(candidate.getItem())) {
                            this.swapRemove(bucket, i);
                            this.entityToKey.remove(candidate.getId());
                            continue;
                        }
                        if (candidate.pickupDelay == 32767 || candidate.age == -32768) {
                            continue;
                        }
                        if (!Objects.equals(source.target, candidate.target)) {
                            continue;
                        }
                        if (!searchBox.intersects(candidate.getBoundingBox())) {
                            continue;
                        }
                        if (ItemEntity.areMergable(srcStack, candidate.getItem())) {
                            out.add(candidate);
                        }
                    }
                    if (bucket.isEmpty()) {
                        this.buckets.remove(key);
                    }
                }
            }
        }
    }

    /**
     * Convenience lookup returning the first compatible merge candidate within vanilla merge bounds,
     * or {@code null} if none is present.
     */
    public @Nullable ItemEntity findMergeCandidate(final ItemEntity source, final double radiusXZ, final double radiusY) {
        final ItemStack srcStack = source.getItem();
        if (isUnmergeableOrFull(srcStack)) {
            return null;
        }
        final int centerSubX = Mth.floor(source.getX()) >> 1;
        final int centerSubZ = Mth.floor(source.getZ()) >> 1;
        final int minSecY = Mth.floor(source.getY() - radiusY) >> 4;
        final int maxSecY = Mth.floor(source.getY() + radiusY) >> 4;
        final int itemId = BuiltInRegistries.ITEM.getId(srcStack.getItem());
        final net.minecraft.world.phys.AABB searchBox = source.getBoundingBox().inflate(radiusXZ, radiusY, radiusXZ);

        for (int secY = minSecY; secY <= maxSecY; secY++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final long key = packKey(centerSubX + dx, secY, centerSubZ + dz, itemId);
                    final ArrayList<ItemEntity> bucket = this.buckets.get(key);
                    if (bucket == null || bucket.isEmpty()) {
                        continue;
                    }
                    for (int i = bucket.size() - 1; i >= 0; i--) {
                        final ItemEntity candidate = bucket.get(i);
                        if (candidate == source) {
                            continue;
                        }
                        if (candidate.isRemoved() || !candidate.isAlive() || isUnmergeableOrFull(candidate.getItem())) {
                            this.swapRemove(bucket, i);
                            this.entityToKey.remove(candidate.getId());
                            continue;
                        }
                        if (candidate.pickupDelay == 32767 || candidate.age == -32768) {
                            continue;
                        }
                        if (!Objects.equals(source.target, candidate.target)) {
                            continue;
                        }
                        if (searchBox.intersects(candidate.getBoundingBox())
                            && ItemEntity.areMergable(srcStack, candidate.getItem())) {
                            return candidate;
                        }
                    }
                    if (bucket.isEmpty()) {
                        this.buckets.remove(key);
                    }
                }
            }
        }
        return null;
    }

    /** Returns the number of currently indexed partial-stack item entities. */
    public int indexedCount() {
        return this.entityToKey.size();
    }

    /** Returns the number of active non-empty spatial buckets. */
    public int bucketCount() {
        return this.buckets.size();
    }

    /** Clears all bucket and entity references on region merge/split/reset ({@code S-002}). */
    public void clearForPool() {
        this.buckets.clear();
        this.entityToKey.clear();
    }

    private void unlinkFromBucket(final long key, final ItemEntity item) {
        final ArrayList<ItemEntity> bucket = this.buckets.get(key);
        if (bucket == null) {
            return;
        }
        for (int i = bucket.size() - 1; i >= 0; i--) {
            if (bucket.get(i) == item) {
                this.swapRemove(bucket, i);
                break;
            }
        }
        if (bucket.isEmpty()) {
            this.buckets.remove(key);
        }
    }

    private void swapRemove(final ArrayList<ItemEntity> list, final int idx) {
        final int last = list.size() - 1;
        if (idx != last) {
            list.set(idx, list.get(last));
        }
        list.remove(last);
    }
}
