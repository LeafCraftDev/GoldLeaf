package dev.leafcraft.goldleaf.compute;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

/**
 * Per-region {@code O(1)} spatial hash accelerating {@link ExperienceOrb} merging
 * ({@code ExperienceOrb#scanForMerges} and {@code ExperienceOrb#tryMergeToExisting}) without
 * per-orb {@code Level#getEntities} AABB scans ({@code goldleaf-ADR-049}).
 *
 * <p>Buckets live experience orbs into {@code 2x2}-block horizontal sub-cells and 16-block
 * vertical sections keyed by packed {@code (subCellX, sectionY, subCellZ)}. Probes strictly
 * the overlapping sub-cells with exact vanilla AABB intersection and {@code (id, value)}
 * merge predicates ({@code S-001}).</p>
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} ({@code F-001}). All
 * references are cleared on entity removal, region merge/split, and {@code resetForPool}
 * ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class OrbMergeSpatialHash {

    private static final int MAX_CANDIDATES_PER_BUCKET = 128;
    private static final long ABSENT_KEY = Long.MIN_VALUE;

    private final Long2ObjectOpenHashMap<ArrayList<ExperienceOrb>> buckets = new Long2ObjectOpenHashMap<>(256);
    private final Int2LongOpenHashMap entityToKey = new Int2LongOpenHashMap(256);

    public OrbMergeSpatialHash() {
        this.entityToKey.defaultReturnValue(ABSENT_KEY);
    }

    /**
     * Packs a {@code 2x2}-block horizontal sub-cell coordinate and section Y into a key.
     */
    public static long packKey(final int subX, final int sectionY, final int subZ) {
        final long xPart = ((long) subX & 0x3FFFFFFL) << 38;
        final long zPart = ((long) subZ & 0x3FFFFFFL) << 12;
        final long yPart = (long) (sectionY + 64) & 0xFFFL;
        final long key = xPart | zPart | yPart;
        return key == ABSENT_KEY ? (key ^ 1L) : key;
    }

    /**
     * Indexes a newly spawned {@link ExperienceOrb} into its spatial bucket.
     */
    public void index(final ExperienceOrb orb) {
        this.updateCellIfMoved(orb);
    }

    /**
     * Updates {@code orb}'s spatial bucket if it moved to a new {@code 2x2} sub-cell or section,
     * or removes it if removed/dead.
     */
    public void updateCellIfMoved(final ExperienceOrb orb) {
        if (orb == null) {
            return;
        }
        if (orb.isRemoved() || !orb.isAlive()) {
            this.remove(orb);
            return;
        }
        final int entityId = orb.getId();
        final int subX = Mth.floor(orb.getX()) >> 1;
        final int subZ = Mth.floor(orb.getZ()) >> 1;
        final int sectionY = Mth.floor(orb.getY()) >> 4;
        final long newKey = packKey(subX, sectionY, subZ);
        final long oldKey = this.entityToKey.get(entityId);
        if (oldKey == newKey) {
            return;
        }
        if (oldKey != ABSENT_KEY) {
            this.unlinkFromBucket(oldKey, orb);
        }
        ArrayList<ExperienceOrb> list = this.buckets.get(newKey);
        if (list == null) {
            list = new ArrayList<>(4);
            this.buckets.put(newKey, list);
        }
        if (list.size() < MAX_CANDIDATES_PER_BUCKET) {
            list.add(orb);
            this.entityToKey.put(entityId, newKey);
        } else {
            this.entityToKey.remove(entityId);
        }
    }

    /**
     * Removes {@code orb} from its bucket and entity lookup map ({@code S-002}).
     */
    public void remove(final ExperienceOrb orb) {
        if (orb == null) {
            return;
        }
        final long key = this.entityToKey.remove(orb.getId());
        if (key != ABSENT_KEY) {
            this.unlinkFromBucket(key, orb);
        }
    }

    private void unlinkFromBucket(final long key, final ExperienceOrb orb) {
        final ArrayList<ExperienceOrb> list = this.buckets.get(key);
        if (list == null) {
            return;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) == orb) {
                final int last = list.size() - 1;
                if (i != last) {
                    list.set(i, list.get(last));
                }
                list.remove(last);
                break;
            }
        }
        if (list.isEmpty()) {
            this.buckets.remove(key);
        }
    }

    /**
     * Collects all live {@link ExperienceOrb} merge candidates whose bounding box intersects
     * {@code queryBox} (excluding {@code source}) matching vanilla {@code (id - otherId) % orbGroups == 0}
     * and identical XP value ({@code S-001}).
     */
    public void collectMergeCandidates(
        final ExperienceOrb source,
        final AABB queryBox,
        final int orbGroupsPerArea,
        final List<ExperienceOrb> out
    ) {
        if (source == null || source.isRemoved() || this.buckets.isEmpty()) {
            return;
        }
        final int sourceId = source.getId();
        final int sourceValue = source.getValue();
        final int minSubX = (Mth.floor(queryBox.minX) >> 1) - 1;
        final int maxSubX = (Mth.floor(queryBox.maxX) >> 1) + 1;
        final int minSubZ = (Mth.floor(queryBox.minZ) >> 1) - 1;
        final int maxSubZ = (Mth.floor(queryBox.maxZ) >> 1) + 1;
        final int minSecY = Mth.floor(queryBox.minY) >> 4;
        final int maxSecY = Mth.floor(queryBox.maxY) >> 4;

        for (int sy = minSecY; sy <= maxSecY; sy++) {
            for (int sz = minSubZ; sz <= maxSubZ; sz++) {
                for (int sx = minSubX; sx <= maxSubX; sx++) {
                    final ArrayList<ExperienceOrb> list = this.buckets.get(packKey(sx, sy, sz));
                    if (list == null || list.isEmpty()) {
                        continue;
                    }
                    for (int i = list.size() - 1; i >= 0; i--) {
                        final ExperienceOrb candidate = list.get(i);
                        if (candidate == null || candidate.isRemoved() || !candidate.isAlive()) {
                            final int last = list.size() - 1;
                            if (i != last) {
                                list.set(i, list.get(last));
                            }
                            list.remove(last);
                            if (candidate != null) {
                                this.entityToKey.remove(candidate.getId());
                            }
                            continue;
                        }
                        if (candidate == source) {
                            continue;
                        }
                        if (candidate.getValue() != sourceValue) {
                            continue;
                        }
                        if ((candidate.getId() - sourceId) % orbGroupsPerArea != 0) {
                            continue;
                        }
                        if (candidate.getBoundingBox().intersects(queryBox)) {
                            out.add(candidate);
                        }
                    }
                    if (list.isEmpty()) {
                        this.buckets.remove(packKey(sx, sy, sz));
                    }
                }
            }
        }
    }

    /**
     * Finds the first live {@link ExperienceOrb} intersecting {@code queryBox} eligible to absorb
     * a newly awarded orb of {@code value} in group {@code groupId} ({@code ExperienceOrb#tryMergeToExisting}).
     */
    public @Nullable ExperienceOrb findMergeTarget(
        final AABB queryBox,
        final int groupId,
        final int value,
        final int orbGroupsPerArea
    ) {
        if (this.buckets.isEmpty()) {
            return null;
        }
        final int minSubX = (Mth.floor(queryBox.minX) >> 1) - 1;
        final int maxSubX = (Mth.floor(queryBox.maxX) >> 1) + 1;
        final int minSubZ = (Mth.floor(queryBox.minZ) >> 1) - 1;
        final int maxSubZ = (Mth.floor(queryBox.maxZ) >> 1) + 1;
        final int minSecY = Mth.floor(queryBox.minY) >> 4;
        final int maxSecY = Mth.floor(queryBox.maxY) >> 4;

        for (int sy = minSecY; sy <= maxSecY; sy++) {
            for (int sz = minSubZ; sz <= maxSubZ; sz++) {
                for (int sx = minSubX; sx <= maxSubX; sx++) {
                    final ArrayList<ExperienceOrb> list = this.buckets.get(packKey(sx, sy, sz));
                    if (list == null || list.isEmpty()) {
                        continue;
                    }
                    for (int i = list.size() - 1; i >= 0; i--) {
                        final ExperienceOrb candidate = list.get(i);
                        if (candidate == null || candidate.isRemoved() || !candidate.isAlive()) {
                            final int last = list.size() - 1;
                            if (i != last) {
                                list.set(i, list.get(last));
                            }
                            list.remove(last);
                            if (candidate != null) {
                                this.entityToKey.remove(candidate.getId());
                            }
                            continue;
                        }
                        if (candidate.getValue() != value) {
                            continue;
                        }
                        if ((candidate.getId() - groupId) % orbGroupsPerArea != 0) {
                            continue;
                        }
                        if (candidate.getBoundingBox().intersects(queryBox)) {
                            return candidate;
                        }
                    }
                    if (list.isEmpty()) {
                        this.buckets.remove(packKey(sx, sy, sz));
                    }
                }
            }
        }
        return null;
    }

    /** Returns total indexed live orbs currently tracked by this region hash. */
    public int size() {
        return this.entityToKey.size();
    }

    /** Clears all buckets and entity references on region merge/split/reset ({@code S-002}). */
    public void clearForPool() {
        this.buckets.clear();
        this.entityToKey.clear();
        if (this.buckets.size() == 0) {
            this.buckets.trim(256);
            this.entityToKey.trim(256);
        }
    }
}
