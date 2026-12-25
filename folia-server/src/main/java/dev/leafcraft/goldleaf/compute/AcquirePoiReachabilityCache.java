package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Region-thread-confined ({@code F-001}) bounded negative POI reachability cache for
 * {@link net.minecraft.world.entity.ai.behavior.AcquirePoi}.
 *
 * <p>When a villager in {@code 4x4x4} sub-section cell {@code (cx, cy, cz)} proves via
 * {@code PathFinder} that a distant POI ({@code distSq > 36}) is unreachable, other villagers in
 * the same cell skip re-running identical 48-block multi-target {@code A*} searches to that POI
 * for a short TTL (default {@code 80} ticks = 4 seconds) fenced by:
 * <ol>
 *   <li>the {@link LevelChunkSection#paper$getSectionEpoch()} values across the entire loaded
 *       chunk/section corridor between {@code mobPos} and {@code poiPos}, and</li>
 *   <li>a region-local {@code 4x4}-chunk ({@code 64x64}-block) {@code superCellEpochs} mutation
 *       counter incremented in {@code O(1)} on every {@code LevelChunk#setBlockState} via
 *       {@link #onChunkMutated(int, int)}, sampled over the {@code 3x3} super-cell neighborhood
 *       around {@code mobPos} ({@code >= 64} blocks in every direction, strictly enclosing
 *       {@code AcquirePoi.SCAN_RANGE = 48} plus detour paths).</li>
 * </ol>
 * POIs within 6 blocks bypass the cache completely so 1x1 trading halls and iron farms bind
 * immediately ({@code REQ-GL-PARITY-001}, {@code goldleaf-ADR-008}, {@code goldleaf-ADR-035}).</p>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-035
 * @trace REQ-GL-PARITY-001, F-001, S-002, S-005
 */
@NullMarked
public final class AcquirePoiReachabilityCache {

    static final int CAPACITY = 2048;
    private static final int MASK = CAPACITY - 1;
    static final double PROXIMITY_BYPASS_DIST_SQ = 36.0D;
    private static final int SUPER_CELL_GRID_MASK = 0xF;
    private static final int SUPER_CELL_BUCKETS = 256; // 16x16 grid of 4x4-chunk (64x64-block) super-cells
    private static final int MAX_CORRIDOR_CHUNK_SPAN = 5;
    static final long INVALID_EPOCH_FINGERPRINT = Long.MIN_VALUE;

    private static final AtomicLong TOTAL_HITS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_STORES = new AtomicLong(0L);

    private final int[] superCellEpochs = new int[SUPER_CELL_BUCKETS];
    private long @Nullable [] sectionKeys;
    private long @Nullable [] poiKeys;
    private long @Nullable [] expiryTicks;
    private long @Nullable [] epochFingerprints;

    public static long totalHits() {
        return TOTAL_HITS.get();
    }

    public static long totalStores() {
        return TOTAL_STORES.get();
    }

    public static boolean isEnabled() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.entities != null) {
            return cfg.entities.cacheUnreachableVillagerPois;
        }
        return true;
    }

    public static int configuredTtlTicks() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.entities != null && cfg.entities.advanced != null) {
            final int ttl = cfg.entities.advanced.unreachablePoiCacheTtlTicks;
            return Math.max(20, Math.min(400, ttl));
        }
        return 80;
    }

    /**
     * Records an {@code O(1)} region-local block-mutation epoch bump for chunk {@code (chunkX, chunkZ)}
     * so any cached unreachable POI whose {@code 48}-block pathfinding neighborhood overlaps this
     * {@code 4x4}-chunk super-cell invalidates immediately on the next query ({@code F-001}).
     */
    public void onChunkMutated(final int chunkX, final int chunkZ) {
        final int sx = (chunkX >> 2) & SUPER_CELL_GRID_MASK;
        final int sz = (chunkZ >> 2) & SUPER_CELL_GRID_MASK;
        this.superCellEpochs[(sz << 4) | sx]++;
    }

    public boolean isNegativelyCached(final BlockPos mobPos, final BlockPos poiPos, final long gameTime) {
        if (!isEnabled()) {
            return false;
        }
        return isNegativelyCachedUnchecked(mobPos, poiPos, gameTime, this.neighborhoodSuperCellDigest(mobPos, poiPos));
    }

    public boolean isNegativelyCached(
        final ServerLevel level,
        final BlockPos mobPos,
        final BlockPos poiPos,
        final long gameTime
    ) {
        if (!isEnabled()) {
            return false;
        }
        final long fingerprint = this.computeCorridorEpochFingerprint(level, mobPos, poiPos);
        if (fingerprint == INVALID_EPOCH_FINGERPRINT) {
            return false;
        }
        return isNegativelyCachedUnchecked(mobPos, poiPos, gameTime, fingerprint);
    }

    boolean isNegativelyCachedUnchecked(final BlockPos mobPos, final BlockPos poiPos, final long gameTime) {
        return isNegativelyCachedUnchecked(mobPos, poiPos, gameTime, this.neighborhoodSuperCellDigest(mobPos, poiPos));
    }

    boolean isNegativelyCachedUnchecked(
        final BlockPos mobPos,
        final BlockPos poiPos,
        final long gameTime,
        final long epochFingerprint
    ) {
        if (mobPos.distSqr(poiPos) <= PROXIMITY_BYPASS_DIST_SQ) {
            return false;
        }
        final long[] secs = this.sectionKeys;
        final long[] epochs = this.epochFingerprints;
        if (secs == null || epochs == null) {
            return false;
        }
        final long cellKey = packCellKey(mobPos);
        final long poiKey = poiPos.asLong();
        final int slot = slotOf(cellKey, poiKey);
        if (secs[slot] == cellKey
            && this.poiKeys[slot] == poiKey
            && epochs[slot] == epochFingerprint
            && gameTime < this.expiryTicks[slot]) {
            TOTAL_HITS.incrementAndGet();
            return true;
        }
        return false;
    }

    public void recordUnreachable(final BlockPos mobPos, final BlockPos poiPos, final long gameTime) {
        if (!isEnabled()) {
            return;
        }
        recordUnreachableWithTtl(mobPos, poiPos, gameTime, configuredTtlTicks(), this.neighborhoodSuperCellDigest(mobPos, poiPos));
    }

    public void recordUnreachable(
        final ServerLevel level,
        final BlockPos mobPos,
        final BlockPos poiPos,
        final long gameTime
    ) {
        if (!isEnabled()) {
            return;
        }
        final long fingerprint = this.computeCorridorEpochFingerprint(level, mobPos, poiPos);
        if (fingerprint == INVALID_EPOCH_FINGERPRINT) {
            return;
        }
        recordUnreachableWithTtl(mobPos, poiPos, gameTime, configuredTtlTicks(), fingerprint);
    }

    void recordUnreachableWithTtl(
        final BlockPos mobPos,
        final BlockPos poiPos,
        final long gameTime,
        final int ttlTicks
    ) {
        recordUnreachableWithTtl(mobPos, poiPos, gameTime, ttlTicks, this.neighborhoodSuperCellDigest(mobPos, poiPos));
    }

    void recordUnreachableWithTtl(
        final BlockPos mobPos,
        final BlockPos poiPos,
        final long gameTime,
        final int ttlTicks,
        final long epochFingerprint
    ) {
        if (mobPos.distSqr(poiPos) <= PROXIMITY_BYPASS_DIST_SQ || ttlTicks <= 0) {
            return;
        }
        long[] secs = this.sectionKeys;
        if (secs == null) {
            secs = new long[CAPACITY];
            this.sectionKeys = secs;
            this.poiKeys = new long[CAPACITY];
            this.expiryTicks = new long[CAPACITY];
            this.epochFingerprints = new long[CAPACITY];
        }
        final long cellKey = packCellKey(mobPos);
        final long poiKey = poiPos.asLong();
        final int slot = slotOf(cellKey, poiKey);
        secs[slot] = cellKey;
        this.poiKeys[slot] = poiKey;
        this.expiryTicks[slot] = gameTime + jitteredTtl(cellKey, poiKey, ttlTicks);
        this.epochFingerprints[slot] = epochFingerprint;
        TOTAL_STORES.incrementAndGet();
    }

    public void clear() {
        this.sectionKeys = null;
        this.poiKeys = null;
        this.expiryTicks = null;
        this.epochFingerprints = null;
    }

    static long packCellKey(final BlockPos pos) {
        final long cx = (long) (pos.getX() >> 2) & 0x7FFFFFL;
        final long cz = (long) (pos.getZ() >> 2) & 0x7FFFFFL;
        final long cy = (long) (pos.getY() >> 2) & 0x3FFFFL;
        return (cx << 41) | (cz << 18) | cy;
    }

    static long packEpochFingerprint(final int mobSectionEpoch, final int poiSectionEpoch) {
        return (((long) mobSectionEpoch) << 32) | (poiSectionEpoch & 0xFFFF_FFFFL);
    }

    /**
     * Computes a 64-bit digest over the {@code 3x3} {@code 64x64}-block super-cell neighborhood
     * centered on {@code mobPos} (strictly covering {@code >= 64} blocks in every horizontal
     * direction, including detour routes behind the villager) plus {@code poiPos}'s super-cell.
     */
    long neighborhoodSuperCellDigest(final BlockPos mobPos, final BlockPos poiPos) {
        final int mobSx = mobPos.getX() >> 6;
        final int mobSz = mobPos.getZ() >> 6;
        long h = 0x517CC1B727220A95L;
        for (int dz = -1; dz <= 1; dz++) {
            final int row = ((mobSz + dz) & SUPER_CELL_GRID_MASK) << 4;
            for (int dx = -1; dx <= 1; dx++) {
                final int epoch = this.superCellEpochs[row | ((mobSx + dx) & SUPER_CELL_GRID_MASK)];
                h = mixEpoch(h, epoch);
            }
        }
        final int poiSx = poiPos.getX() >> 6;
        final int poiSz = poiPos.getZ() >> 6;
        if (Math.abs(poiSx - mobSx) > 1 || Math.abs(poiSz - mobSz) > 1) {
            final int poiBucket = ((poiSz & SUPER_CELL_GRID_MASK) << 4) | (poiSx & SUPER_CELL_GRID_MASK);
            h = mixEpoch(h, this.superCellEpochs[poiBucket]);
        }
        return h == INVALID_EPOCH_FINGERPRINT ? 1L : h;
    }

    /**
     * Computes a lossless epoch fingerprint combining endpoint and intermediate corridor
     * {@link LevelChunkSection#paper$getSectionEpoch()} values with the region-local
     * {@link #neighborhoodSuperCellDigest(BlockPos, BlockPos)}. Returns
     * {@link #INVALID_EPOCH_FINGERPRINT} fail-closed if any corridor chunk is unloaded.
     */
    long computeCorridorEpochFingerprint(
        final ServerLevel level,
        final BlockPos mobPos,
        final BlockPos poiPos
    ) {
        final LevelChunkSection mobSection = getLoadedSection(level, mobPos);
        final LevelChunkSection poiSection = getLoadedSection(level, poiPos);
        if (mobSection == null || poiSection == null) {
            return INVALID_EPOCH_FINGERPRINT;
        }
        final int mobCx = mobPos.getX() >> 4;
        final int mobCz = mobPos.getZ() >> 4;
        final int poiCx = poiPos.getX() >> 4;
        final int poiCz = poiPos.getZ() >> 4;
        final int minCx = Math.min(mobCx, poiCx);
        final int maxCx = Math.max(mobCx, poiCx);
        final int minCz = Math.min(mobCz, poiCz);
        final int maxCz = Math.max(mobCz, poiCz);
        if ((maxCx - minCx) > MAX_CORRIDOR_CHUNK_SPAN || (maxCz - minCz) > MAX_CORRIDOR_CHUNK_SPAN) {
            return INVALID_EPOCH_FINGERPRINT;
        }
        final int mobSy = level.getSectionIndex(mobPos.getY());
        final int poiSy = level.getSectionIndex(poiPos.getY());
        final int minSy = Math.max(0, Math.min(mobSy, poiSy) - 1);
        final int maxSy = Math.max(mobSy, poiSy) + 1;

        long h = packEpochFingerprint(mobSection.paper$getSectionEpoch(), poiSection.paper$getSectionEpoch());
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                final LevelChunk chunk = level.getChunkIfLoaded(cx, cz);
                if (chunk == null) {
                    return INVALID_EPOCH_FINGERPRINT;
                }
                final LevelChunkSection[] sections = chunk.getSections();
                final int hi = Math.min(maxSy, sections.length - 1);
                for (int sy = minSy; sy <= hi; sy++) {
                    final LevelChunkSection sec = sections[sy];
                    h = mixEpoch(h, sec != null ? sec.paper$getSectionEpoch() : 0);
                }
            }
        }
        h ^= this.neighborhoodSuperCellDigest(mobPos, poiPos);
        h ^= (h >>> 33);
        h *= 0xFF51AFD7ED558CCDL;
        h ^= (h >>> 33);
        return h == INVALID_EPOCH_FINGERPRINT ? 1L : h;
    }

    private static long mixEpoch(long h, final int epoch) {
        h ^= (epoch & 0xFFFF_FFFFL) + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
        return h;
    }

    private static @Nullable LevelChunkSection getLoadedSection(final ServerLevel level, final BlockPos pos) {
        final LevelChunk chunk = level.getChunkIfLoaded(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return null;
        }
        final int sectionIdx = level.getSectionIndex(pos.getY());
        final LevelChunkSection[] sections = chunk.getSections();
        if (sectionIdx < 0 || sectionIdx >= sections.length) {
            return null;
        }
        return sections[sectionIdx];
    }

    static int jitteredTtl(final long secKey, final long poiKey, final int baseTtl) {
        final int span = baseTtl >>> 2; // +/- 25% deterministic jitter to prevent synchronized expiry waves
        if (span <= 0) {
            return Math.max(1, baseTtl);
        }
        long h = (secKey * 0xBF58476D1CE4E5B9L) ^ (poiKey * 0x94D049BB133111EBL);
        h ^= (h >>> 31);
        h *= 0x9E3779B97F4A7C15L;
        h ^= (h >>> 27);
        final int range = (span << 1) + 1;
        final int offset = (int) ((h & 0x7FFFFFFFL) % range) - span;
        return Math.max(1, baseTtl + offset);
    }

    private static int slotOf(final long secKey, final long poiKey) {
        long h = (secKey * 0x9E3779B97F4A7C15L) ^ (poiKey * 0xBF58476D1CE4E5B9L);
        h ^= (h >>> 30);
        h *= 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 27);
        return (int) h & MASK;
    }
}
