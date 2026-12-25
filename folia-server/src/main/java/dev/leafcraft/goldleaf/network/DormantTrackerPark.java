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
        long savedPlayerFingerprint;
        boolean hadViewers;
        boolean stormRangeClamped;
        final ArrayList<Entity> entities = new ArrayList<>(16);

        ChunkBucket(
            final NearbyPlayers.TrackedChunk trackedChunk,
            final long savedUpdateCount,
            final boolean hadViewers,
            final boolean stormRangeClamped,
            final long savedPlayerFingerprint
        ) {
            this.trackedChunk = trackedChunk;
            this.savedUpdateCount = savedUpdateCount;
            this.hadViewers = hadViewers;
            this.stormRangeClamped = stormRangeClamped;
            this.savedPlayerFingerprint = savedPlayerFingerprint;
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
        return this.park(worldData, entity, chunkKey, trackedChunk, savedUpdateCount, false, 0L);
    }

    /**
     * Parks {@code entity} into {@code chunkKey}'s bucket. When {@code stormRangeClamped} is
     * {@code true}, the bucket tracks {@code savedPlayerFingerprint} so clamped storm items stay
     * off {@code trackerEntities} while viewers are stationary and refresh on the 20-tick stride
     * when players move or cross chunk borders ({@code goldleaf-ADR-051}, {@code S-001}).
     */
    public boolean park(
        final RegionizedWorldData worldData,
        final Entity entity,
        final long chunkKey,
        final NearbyPlayers.TrackedChunk trackedChunk,
        final long savedUpdateCount,
        final boolean stormRangeClamped,
        final long savedPlayerFingerprint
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
        final var viewersAtPark = trackedChunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        final boolean hasViewersAtPark = viewersAtPark != null && viewersAtPark.size() > 0;
        ChunkBucket bucket = this.buckets.get(chunkKey);
        if (bucket == null) {
            bucket = new ChunkBucket(trackedChunk, savedUpdateCount, hasViewersAtPark, stormRangeClamped, savedPlayerFingerprint);
            this.buckets.put(chunkKey, bucket);
        } else {
            bucket.trackedChunk = trackedChunk;
            bucket.savedUpdateCount = savedUpdateCount;
            bucket.hadViewers = hasViewersAtPark;
            if (stormRangeClamped) {
                bucket.stormRangeClamped = true;
                bucket.savedPlayerFingerprint = savedPlayerFingerprint;
            }
        }
        bucket.entities.add(entity);
        this.entityIdToChunk.put(eid, chunkKey);
        this.parkedCount++;
        return true;
    }

    private static final int STORM_UNPARK_STRIDE_TICKS = 20;

    /**
     * Scans parked chunks in {@code O(chunks)} time and unparks every chunk whose viewer list
     * mutated ({@code getUpdateCount() != savedUpdateCount}) back onto {@code worldData.trackerEntities}.
     */
    public int unparkDirtyChunks(final RegionizedWorldData worldData) {
        return this.unparkDirtyChunks(worldData, 0L, 0);
    }

    /**
     * Scans parked chunks in {@code O(chunks)} time. Non-storm buckets ({@code size < stormThreshold})
     * and viewer-presence transitions ({@code 0 <-> >0}) unpark immediately; active storm buckets
     * ({@code stormThreshold > 0 && size >= stormThreshold}) stride unparks to every
     * {@value #STORM_UNPARK_STRIDE_TICKS} ticks, matching {@link TrackerEntityStormGovernor}'s
     * cosmetic refresh cadence so single-player chunk-border crossings do not unpark tens of
     * thousands of dormant items every tick ({@code goldleaf-ADR-051}, {@code S-001}).
     */
    public int unparkDirtyChunks(
        final RegionizedWorldData worldData,
        final long trackerTickId,
        final int stormThreshold
    ) {
        return this.unparkDirtyChunks(worldData, trackerTickId, stormThreshold, 0L);
    }

    /**
     * Scans parked chunks in {@code O(chunks)} time, unparking dirty verified chunks immediately
     * (or on the 20-tick cosmetic stride for storm buckets) and refreshing storm-range-clamped
     * buckets on the 20-tick stride whenever viewer count or {@code playerFingerprint} mutated.
     */
    public int unparkDirtyChunks(
        final RegionizedWorldData worldData,
        final long trackerTickId,
        final int stormThreshold,
        final long playerFingerprint
    ) {
        if (this.parkedCount == 0) {
            return 0;
        }
        int unparked = 0;
        final ObjectIterator<Long2ObjectMap.Entry<ChunkBucket>> it = this.buckets.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            final Long2ObjectMap.Entry<ChunkBucket> entry = it.next();
            final ChunkBucket bucket = entry.getValue();
            final boolean viewMutated = bucket.trackedChunk.goldleaf$getViewDistanceUpdateCount() != bucket.savedUpdateCount;
            final boolean stormMoved = bucket.stormRangeClamped && playerFingerprint != bucket.savedPlayerFingerprint;
            if (viewMutated || stormMoved) {
                final ArrayList<Entity> list = bucket.entities;
                final int bucketSize = list.size();
                if (bucket.stormRangeClamped || (stormThreshold > 0 && bucketSize >= stormThreshold)) {
                    final var viewers = bucket.trackedChunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
                    final boolean hasViewers = viewers != null && viewers.size() > 0;
                    final long chunkKey = entry.getLongKey();
                    if (hasViewers && bucket.hadViewers && ((trackerTickId + chunkKey) % STORM_UNPARK_STRIDE_TICKS) != 0L) {
                        continue;
                    }
                }
                for (int i = 0; i < bucketSize; i++) {
                    final Entity e = list.get(i);
                    this.entityIdToChunk.remove(e.getId());
                    if (!e.isRemoved()) {
                        worldData.trackerEntities.add(e);
                    }
                    unparked++;
                }
                this.parkedCount -= bucketSize;
                list.clear();
                it.remove();
            }
        }
        return unparked;
    }

    /** Computes a fast position fingerprint over local players so stationary storm viewers keep buckets parked. */
    public static long computePlayerPositionFingerprint(final java.util.List<net.minecraft.server.level.ServerPlayer> players) {
        final int n = players.size();
        long h = 0x9E3779B97F4A7C15L ^ n;
        for (int i = 0; i < n; i++) {
            final net.minecraft.server.level.ServerPlayer p = players.get(i);
            if (p == null || p.isSpectator()) {
                continue;
            }
            final long bx = (long) (p.getBlockX() >> 1);
            final long bz = (long) (p.getBlockZ() >> 1);
            h = Long.rotateLeft(h ^ (bx * 0xBF58476D1CE4E5B9L) ^ (bz * 0x94D049BB133111EBL), 13);
        }
        return h;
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
