package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Region-thread-confined ({@code F-001}) bounded negative POI reachability cache for
 * {@link net.minecraft.world.entity.ai.behavior.AcquirePoi}.
 *
 * <p>When a villager in chunk section {@code (sx, sy, sz)} proves via {@code PathFinder} that a
 * distant POI ({@code distSq > 36}) is unreachable, other villagers in the same section skip
 * re-running identical 48-block multi-target {@code A*} searches to that POI for a short TTL
 * (default {@code 80} ticks = 4 seconds). POIs within 6 blocks bypass the cache completely so
 * 1x1 trading halls and iron farms bind immediately ({@code goldleaf-ADR-008}, {@code goldleaf-ADR-035}).</p>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-035
 * @trace F-001, S-002, S-005
 */
@NullMarked
public final class AcquirePoiReachabilityCache {

    static final int CAPACITY = 2048;
    private static final int MASK = CAPACITY - 1;
    static final double PROXIMITY_BYPASS_DIST_SQ = 36.0D;

    private static final AtomicLong TOTAL_HITS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_STORES = new AtomicLong(0L);

    private long @Nullable [] sectionKeys;
    private long @Nullable [] poiKeys;
    private long @Nullable [] expiryTicks;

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

    public boolean isNegativelyCached(final BlockPos mobPos, final BlockPos poiPos, final long gameTime) {
        if (!isEnabled()) {
            return false;
        }
        return isNegativelyCachedUnchecked(mobPos, poiPos, gameTime);
    }

    boolean isNegativelyCachedUnchecked(final BlockPos mobPos, final BlockPos poiPos, final long gameTime) {
        if (mobPos.distSqr(poiPos) <= PROXIMITY_BYPASS_DIST_SQ) {
            return false;
        }
        final long[] secs = this.sectionKeys;
        if (secs == null) {
            return false;
        }
        final long secKey = packSectionKey(mobPos);
        final long poiKey = poiPos.asLong();
        final int slot = slotOf(secKey, poiKey);
        if (secs[slot] == secKey && this.poiKeys[slot] == poiKey && gameTime < this.expiryTicks[slot]) {
            TOTAL_HITS.incrementAndGet();
            return true;
        }
        return false;
    }

    public void recordUnreachable(final BlockPos mobPos, final BlockPos poiPos, final long gameTime) {
        if (!isEnabled()) {
            return;
        }
        recordUnreachableWithTtl(mobPos, poiPos, gameTime, configuredTtlTicks());
    }

    void recordUnreachableWithTtl(
        final BlockPos mobPos,
        final BlockPos poiPos,
        final long gameTime,
        final int ttlTicks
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
        }
        final long secKey = packSectionKey(mobPos);
        final long poiKey = poiPos.asLong();
        final int slot = slotOf(secKey, poiKey);
        secs[slot] = secKey;
        this.poiKeys[slot] = poiKey;
        this.expiryTicks[slot] = gameTime + jitteredTtl(secKey, poiKey, ttlTicks);
        TOTAL_STORES.incrementAndGet();
    }

    public void clear() {
        this.sectionKeys = null;
        this.poiKeys = null;
        this.expiryTicks = null;
    }

    private static long packSectionKey(final BlockPos pos) {
        final long sx = (long) (pos.getX() >> 4) & 0x3FFFFFL;
        final long sz = (long) (pos.getZ() >> 4) & 0x3FFFFFL;
        final long sy = (long) (pos.getY() >> 4) & 0xFFFFFL;
        return (sx << 42) | (sz << 20) | sy;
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
