package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.PoiChunk;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Region-thread-confined ({@code F-001}) zero-allocation primitive spatial index accelerating
 * villager {@link PoiManager} radius scans ({@code goldleaf-ADR-008}, {@code goldleaf-ADR-035}).
 *
 * <p>Replaces Moonrise's per-query 1,176-section 3D BFS ({@code LongArrayFIFOQueue} +
 * {@code LongOpenHashSet} + {@code Double2ObjectRBTreeMap} + per-section {@code ChunkHolderManager}
 * lookups) with flat per-chunk primitive buckets fenced by {@link PoiManager}'s monotonic
 * {@code poiStructureEpoch} and a region-local {@code localIndexEpoch} invalidated on region
 * merge/split ({@code DSN-2}). Because {@link PoiRecord} instances mutate {@code freeTickets}
 * in-place, live occupancy checks reflect ticket claim/release immediately without rebuilding
 * buckets.</p>
 *
 * <p>Preserves exact vanilla filter order, square/Euclidean bounds, and
 * {@code (distSqr, chunkZ, chunkX, sectionY)} tie-break ordering, failing closed to Moonrise
 * {@code PoiAccess} whenever any queried chunk falls outside the owning Folia region or the
 * local epoch changes ({@code S-001}, {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-035
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class RegionPoiSpatialIndex {

    private static final int MAX_FAST_NEAREST_RESULTS = 64;
    private static final int MAX_FAST_RANGE = 128;
    private static final int MAX_CACHED_CHUNKS = 8192;

    private static final ChunkPoiBucket EMPTY_BUCKET = new ChunkPoiBucket(
        new int[0], new int[0], new int[0], new int[0], new PoiRecord[0], 0
    );

    private static final AtomicLong TOTAL_QUERIES = new AtomicLong();
    private static final AtomicLong TOTAL_FAST_HITS = new AtomicLong();
    private static final AtomicLong TOTAL_BUCKET_BUILDS = new AtomicLong();
    private static final AtomicLong TOTAL_FAIL_CLOSED = new AtomicLong();

    static final class ChunkPoiBucket {
        final int[] xs;
        final int[] ys;
        final int[] zs;
        final int[] sectionYs;
        final PoiRecord[] records;
        final int count;

        ChunkPoiBucket(
            final int[] xs,
            final int[] ys,
            final int[] zs,
            final int[] sectionYs,
            final PoiRecord[] records,
            final int count
        ) {
            this.xs = xs;
            this.ys = ys;
            this.zs = zs;
            this.sectionYs = sectionYs;
            this.records = records;
            this.count = count;
        }
    }

    /**
     * Abstraction over chunk POI loading so Gate 1 unit tests can run differential parity checks
     * without spinning up a full {@link ServerLevel}.
     */
    interface ChunkSectionSource {
        int minSectionY();

        int maxSectionY();

        long structureEpoch();

        boolean ownsChunk(int chunkX, int chunkZ);

        @Nullable ChunkPoiBucket loadChunkBucket(int chunkX, int chunkZ, boolean load);
    }

    private long syncedStructureEpoch = Long.MIN_VALUE;
    private long localIndexEpoch = 1L;
    private final Long2ObjectOpenHashMap<ChunkPoiBucket> buckets = new Long2ObjectOpenHashMap<>(256);

    // Reusable top-K scratch arrays for findNearestPoiRecords (zero per-query allocation)
    private PoiRecord[] scratchRecords = new PoiRecord[MAX_FAST_NEAREST_RESULTS];
    private double[] scratchDistSq = new double[MAX_FAST_NEAREST_RESULTS];

    public static long totalQueries() {
        return TOTAL_QUERIES.get();
    }

    public static long totalFastHits() {
        return TOTAL_FAST_HITS.get();
    }

    public static long totalBucketBuilds() {
        return TOTAL_BUCKET_BUILDS.get();
    }

    public static long totalFailClosed() {
        return TOTAL_FAIL_CLOSED.get();
    }

    /**
     * Invalidates all cached chunk buckets and advances {@code localIndexEpoch} (called on Folia
     * region merge/split per {@code DSN-2} and {@code S-002}).
     */
    public void invalidateAll() {
        this.localIndexEpoch++;
        this.syncedStructureEpoch = Long.MIN_VALUE;
        this.buckets.clear();
    }

    public int cachedBucketCount() {
        return this.buckets.size();
    }

    /**
     * Accelerated drop-in for {@code PoiAccess#findNearestPoiRecords}. Returns {@code true} when
     * answered completely into {@code ret}, or {@code false} to fail closed to Moonrise BFS.
     */
    public boolean tryFindNearestPoiRecords(
        final PoiManager poiStorage,
        final Predicate<Holder<PoiType>> villagePlaceType,
        final @Nullable Predicate<BlockPos> positionPredicate,
        final BlockPos sourcePosition,
        final int range,
        final double maxDistanceSquared,
        final PoiManager.Occupancy occupancy,
        final boolean load,
        final int max,
        final List<PoiRecord> ret
    ) {
        if (max <= 0 || max > MAX_FAST_NEAREST_RESULTS || range < 0 || range > MAX_FAST_RANGE) {
            return false;
        }
        final ServerLevel world = poiStorage.moonrise$getWorld();
        final ChunkHolderManager holderManager =
            ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().chunkHolderManager;
        final int minSecY = WorldUtil.getMinSection(poiStorage.levelHeightAccessor);
        final int maxSecY = WorldUtil.getMaxSection(poiStorage.levelHeightAccessor);
        return this.tryFindNearestFromSource(
            new LiveChunkSectionSource(world, holderManager, poiStorage, minSecY, maxSecY),
            villagePlaceType,
            positionPredicate,
            sourcePosition,
            range,
            maxDistanceSquared,
            occupancy,
            load,
            max,
            ret
        );
    }

    /**
     * Accelerated drop-in for {@code PoiAccess#findAnyPoiRecords} (position-predicate overload).
     */
    public boolean tryFindAnyPoiRecords(
        final PoiManager poiStorage,
        final Predicate<Holder<PoiType>> villagePlaceType,
        final @Nullable Predicate<BlockPos> positionPredicate,
        final BlockPos sourcePosition,
        final int range,
        final double maxDistanceSqr,
        final PoiManager.Occupancy occupancy,
        final boolean load,
        final int max,
        final List<PoiRecord> ret
    ) {
        if (max <= 0 || range < 0 || range > MAX_FAST_RANGE) {
            return false;
        }
        final ServerLevel world = poiStorage.moonrise$getWorld();
        final ChunkHolderManager holderManager =
            ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().chunkHolderManager;
        final int minSecY = WorldUtil.getMinSection(poiStorage.levelHeightAccessor);
        final int maxSecY = WorldUtil.getMaxSection(poiStorage.levelHeightAccessor);
        return this.tryFindAnyFromSource(
            new LiveChunkSectionSource(world, holderManager, poiStorage, minSecY, maxSecY),
            villagePlaceType,
            positionPredicate,
            null,
            sourcePosition,
            range,
            maxDistanceSqr,
            occupancy,
            load,
            max,
            ret
        );
    }

    /**
     * Accelerated drop-in for {@code PoiAccess#findAnyPoiRecords} (type+position BiPredicate overload).
     */
    public boolean tryFindAnyPoiRecords(
        final PoiManager poiStorage,
        final Predicate<Holder<PoiType>> villagePlaceType,
        final @Nullable BiPredicate<Holder<PoiType>, BlockPos> positionPredicate,
        final BlockPos sourcePosition,
        final int range,
        final double maxDistanceSqr,
        final PoiManager.Occupancy occupancy,
        final boolean load,
        final int max,
        final List<PoiRecord> ret
    ) {
        if (max <= 0 || range < 0 || range > MAX_FAST_RANGE) {
            return false;
        }
        final ServerLevel world = poiStorage.moonrise$getWorld();
        final ChunkHolderManager holderManager =
            ((ChunkSystemServerLevel) world).moonrise$getChunkTaskScheduler().chunkHolderManager;
        final int minSecY = WorldUtil.getMinSection(poiStorage.levelHeightAccessor);
        final int maxSecY = WorldUtil.getMaxSection(poiStorage.levelHeightAccessor);
        return this.tryFindAnyFromSource(
            new LiveChunkSectionSource(world, holderManager, poiStorage, minSecY, maxSecY),
            villagePlaceType,
            null,
            positionPredicate,
            sourcePosition,
            range,
            maxDistanceSqr,
            occupancy,
            load,
            max,
            ret
        );
    }

    boolean tryFindNearestFromSource(
        final ChunkSectionSource source,
        final Predicate<Holder<PoiType>> villagePlaceType,
        final @Nullable Predicate<BlockPos> positionPredicate,
        final BlockPos sourcePosition,
        final int range,
        final double maxDistanceSquared,
        final PoiManager.Occupancy occupancy,
        final boolean load,
        final int max,
        final List<PoiRecord> ret
    ) {
        TOTAL_QUERIES.incrementAndGet();
        final int lowerX = Mth.floor(sourcePosition.getX() - range) >> 4;
        final int lowerZ = Mth.floor(sourcePosition.getZ() - range) >> 4;
        final int upperX = Mth.floor(sourcePosition.getX() + range) >> 4;
        final int upperZ = Mth.floor(sourcePosition.getZ() + range) >> 4;

        // Verify region ownership for the entire query footprint before touching buckets (F-001, S-004)
        for (int cz = lowerZ; cz <= upperZ; ++cz) {
            for (int cx = lowerX; cx <= upperX; ++cx) {
                if (!source.ownsChunk(cx, cz)) {
                    TOTAL_FAIL_CLOSED.incrementAndGet();
                    return false;
                }
            }
        }

        final long epochNow = source.structureEpoch();
        if (this.syncedStructureEpoch != epochNow) {
            this.buckets.clear();
            this.syncedStructureEpoch = epochNow;
        }
        final long startLocalEpoch = this.localIndexEpoch;

        final Predicate<? super PoiRecord> occupancyFilter = occupancy.getTest();
        final int sx = sourcePosition.getX();
        final int sz = sourcePosition.getZ();
        final PoiRecord[] topRecs = this.scratchRecords;
        final double[] topDist = this.scratchDistSq;
        int found = 0;

        // Iterate chunkZ asc -> chunkX asc -> sectionY asc (bucket order):
        // preserves exact vanilla tie-break ordering (distSqr, chunkZ, chunkX, sectionY) via stable insertion.
        outer:
        for (int cz = lowerZ; cz <= upperZ; ++cz) {
            for (int cx = lowerX; cx <= upperX; ++cx) {
                if (this.localIndexEpoch != startLocalEpoch) {
                    break outer;
                }
                final ChunkPoiBucket bucket = this.getOrBuildBucket(source, cx, cz, load);
                if (bucket == null || bucket.count == 0) {
                    continue;
                }
                final int count = bucket.count;
                final int[] xs = bucket.xs;
                final int[] zs = bucket.zs;
                final PoiRecord[] recs = bucket.records;
                for (int i = 0; i < count; ++i) {
                    final PoiRecord rec = recs[i];
                    if (!villagePlaceType.test(rec.getPoiType())) {
                        continue;
                    }
                    if (!occupancyFilter.test(rec)) {
                        continue;
                    }
                    final int px = xs[i];
                    final int pz = zs[i];
                    if (Math.abs(px - sx) > range || Math.abs(pz - sz) > range) {
                        continue;
                    }
                    final BlockPos poiPos = rec.getPos();
                    final double distSq = poiPos.distSqr(sourcePosition);
                    if (distSq > maxDistanceSquared) {
                        continue;
                    }
                    if (found == max && distSq >= topDist[found - 1]) {
                        // Already have `max` strictly closer or equal-distance earlier-order records
                        continue;
                    }
                    if (positionPredicate != null && !positionPredicate.test(poiPos)) {
                        if (this.localIndexEpoch != startLocalEpoch) {
                            break outer;
                        }
                        continue;
                    }
                    if (this.localIndexEpoch != startLocalEpoch) {
                        break outer;
                    }
                    // Stable insertion into sorted top-K buffer (strictly `<` keeps earlier (cz, cx, sy) on ties)
                    int pos = found < max ? found++ : found - 1;
                    while (pos > 0 && distSq < topDist[pos - 1]) {
                        topDist[pos] = topDist[pos - 1];
                        topRecs[pos] = topRecs[pos - 1];
                        pos--;
                    }
                    topDist[pos] = distSq;
                    topRecs[pos] = rec;
                }
            }
        }

        if (this.localIndexEpoch != startLocalEpoch || source.structureEpoch() != epochNow) {
            // Clear scratch refs before fail-closed fallback
            for (int i = 0; i < found; ++i) {
                topRecs[i] = null;
            }
            TOTAL_FAIL_CLOSED.incrementAndGet();
            return false;
        }

        for (int i = 0; i < found; ++i) {
            ret.add(topRecs[i]);
            topRecs[i] = null;
        }
        TOTAL_FAST_HITS.incrementAndGet();
        return true;
    }

    boolean tryFindAnyFromSource(
        final ChunkSectionSource source,
        final Predicate<Holder<PoiType>> villagePlaceType,
        final @Nullable Predicate<BlockPos> posPredicate,
        final @Nullable BiPredicate<Holder<PoiType>, BlockPos> biPredicate,
        final BlockPos sourcePosition,
        final int range,
        final double maxDistanceSqr,
        final PoiManager.Occupancy occupancy,
        final boolean load,
        final int max,
        final List<PoiRecord> ret
    ) {
        TOTAL_QUERIES.incrementAndGet();
        final int lowerX = Mth.floor(sourcePosition.getX() - range) >> 4;
        final int lowerY = Math.max(source.minSectionY(), Mth.floor(sourcePosition.getY() - range) >> 4);
        final int lowerZ = Mth.floor(sourcePosition.getZ() - range) >> 4;
        final int upperX = Mth.floor(sourcePosition.getX() + range) >> 4;
        final int upperY = Math.min(source.maxSectionY(), Mth.floor(sourcePosition.getY() + range) >> 4);
        final int upperZ = Mth.floor(sourcePosition.getZ() + range) >> 4;

        for (int cz = lowerZ; cz <= upperZ; ++cz) {
            for (int cx = lowerX; cx <= upperX; ++cx) {
                if (!source.ownsChunk(cx, cz)) {
                    TOTAL_FAIL_CLOSED.incrementAndGet();
                    return false;
                }
            }
        }

        final long epochNow = source.structureEpoch();
        if (this.syncedStructureEpoch != epochNow) {
            this.buckets.clear();
            this.syncedStructureEpoch = epochNow;
        }
        final long startLocalEpoch = this.localIndexEpoch;
        final int initialSize = ret.size();

        final Predicate<? super PoiRecord> occupancyFilter = occupancy.getTest();
        final int sx = sourcePosition.getX();
        final int sz = sourcePosition.getZ();
        int added = 0;

        outer:
        for (int cz = lowerZ; cz <= upperZ; ++cz) {
            for (int cx = lowerX; cx <= upperX; ++cx) {
                if (this.localIndexEpoch != startLocalEpoch) {
                    break outer;
                }
                final ChunkPoiBucket bucket = this.getOrBuildBucket(source, cx, cz, load);
                if (bucket == null || bucket.count == 0) {
                    continue;
                }
                final int count = bucket.count;
                final int[] xs = bucket.xs;
                final int[] zs = bucket.zs;
                final int[] sys = bucket.sectionYs;
                final PoiRecord[] recs = bucket.records;
                for (int i = 0; i < count; ++i) {
                    final int sy = sys[i];
                    if (sy < lowerY) {
                        continue;
                    }
                    if (sy > upperY) {
                        break; // sorted ascending by sectionY
                    }
                    final PoiRecord rec = recs[i];
                    if (!villagePlaceType.test(rec.getPoiType())) {
                        continue;
                    }
                    if (!occupancyFilter.test(rec)) {
                        continue;
                    }
                    if (Math.abs(xs[i] - sx) > range || Math.abs(zs[i] - sz) > range) {
                        continue;
                    }
                    final BlockPos poiPos = rec.getPos();
                    if (poiPos.distSqr(sourcePosition) > maxDistanceSqr) {
                        continue;
                    }
                    if (posPredicate != null && !posPredicate.test(poiPos)) {
                        continue;
                    }
                    if (biPredicate != null && !biPredicate.test(rec.getPoiType(), poiPos)) {
                        continue;
                    }
                    ret.add(rec);
                    if (++added >= max) {
                        break outer;
                    }
                }
            }
        }

        if (this.localIndexEpoch != startLocalEpoch || source.structureEpoch() != epochNow) {
            while (ret.size() > initialSize) {
                ret.remove(ret.size() - 1);
            }
            TOTAL_FAIL_CLOSED.incrementAndGet();
            return false;
        }

        TOTAL_FAST_HITS.incrementAndGet();
        return true;
    }

    private @Nullable ChunkPoiBucket getOrBuildBucket(
        final ChunkSectionSource source,
        final int chunkX,
        final int chunkZ,
        final boolean load
    ) {
        final long key = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final ChunkPoiBucket cached = this.buckets.get(key);
        if (cached != null) {
            return cached;
        }
        final ChunkPoiBucket built = source.loadChunkBucket(chunkX, chunkZ, load);
        if (built == null) {
            return null; // not loaded and load==false; do not cache missing unloaded chunk
        }
        if (this.buckets.size() >= MAX_CACHED_CHUNKS) {
            this.buckets.clear();
        }
        this.buckets.put(key, built);
        TOTAL_BUCKET_BUILDS.incrementAndGet();
        return built;
    }

    static ChunkPoiBucket buildBucketFromSections(
        final int minSecY,
        final int maxSecY,
        final java.util.function.IntFunction<@Nullable PoiSection> sectionByY
    ) {
        int total = 0;
        for (int sy = minSecY; sy <= maxSecY; ++sy) {
            final PoiSection sec = sectionByY.apply(sy);
            if (sec == null || sec.byType.isEmpty()) {
                continue;
            }
            for (final Set<PoiRecord> set : sec.byType.values()) {
                total += set.size();
            }
        }
        if (total == 0) {
            return EMPTY_BUCKET;
        }
        final int[] xs = new int[total];
        final int[] ys = new int[total];
        final int[] zs = new int[total];
        final int[] sys = new int[total];
        final PoiRecord[] recs = new PoiRecord[total];
        int idx = 0;
        for (int sy = minSecY; sy <= maxSecY; ++sy) {
            final PoiSection sec = sectionByY.apply(sy);
            if (sec == null || sec.byType.isEmpty()) {
                continue;
            }
            for (final Map.Entry<Holder<PoiType>, Set<PoiRecord>> entry : sec.byType.entrySet()) {
                for (final PoiRecord rec : entry.getValue()) {
                    final BlockPos p = rec.getPos();
                    xs[idx] = p.getX();
                    ys[idx] = p.getY();
                    zs[idx] = p.getZ();
                    sys[idx] = sy;
                    recs[idx] = rec;
                    idx++;
                }
            }
        }
        return new ChunkPoiBucket(xs, ys, zs, sys, recs, idx);
    }

    private static final class LiveChunkSectionSource implements ChunkSectionSource {
        private final ServerLevel world;
        private final ChunkHolderManager holderManager;
        private final PoiManager poiManager;
        private final int minSecY;
        private final int maxSecY;

        LiveChunkSectionSource(
            final ServerLevel world,
            final ChunkHolderManager holderManager,
            final PoiManager poiManager,
            final int minSecY,
            final int maxSecY
        ) {
            this.world = world;
            this.holderManager = holderManager;
            this.poiManager = poiManager;
            this.minSecY = minSecY;
            this.maxSecY = maxSecY;
        }

        @Override
        public int minSectionY() {
            return this.minSecY;
        }

        @Override
        public int maxSectionY() {
            return this.maxSecY;
        }

        @Override
        public long structureEpoch() {
            return this.poiManager.goldleaf$getPoiStructureEpoch();
        }

        @Override
        public boolean ownsChunk(final int chunkX, final int chunkZ) {
            return TickThread.isTickThreadFor(this.world, chunkX, chunkZ);
        }

        @Override
        public @Nullable ChunkPoiBucket loadChunkBucket(final int chunkX, final int chunkZ, final boolean load) {
            PoiChunk poiChunk = this.holderManager.getPoiChunkIfLoaded(chunkX, chunkZ, false);
            if (poiChunk != null) {
                if (!poiChunk.isLoaded()) {
                    poiChunk.load();
                }
                final PoiChunk resolved = poiChunk;
                return buildBucketFromSections(this.minSecY, this.maxSecY, resolved::getSection);
            }
            if (!load) {
                return null;
            }
            if (TickThread.isTickThread()) {
                // S-005: never park a Folia tick thread on blocking disk POI I/O.
                // If the block chunk is loaded, kick off an async POI load so subsequent ticks see it.
                if (this.world.getChunkIfLoadedImmediately(chunkX, chunkZ) != null) {
                    this.holderManager.schedulePoiChunkLoadAsync(chunkX, chunkZ);
                }
                return null;
            }
            poiChunk = this.holderManager.loadPoiChunk(chunkX, chunkZ);
            if (poiChunk == null) {
                return EMPTY_BUCKET;
            }
            final PoiChunk resolved = poiChunk;
            return buildBucketFromSections(this.minSecY, this.maxSecY, resolved::getSection);
        }
    }
}
