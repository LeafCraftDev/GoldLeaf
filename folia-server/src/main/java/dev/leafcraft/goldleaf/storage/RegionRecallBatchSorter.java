package dev.leafcraft.goldleaf.storage;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.jspecify.annotations.NullMarked;

/**
 * Priority-anchored region batch sorter for player chunk load and Ghost View-Ring recall queues.
 *
 * <p>Groups a tick's dequeued chunk keys by their owning {@code 32x32} region file
 * {@code (chunkX >> 5, chunkZ >> 5)} so all chunks within the same {@code .lca}/{@code .mca}
 * archive are submitted contiguously to Moonrise's chunk I/O pipeline. Distinct regions are
 * ordered by their earliest arrival index in the input list (which is already sorted by player
 * distance and forward heading), preserving client lookahead while eliminating intra-batch region
 * ping-pong across region corners.</p>
 *
 * @governedBy goldleaf-ADR-038, anvil-api-ADR-007
 * @trace S-002, S-004, S-005, F-001
 */
@NullMarked
public final class RegionRecallBatchSorter {

    private RegionRecallBatchSorter() {}

    /**
     * Packs region coordinates {@code (chunkX >> 5, chunkZ >> 5)} into an orderable 64-bit key
     * matching Moonrise's chunk coordinate packing ({@code low 32 = x, high 32 = z}).
     */
    public static long regionKeyFromChunkKey(final long chunkKey) {
        final int chunkX = (int) chunkKey;
        final int chunkZ = (int) (chunkKey >>> 32);
        return packRegionKey(chunkX >> 5, chunkZ >> 5);
    }

    /**
     * Packs signed region coordinates into a 64-bit key with signed {@code regionX} in the high
     * 32 bits and unsigned-biased {@code regionZ} in the low 32 bits so standard signed
     * {@code long} comparison visits {@code (regionX, regionZ)} in exact lexicographic order
     * across both negative and positive coordinates.
     */
    public static long packRegionKey(final int regionX, final int regionZ) {
        final long uz = ((long) regionZ - (long) Integer.MIN_VALUE) & 0xFFFF_FFFFL;
        return (((long) regionX) << 32) | uz;
    }

    /**
     * Extracts the local region-relative chunk index {@code ((chunkZ & 31) << 5) | (chunkX & 31)}
     * in {@code [0, 1023]}.
     */
    public static int localChunkIndexFromChunkKey(final long chunkKey) {
        final int chunkX = (int) chunkKey;
        final int chunkZ = (int) (chunkKey >>> 32);
        return ((chunkZ & 31) << 5) | (chunkX & 31);
    }

    /**
     * Sorts {@code chunkKeys} in place so chunks belonging to the same {@code 32x32} region are
     * contiguous, while keeping distinct regions in order of their earliest (highest-priority)
     * appearance in {@code chunkKeys}.
     *
     * <p>For small single-region batches (the common interior case), this performs a single linear
     * scan with zero auxiliary allocations.</p>
     *
     * @param chunkKeys dequeued chunk keys in player distance/heading priority order
     * @return number of distinct regions present in {@code chunkKeys}
     */
    public static int sortPriorityAnchoredByRegion(final LongArrayList chunkKeys) {
        final int n = chunkKeys.size();
        if (n <= 1) {
            return n;
        }
        final long[] data = chunkKeys.elements();
        final long firstRegion = regionKeyFromChunkKey(data[0]);
        boolean allSameRegion = true;
        for (int i = 1; i < n; i++) {
            if (regionKeyFromChunkKey(data[i]) != firstRegion) {
                allSameRegion = false;
                break;
            }
        }
        if (allSameRegion) {
            return 1;
        }

        // Map each distinct region to a dense bucket index assigned in first-seen priority order.
        final Long2IntOpenHashMap regionToBucket = new Long2IntOpenHashMap(Math.min(n, 16));
        regionToBucket.defaultReturnValue(-1);
        final int[] bucketOf = new int[n];
        int[] counts = new int[Math.min(n, 16)];
        int bucketCount = 0;

        for (int i = 0; i < n; i++) {
            final long rk = regionKeyFromChunkKey(data[i]);
            int b = regionToBucket.get(rk);
            if (b < 0) {
                b = bucketCount++;
                regionToBucket.put(rk, b);
                if (b == counts.length) {
                    final int[] grown = new int[counts.length << 1];
                    System.arraycopy(counts, 0, grown, 0, counts.length);
                    counts = grown;
                }
            }
            bucketOf[i] = b;
            counts[b]++;
        }

        // Prefix-sum counting sort preserves exact relative arrival order within each region bucket.
        final int[] offsets = new int[bucketCount];
        int running = 0;
        for (int b = 0; b < bucketCount; b++) {
            offsets[b] = running;
            running += counts[b];
        }

        final long[] reordered = new long[n];
        for (int i = 0; i < n; i++) {
            final int b = bucketOf[i];
            reordered[offsets[b]++] = data[i];
        }
        System.arraycopy(reordered, 0, data, 0, n);
        return bucketCount;
    }

    /**
     * Sorts {@code chunkKeys} strictly by ascending packed region key and local chunk index
     * {@code (rz << 5) | rx} for bulk cold-recall sweeps where monotonic disk-region sweeps take
     * precedence over per-chunk arrival order.
     */
    public static void sortByRegionAndLocalIndex(final LongArrayList chunkKeys) {
        final int n = chunkKeys.size();
        if (n <= 1) {
            return;
        }
        final long[] data = chunkKeys.elements();
        // Insertion sort for small batches (typical per-tick recall <= 64); merge/timsort via index for larger.
        if (n <= 48) {
            for (int i = 1; i < n; i++) {
                final long key = data[i];
                final long rk = regionKeyFromChunkKey(key);
                final int li = localChunkIndexFromChunkKey(key);
                int j = i - 1;
                while (j >= 0) {
                    final long prev = data[j];
                    final long prk = regionKeyFromChunkKey(prev);
                    if (prk < rk || (prk == rk && localChunkIndexFromChunkKey(prev) <= li)) {
                        break;
                    }
                    data[j + 1] = prev;
                    j--;
                }
                data[j + 1] = key;
            }
            return;
        }
        final Integer[] indices = new Integer[n];
        final long[] regionKeys = new long[n];
        final int[] localIndices = new int[n];
        for (int i = 0; i < n; i++) {
            indices[i] = i;
            regionKeys[i] = regionKeyFromChunkKey(data[i]);
            localIndices[i] = localChunkIndexFromChunkKey(data[i]);
        }
        java.util.Arrays.sort(indices, (a, b) -> {
            final int cmp = Long.compare(regionKeys[a], regionKeys[b]);
            return cmp != 0 ? cmp : Integer.compare(localIndices[a], localIndices[b]);
        });
        final long[] reordered = new long[n];
        for (int i = 0; i < n; i++) {
            reordered[i] = data[indices[i]];
        }
        System.arraycopy(reordered, 0, data, 0, n);
    }
}
