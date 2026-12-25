package dev.leafcraft.goldleaf.storage;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionRecallBatchSorterTest {

    private static long chunkKey(final int x, final int z) {
        return (((long) z) << 32) | (x & 0xFFFF_FFFFL);
    }

    @Test
    void priorityAnchoredSortGroupsByRegionWhilePreservingNearestRegionFirstAndWithinRegionOrder() {
        // Interleaved across 4 regions at origin corner: r(0,0), r(-1,0), r(0,-1), r(-1,-1)
        final LongArrayList list = new LongArrayList(new long[] {
            chunkKey(1, 1),     // r(0, 0) #1
            chunkKey(-1, 1),    // r(-1, 0) #1
            chunkKey(1, -1),    // r(0, -1) #1
            chunkKey(-1, -1),   // r(-1, -1) #1
            chunkKey(2, 1),     // r(0, 0) #2
            chunkKey(-2, 1),    // r(-1, 0) #2
            chunkKey(2, -1),    // r(0, -1) #2
            chunkKey(-2, -1),   // r(-1, -1) #2
            chunkKey(3, 2),     // r(0, 0) #3
        });

        final int regions = RegionRecallBatchSorter.sortPriorityAnchoredByRegion(list);
        assertEquals(4, regions);
        assertEquals(9, list.size());

        // First-seen region r(0,0) must come first with exact relative order preserved
        assertEquals(chunkKey(1, 1), list.getLong(0));
        assertEquals(chunkKey(2, 1), list.getLong(1));
        assertEquals(chunkKey(3, 2), list.getLong(2));

        // Second-seen region r(-1,0)
        assertEquals(chunkKey(-1, 1), list.getLong(3));
        assertEquals(chunkKey(-2, 1), list.getLong(4));

        // Third-seen region r(0,-1)
        assertEquals(chunkKey(1, -1), list.getLong(5));
        assertEquals(chunkKey(2, -1), list.getLong(6));

        // Fourth-seen region r(-1,-1)
        assertEquals(chunkKey(-1, -1), list.getLong(7));
        assertEquals(chunkKey(-2, -1), list.getLong(8));
    }

    @Test
    void singleRegionBatchIsUntouchedAndReturnsOne() {
        final LongArrayList list = new LongArrayList(new long[] {
            chunkKey(10, 5), chunkKey(2, 1), chunkKey(31, 31), chunkKey(0, 0)
        });
        final int regions = RegionRecallBatchSorter.sortPriorityAnchoredByRegion(list);
        assertEquals(1, regions);
        assertEquals(chunkKey(10, 5), list.getLong(0));
        assertEquals(chunkKey(2, 1), list.getLong(1));
        assertEquals(chunkKey(31, 31), list.getLong(2));
        assertEquals(chunkKey(0, 0), list.getLong(3));
    }

    @Test
    void sortByRegionAndLocalIndexOrdersMonotonicallyAcrossNegativeAndPositiveCoords() {
        final LongArrayList list = new LongArrayList();
        final Set<Long> expected = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            final int cx = ((i * 37) % 160) - 80;
            final int cz = ((i * 53) % 160) - 80;
            final long k = chunkKey(cx, cz);
            if (expected.add(k)) {
                list.add(k);
            }
        }

        RegionRecallBatchSorter.sortByRegionAndLocalIndex(list);
        assertEquals(expected.size(), list.size());

        long prevRegion = Long.MIN_VALUE;
        int prevLocal = -1;
        final Set<Long> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            final long k = list.getLong(i);
            assertTrue(seen.add(k));
            final long rk = RegionRecallBatchSorter.regionKeyFromChunkKey(k);
            final int li = RegionRecallBatchSorter.localChunkIndexFromChunkKey(k);
            assertTrue(
                rk > prevRegion || (rk == prevRegion && li >= prevLocal),
                "Out of order at index " + i
            );
            prevRegion = rk;
            prevLocal = li;
        }
        assertEquals(expected, seen);
    }

    @Test
    void packRegionKeyPreservesSignedLexicographicOrder() {
        assertTrue(
            RegionRecallBatchSorter.packRegionKey(-2, 0) < RegionRecallBatchSorter.packRegionKey(-1, -1)
        );
        assertTrue(
            RegionRecallBatchSorter.packRegionKey(-1, -1) < RegionRecallBatchSorter.packRegionKey(-1, 0)
        );
        assertTrue(
            RegionRecallBatchSorter.packRegionKey(-1, 10) < RegionRecallBatchSorter.packRegionKey(0, -10)
        );
        assertTrue(
            RegionRecallBatchSorter.packRegionKey(0, 0) < RegionRecallBatchSorter.packRegionKey(0, 1)
        );
    }
}
