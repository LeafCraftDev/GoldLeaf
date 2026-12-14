package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.ArrayList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;

/**
 * Per-region chunk-indexed parking bay for stationary dormant entities in
 * {@code ChunkMap.newTrackerTick()} ({@code goldleaf-ADR-049}, {@code goldleaf-ADR-051}).
 *
 * <p>When a dormant entity's {@code TrackedEntity} has no pending pairing and matches its
 * {@code TrackedChunk.getUpdateCount()}, parking it out of {@code RegionizedWorldData.trackerEntities}
 * reduces steady-state tracker tick cost from {@code O(E_dormant)} per tick to {@code O(chunks)}
 * (one {@code getUpdateCount()} check per chunk). Any chunk viewer change, entity wakeup,
 * entity removal, or region merge/split deterministically unparks affected entities back onto
 * {@code trackerEntities} ({@code S-001}, {@code S-002}).</p>
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} ({@code F-001}).</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-051, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class DormantTrackerPark {

    private static final long ABSENT_CHUNK = Long.MIN_VALUE;

    private static final class ChunkBucket {
        NearbyPlayers.TrackedChunk trackedChunk;
        long savedUpdateCount;
        final ArrayList<Entity> entities = new ArrayList<>(16);

        ChunkBucket(final NearbyPlayers.TrackedChunk trackedChunk, final long savedUpdateCount) {
            this.trackedChunk = trackedChunk;
            this.savedUpdateCount = savedUpdateCount;
        }
    }

    private final Long2ObjectOpenHashMap<ChunkBucket> buckets = new Long2ObjectOpenHashMap<>(32);
    private final Int2LongOpenHashMap entityIdToChunk = new Int2LongOpenHashMap(256);
    private int parkedCount;

    public DormantTrackerPark() {
        this.entityIdToChunk.defaultReturnValue(ABSENT_CHUNK);
    }

    /**
     * Parks a verified stationary dormant entity out of {@code worldData.trackerEntities}.
     */
    public boolean park(
        final RegionizedWorldData worldData,
        final Entity entity,
        final long chunkKey,
        final NearbyPlayers.TrackedChunk trackedChunk,
        final long savedUpdateCount
    ) {
        if (entity == null || trackedChunk == null) {
            return false;
        }
        final int eid = entity.getId();
        if (this.entityIdToChunk.get(eid) != ABSENT_CHUNK) {
            return false;
        }
        if (!worldData.trackerEntities.remove(entity)) {
            return false;
        }
        ChunkBucket bucket = this.buckets.get(chunkKey);
        if (bucket == null) {
            bucket = new ChunkBucket(trackedChunk, savedUpdateCount);
            this.buckets.put(chunkKey, bucket);
        } else {
            bucket.trackedChunk = trackedChunk;
            bucket.savedUpdateCount = savedUpdateCount;
        }
        bucket.entities.add(entity);
        this.entityIdToChunk.put(eid, chunkKey);
        this.parkedCount++;
        return true;
    }

    /**
     * Scans parked chunks in {@code O(chunks)} time and unparks every chunk whose viewer list
     * mutated ({@code getUpdateCount() != savedUpdateCount}) back onto {@code worldData.trackerEntities}.
     */
    public int unparkDirtyChunks(final RegionizedWorldData worldData) {
        if (this.parkedCount == 0) {
            return 0;
        }
        int unparked = 0;
        final ObjectIterator<Long2ObjectMap.Entry<ChunkBucket>> it = this.buckets.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            final Long2ObjectMap.Entry<ChunkBucket> entry = it.next();
            final ChunkBucket bucket = entry.getValue();
            if (bucket.trackedChunk.goldleaf$getViewDistanceUpdateCount() != bucket.savedUpdateCount) {
                final ArrayList<Entity> list = bucket.entities;
                for (int i = 0, n = list.size(); i < n; i++) {
                    final Entity e = list.get(i);
                    this.entityIdToChunk.remove(e.getId());
                    if (!e.isRemoved()) {
                        worldData.trackerEntities.add(e);
                    }
                    unparked++;
                }
                this.parkedCount -= list.size();
                list.clear();
                it.remove();
            }
        }
        return unparked;
    }

    /**
     * Immediately unparks {@code entity} (on wakeup or dirty metadata) back onto {@code trackerEntities}.
     */
    public void unparkEntity(final RegionizedWorldData worldData, final Entity entity, final boolean reAddToTracker) {
        if (entity == null || this.parkedCount == 0) {
            return;
        }
        final int eid = entity.getId();
        final long chunkKey = this.entityIdToChunk.remove(eid);
        if (chunkKey == ABSENT_CHUNK) {
            return;
        }
        final ChunkBucket bucket = this.buckets.get(chunkKey);
        if (bucket != null) {
            final ArrayList<Entity> list = bucket.entities;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i) == entity) {
                    final int last = list.size() - 1;
                    if (i != last) {
                        list.set(i, list.get(last));
                    }
                    list.remove(last);
                    this.parkedCount--;
                    break;
                }
            }
            if (list.isEmpty()) {
                this.buckets.remove(chunkKey);
            }
        }
        if (reAddToTracker && !entity.isRemoved()) {
            worldData.trackerEntities.add(entity);
        }
    }

    /** Returns the number of currently parked dormant entities in {@code chunkKey} in {@code O(1)}. */
    public int parkedCountInChunk(final long chunkKey) {
        final ChunkBucket b = this.buckets.get(chunkKey);
        return b == null ? 0 : b.entities.size();
    }

    /** Returns total parked dormant entities across all chunks in this region. */
    public int totalParkedCount() {
        return this.parkedCount;
    }

    /** Unparks all entities into {@code into.trackerEntities} (used on region merge, {@code S-002}). */
    public void unparkAllInto(final RegionizedWorldData into) {
        if (this.parkedCount == 0) {
            this.clear();
            return;
        }
        for (final ChunkBucket bucket : this.buckets.values()) {
            final ArrayList<Entity> list = bucket.entities;
            for (int i = 0, n = list.size(); i < n; i++) {
                final Entity e = list.get(i);
                if (!e.isRemoved()) {
                    into.trackerEntities.add(e);
                }
            }
        }
        this.clear();
    }

    /** Unparks all entities into their destination regions on region split ({@code S-002}). */
    public void unparkAllOnSplit(
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
    ) {
        if (this.parkedCount == 0) {
            this.clear();
            return;
        }
        for (final ChunkBucket bucket : this.buckets.values()) {
            final ArrayList<Entity> list = bucket.entities;
            for (int i = 0, n = list.size(); i < n; i++) {
                final Entity e = list.get(i);
                if (!e.isRemoved()) {
                    final ChunkPos pos = e.chunkPosition();
                    final long rKey = CoordinateUtils.getChunkKey(
                        pos.x() >> chunkToRegionShift,
                        pos.z() >> chunkToRegionShift
                    );
                    final RegionizedWorldData into = regionToData.get(rKey);
                    if (into != null) {
                        into.trackerEntities.add(e);
                    }
                }
            }
        }
        this.clear();
    }

    /** Clears all references on split/reset/destroy ({@code S-002}). */
    public void clear() {
        this.buckets.clear();
        this.entityIdToChunk.clear();
        this.parkedCount = 0;
    }
}
