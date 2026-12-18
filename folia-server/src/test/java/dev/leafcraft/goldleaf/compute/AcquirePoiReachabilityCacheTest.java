package dev.leafcraft.goldleaf.compute;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gate 1 tests for {@link AcquirePoiReachabilityCache}: {@code 4x4x4} sub-section cell isolation,
 * immediate {@code (mobSectionEpoch, poiSectionEpoch)} invalidation, proximity bypass, and
 * negative-coordinate bit-packing safety.
 */
final class AcquirePoiReachabilityCacheTest {

    @Test
    void trappedVillagerInSameSectionDoesNotPoisonFreeVillagerAndEpochEditInvalidatesImmediately() {
        final AcquirePoiReachabilityCache cache = new AcquirePoiReachabilityCache();
        final BlockPos trappedMob = new BlockPos(0, 64, 0);
        final BlockPos sameCellPeer = new BlockPos(3, 66, 3);
        final BlockPos freeVillager = new BlockPos(15, 64, 15);
        final BlockPos distantPoi = new BlockPos(30, 64, 0);
        final long t0 = 1_000L;
        final long initialEpoch = AcquirePoiReachabilityCache.packEpochFingerprint(10, 20);

        cache.recordUnreachableWithTtl(trappedMob, distantPoi, t0, 80, initialEpoch);

        // Same 4x4x4 cell shares negative reachability hit under matching epochs
        assertTrue(cache.isNegativelyCachedUnchecked(trappedMob, distantPoi, t0 + 1L, initialEpoch));
        assertTrue(cache.isNegativelyCachedUnchecked(sameCellPeer, distantPoi, t0 + 1L, initialEpoch));

        // Free villager at (15, 64, 15) in the same 16x16x16 section is in a distinct 4x4x4 cell -> never poisoned
        assertFalse(
            cache.isNegativelyCachedUnchecked(freeVillager, distantPoi, t0 + 1L, initialEpoch),
            "Trapped villager at (0,64,0) must never poison free villager at (15,64,15) in the same section"
        );

        // Breaking a wall or opening a door bumps mobSectionEpoch -> immediate invalidation before TTL expires
        final long mobSectionEdited = AcquirePoiReachabilityCache.packEpochFingerprint(11, 20);
        assertFalse(
            cache.isNegativelyCachedUnchecked(trappedMob, distantPoi, t0 + 1L, mobSectionEdited),
            "Incrementing mob section epoch must immediately invalidate cached unreachable POI"
        );

        // Editing blocks near the POI bumps poiSectionEpoch -> immediate invalidation before TTL expires
        final long poiSectionEdited = AcquirePoiReachabilityCache.packEpochFingerprint(10, 21);
        assertFalse(
            cache.isNegativelyCachedUnchecked(trappedMob, distantPoi, t0 + 1L, poiSectionEdited),
            "Incrementing POI section epoch must immediately invalidate cached unreachable POI"
        );

        // Proximity bypass (<= 6 blocks) never caches
        final BlockPos nearbyPoi = new BlockPos(4, 64, 0);
        cache.recordUnreachableWithTtl(trappedMob, nearbyPoi, t0, 80, initialEpoch);
        assertFalse(cache.isNegativelyCachedUnchecked(trappedMob, nearbyPoi, t0 + 1L, initialEpoch));

        // Legacy 3-arg overloads remain source-compatible
        cache.clear();
        cache.recordUnreachable(trappedMob, distantPoi, t0);
        assertTrue(cache.isNegativelyCached(trappedMob, distantPoi, t0 + 1L));
    }

    @Test
    void negativeCoordinateSubSectionCellPackingHasZeroBitFieldCollisions() {
        final long origin = AcquirePoiReachabilityCache.packCellKey(new BlockPos(0, 0, 0));
        final long negX = AcquirePoiReachabilityCache.packCellKey(new BlockPos(-1, 0, 0));
        final long negZ = AcquirePoiReachabilityCache.packCellKey(new BlockPos(0, 0, -1));
        final long negY = AcquirePoiReachabilityCache.packCellKey(new BlockPos(0, -1, 0));
        final long negAll = AcquirePoiReachabilityCache.packCellKey(new BlockPos(-1, -1, -1));

        assertNotEquals(origin, negX);
        assertNotEquals(origin, negZ);
        assertNotEquals(origin, negY);
        assertNotEquals(negX, negZ);
        assertNotEquals(negX, negY);
        assertNotEquals(negZ, negY);
        assertNotEquals(negAll, origin);
        assertNotEquals(negAll, negX);
        assertNotEquals(negAll, negZ);
        assertNotEquals(negAll, negY);
    }

    @Test
    void proximityBoundaryTelemetryCountersAndJitteredTtlBounds() {
        final long hitsBefore = AcquirePoiReachabilityCache.totalHits();
        final long storesBefore = AcquirePoiReachabilityCache.totalStores();
        assertTrue(AcquirePoiReachabilityCache.isEnabled());
        assertEquals(80, AcquirePoiReachabilityCache.configuredTtlTicks());

        final AcquirePoiReachabilityCache cache = new AcquirePoiReachabilityCache();
        final BlockPos mob = new BlockPos(0, 64, 0);
        // Exact PROXIMITY_BYPASS_DIST_SQ == 36 (dx=6, dz=0) bypasses; distSq == 37 (dx=6, dz=1) caches
        final BlockPos atBypass = new BlockPos(6, 64, 0);
        final BlockPos pastBypass = new BlockPos(6, 64, 1);
        cache.recordUnreachableWithTtl(mob, atBypass, 100L, 80, 7L);
        assertFalse(cache.isNegativelyCachedUnchecked(mob, atBypass, 101L, 7L));
        assertEquals(storesBefore, AcquirePoiReachabilityCache.totalStores());

        // Non-positive ttl is ignored cleanly
        cache.recordUnreachableWithTtl(mob, pastBypass, 100L, 0, 7L);
        assertEquals(storesBefore, AcquirePoiReachabilityCache.totalStores());

        // Exact ttl=1 boundary (span == 0 -> jitteredTtl returns 1 -> expires at t=101, hit at t=100)
        assertEquals(1, AcquirePoiReachabilityCache.jitteredTtl(1L, 2L, 1));
        assertEquals(3, AcquirePoiReachabilityCache.jitteredTtl(1L, 2L, 3));
        final int jitter80 = AcquirePoiReachabilityCache.jitteredTtl(123L, 456L, 80);
        assertTrue(jitter80 >= 60 && jitter80 <= 100, "80-tick jittered TTL must lie in [60, 100], got " + jitter80);

        cache.recordUnreachableWithTtl(mob, pastBypass, 100L, 1, 7L);
        assertEquals(storesBefore + 1L, AcquirePoiReachabilityCache.totalStores());
        assertTrue(cache.isNegativelyCachedUnchecked(mob, pastBypass, 100L, 7L));
        assertEquals(hitsBefore + 1L, AcquirePoiReachabilityCache.totalHits());
        assertFalse(cache.isNegativelyCachedUnchecked(mob, pastBypass, 101L, 7L));
        assertFalse(cache.isNegativelyCachedUnchecked(mob, pastBypass, 100L, 8L));
    }

    @Test
    void intermediateSectionEpochAndDetourChunkMutationsInvalidateImmediately() {
        final AcquirePoiReachabilityCache cache = new AcquirePoiReachabilityCache();
        final BlockPos mobPos = new BlockPos(4, 64, 4);      // chunk (0, 0)
        final BlockPos poiPos = new BlockPos(36, 64, 4);     // chunk (2, 0), dist=32 > 6
        final long t0 = 5_000L;

        final LevelChunkSection mobSec = mock(LevelChunkSection.class);
        final LevelChunkSection midSec = mock(LevelChunkSection.class);
        final LevelChunkSection poiSec = mock(LevelChunkSection.class);
        when(mobSec.paper$getSectionEpoch()).thenReturn(10);
        when(midSec.paper$getSectionEpoch()).thenReturn(20);
        when(poiSec.paper$getSectionEpoch()).thenReturn(30);

        final LevelChunk chunk0 = mockChunkWithSection(4, mobSec);
        final LevelChunk chunk1 = mockChunkWithSection(4, midSec);
        final LevelChunk chunk2 = mockChunkWithSection(4, poiSec);

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getSectionIndex(64)).thenReturn(4);
        when(level.getChunkIfLoaded(0, 0)).thenReturn(chunk0);
        when(level.getChunkIfLoaded(1, 0)).thenReturn(chunk1);
        when(level.getChunkIfLoaded(2, 0)).thenReturn(chunk2);

        cache.recordUnreachable(level, mobPos, poiPos, t0);
        assertTrue(
            cache.isNegativelyCached(level, mobPos, poiPos, t0 + 1L),
            "Unmodified corridor must hit negative POI cache"
        );

        // Mutating an INTERMEDIATE chunk section (1, 0) while endpoints (0,0) and (2,0) stay unchanged
        // must invalidate immediately (e.g. player opened a door or broke a wall mid-corridor).
        when(midSec.paper$getSectionEpoch()).thenReturn(21);
        assertFalse(
            cache.isNegativelyCached(level, mobPos, poiPos, t0 + 1L),
            "Intermediate sectionEpoch mutation must invalidate cached unreachable POI immediately"
        );

        // Re-record under updated corridor epoch, then mutate a DETOUR chunk (-1, 0) behind the villager
        // via onChunkMutated (outside straight-line AABB [0..2, 0..0], inside 48-block SCAN_RANGE).
        cache.recordUnreachable(level, mobPos, poiPos, t0 + 2L);
        assertTrue(cache.isNegativelyCached(level, mobPos, poiPos, t0 + 3L));

        cache.onChunkMutated(-1, 0);
        assertFalse(
            cache.isNegativelyCached(level, mobPos, poiPos, t0 + 3L),
            "Detour chunk block mutation behind villager must invalidate via super-cell epoch"
        );

        // Re-record, then mutate a distant unrelated chunk (20, 20) (> 192 blocks away):
        // must NOT cause unnecessary false eviction.
        cache.recordUnreachable(level, mobPos, poiPos, t0 + 4L);
        assertTrue(cache.isNegativelyCached(level, mobPos, poiPos, t0 + 5L));

        cache.onChunkMutated(20, 20);
        assertTrue(
            cache.isNegativelyCached(level, mobPos, poiPos, t0 + 5L),
            "Distant unrelated chunk mutation outside 3x3 super-cell neighborhood must not evict entry"
        );

        // Unloaded intermediate chunk fails closed (returns false, never serves stale negative hit).
        when(level.getChunkIfLoaded(1, 0)).thenReturn(null);
        assertFalse(cache.isNegativelyCached(level, mobPos, poiPos, t0 + 5L));
    }

    private static LevelChunk mockChunkWithSection(final int sectionIndex, final LevelChunkSection section) {
        final LevelChunkSection[] sections = new LevelChunkSection[sectionIndex + 2];
        sections[sectionIndex] = section;
        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getSections()).thenReturn(sections);
        return chunk;
    }
}
