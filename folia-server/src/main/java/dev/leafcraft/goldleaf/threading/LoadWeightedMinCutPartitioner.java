package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import java.util.Arrays;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Clean-room deterministic load-weighted min-cut partitioner for overloaded multi-cluster Folia
 * regions ({@code goldleaf-ADR-061} Milestone 3, {@code REQ-GL-SCHED-009}).
 *
 * <p>Operates on a bounded region section graph ({@code 6 <= V <= 512}) using Edmonds-Karp
 * max-flow/min-cut between the two highest-load non-empty sections separated by at least
 * {@value #MIN_SEED_CHEBYSHEV_DISTANCE} sections. Active causal-flux edges receive infinite
 * capacity so redstone contraptions and cross-section combat are never severed. Cuts that fail
 * the {@value #MIN_SIDE_LOAD_PERCENT}% load-balance gate are rejected.</p>
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-008
 * @trace REQ-GL-SCHED-009, F-001, S-002
 */
public final class LoadWeightedMinCutPartitioner {

    public static final int MIN_SECTIONS_FOR_MINCUT = 6;
    public static final int MAX_SECTIONS_FOR_MINCUT = 512;
    public static final int MIN_SEED_CHEBYSHEV_DISTANCE = 3;
    public static final int MIN_CLUSTER_SEED_LOAD = 8;
    public static final int MIN_SIDE_LOAD_PERCENT = 20;

    private static final int CAP_EMPTY_EDGE = 1;
    private static final int CAP_NON_EMPTY_CORRIDOR = 10;
    private static final int CAP_SINGLE_PLAYER_EDGE = 40;
    private static final int CAP_BOTH_PLAYER_EDGE = 200;
    private static final int INF_CAPACITY = 1_000_000;

    /**
     * Functional query for causal flux across an undirected pair of sections.
     */
    @FunctionalInterface
    public interface EdgeFluxQuery {
        /**
         * Returns the recent causal flux score between {@code (sx1, sz1)} and {@code (sx2, sz2)}.
         *
         * @param sx1 first section X
         * @param sz1 first section Z
         * @param sx2 second section X
         * @param sz2 second section Z
         * @return non-negative causal flux count
         */
        int queryFlux(int sx1, int sz1, int sx2, int sz2);
    }

    private LoadWeightedMinCutPartitioner() {
    }

    /**
     * Computes a zero-flux, balanced 2-way min-cut partition for a Folia region's section set.
     *
     * @param world          target server level for live flux queries, if available
     * @param sectionKeys    packed section coordinates
     * @param sectionLoads   per-section load weights ({@code 0} for empty halo sections)
     * @param sectionPlayers per-section player counts
     * @param sectionCount   number of sections in the region
     * @param mergeRadius    adjacency radius in sections
     * @return partition array ({@code 0} or {@code 1} per section), or {@code null} when no valid
     *     zero-flux balanced cut exists
     */
    public static byte @Nullable [] partition(
        final @Nullable ServerLevel world,
        final long[] sectionKeys,
        final int[] sectionLoads,
        final int[] sectionPlayers,
        final int sectionCount,
        final int mergeRadius
    ) {
        return partition(
            sectionKeys,
            sectionLoads,
            sectionPlayers,
            sectionCount,
            mergeRadius,
            (sx1, sz1, sx2, sz2) -> RegionSeamFluxTracker.queryWorldEdgeFlux(world, sx1, sz1, sx2, sz2)
        );
    }

    /**
     * Computes a zero-flux, balanced 2-way min-cut partition using an injectable {@link EdgeFluxQuery}.
     *
     * @param sectionKeys    packed section coordinates
     * @param sectionLoads   per-section load weights ({@code 0} for empty halo sections)
     * @param sectionPlayers per-section player counts
     * @param sectionCount   number of sections in the region
     * @param mergeRadius    adjacency radius in sections
     * @param fluxQuery      causal seam-flux lookup between adjacent sections
     * @return partition array ({@code 0} or {@code 1} per section), or {@code null} when no valid
     *     zero-flux balanced cut exists
     */
    public static byte @Nullable [] partition(
        final long[] sectionKeys,
        final int[] sectionLoads,
        final int[] sectionPlayers,
        final int sectionCount,
        final int mergeRadius,
        final EdgeFluxQuery fluxQuery
    ) {
        if (sectionCount < MIN_SECTIONS_FOR_MINCUT || sectionCount > MAX_SECTIONS_FOR_MINCUT || mergeRadius <= 0) {
            return null;
        }

        final int[] sx = new int[sectionCount];
        final int[] sz = new int[sectionCount];
        long totalLoad = 0L;
        int nonEmptyCount = 0;
        for (int i = 0; i < sectionCount; i++) {
            sx[i] = CoordinateUtils.getChunkX(sectionKeys[i]);
            sz[i] = CoordinateUtils.getChunkZ(sectionKeys[i]);
            final int load = Math.max(0, sectionLoads[i]);
            totalLoad += load;
            if (load > 0) {
                nonEmptyCount++;
            }
        }
        if (nonEmptyCount < 2 || totalLoad <= 0L) {
            return null;
        }

        // Select two highest-load cluster seeds separated beyond shared-halo distance (2 * mergeRadius + 1).
        final int minSeedDist = Math.max(MIN_SEED_CHEBYSHEV_DISTANCE, (mergeRadius << 1) + 1);
        final int seedA = findPrimarySeed(sectionLoads, sectionPlayers, sectionCount);
        if (seedA < 0) {
            return null;
        }
        final int seedB = findSeparatedSecondarySeed(sx, sz, sectionLoads, sectionPlayers, sectionCount, seedA, minSeedDist);
        if (seedB < 0) {
            return null;
        }

        // Build adjacency list with residual capacities for Edmonds-Karp.
        final int maxEdges = sectionCount * ((mergeRadius * 2 + 1) * (mergeRadius * 2 + 1));
        final int[] head = new int[sectionCount];
        Arrays.fill(head, -1);
        final int[] to = new int[Math.max(16, maxEdges * 2)];
        final int[] cap = new int[to.length];
        final int[] next = new int[to.length];
        int edgeCount = 0;

        for (int i = 0; i < sectionCount; i++) {
            final int x1 = sx[i];
            final int z1 = sz[i];
            final boolean nonEmpty1 = sectionLoads[i] > 0;
            final boolean players1 = sectionPlayers[i] > 0;
            for (int j = i + 1; j < sectionCount; j++) {
                final int dist = Math.max(Math.abs(x1 - sx[j]), Math.abs(z1 - sz[j]));
                if (dist == 0 || dist > mergeRadius) {
                    continue;
                }
                final int flux = fluxQuery.queryFlux(x1, z1, sx[j], sz[j]);
                final int edgeCap;
                if (flux > 0) {
                    edgeCap = INF_CAPACITY;
                } else {
                    final boolean nonEmpty2 = sectionLoads[j] > 0;
                    final boolean players2 = sectionPlayers[j] > 0;
                    if (players1 && players2) {
                        edgeCap = CAP_BOTH_PLAYER_EDGE;
                    } else if (players1 || players2) {
                        edgeCap = CAP_SINGLE_PLAYER_EDGE;
                    } else if (nonEmpty1 && nonEmpty2) {
                        edgeCap = CAP_NON_EMPTY_CORRIDOR;
                    } else {
                        edgeCap = CAP_EMPTY_EDGE;
                    }
                }
                // Undirected edge: symmetric capacity on both directions.
                final int fwd = edgeCount++;
                to[fwd] = j;
                cap[fwd] = edgeCap;
                next[fwd] = head[i];
                head[i] = fwd;

                final int rev = edgeCount++;
                to[rev] = i;
                cap[rev] = edgeCap;
                next[rev] = head[j];
                head[j] = rev;
            }
        }

        // Run bounded Edmonds-Karp from seedA -> seedB.
        final int[] parentNode = new int[sectionCount];
        final int[] parentEdge = new int[sectionCount];
        final int[] queue = new int[sectionCount];
        long maxFlow = 0L;

        while (maxFlow < INF_CAPACITY) {
            Arrays.fill(parentNode, -1);
            int qHead = 0;
            int qTail = 0;
            queue[qTail++] = seedA;
            parentNode[seedA] = seedA;

            while (qHead < qTail && parentNode[seedB] == -1) {
                final int u = queue[qHead++];
                for (int e = head[u]; e != -1; e = next[e]) {
                    if (cap[e] <= 0) {
                        continue;
                    }
                    final int v = to[e];
                    if (parentNode[v] == -1) {
                        parentNode[v] = u;
                        parentEdge[v] = e;
                        queue[qTail++] = v;
                        if (v == seedB) {
                            break;
                        }
                    }
                }
            }
            if (parentNode[seedB] == -1) {
                break;
            }
            int push = INF_CAPACITY;
            for (int v = seedB; v != seedA; v = parentNode[v]) {
                push = Math.min(push, cap[parentEdge[v]]);
            }
            for (int v = seedB; v != seedA; v = parentNode[v]) {
                final int e = parentEdge[v];
                cap[e] -= push;
                cap[e ^ 1] += push;
            }
            maxFlow += push;
        }

        if (maxFlow >= INF_CAPACITY) {
            return null;
        }

        // Residual BFS from seedA defines side 0; all unreachable nodes form side 1.
        final byte[] side = new byte[sectionCount];
        Arrays.fill(side, (byte) 1);
        int qHead = 0;
        int qTail = 0;
        queue[qTail++] = seedA;
        side[seedA] = 0;
        while (qHead < qTail) {
            final int u = queue[qHead++];
            for (int e = head[u]; e != -1; e = next[e]) {
                if (cap[e] <= 0) {
                    continue;
                }
                final int v = to[e];
                if (side[v] == 1) {
                    side[v] = 0;
                    queue[qTail++] = v;
                }
            }
        }

        // Validate balance, non-empty presence on both sides, and zero causal flux across cut.
        long loadA = 0L;
        long loadB = 0L;
        int nonEmptyA = 0;
        int nonEmptyB = 0;
        int countA = 0;
        int countB = 0;
        for (int i = 0; i < sectionCount; i++) {
            final int load = Math.max(0, sectionLoads[i]);
            if (side[i] == 0) {
                countA++;
                loadA += load;
                if (load > 0) {
                    nonEmptyA++;
                }
            } else {
                countB++;
                loadB += load;
                if (load > 0) {
                    nonEmptyB++;
                }
            }
        }
        if (countA == 0 || countB == 0 || nonEmptyA == 0 || nonEmptyB == 0) {
            return null;
        }
        final long minLoad = Math.min(loadA, loadB);
        if (minLoad * 100L < totalLoad * MIN_SIDE_LOAD_PERCENT) {
            return null;
        }
        for (int i = 0; i < sectionCount; i++) {
            if (side[i] != 0) {
                continue;
            }
            for (int e = head[i]; e != -1; e = next[e]) {
                final int j = to[e];
                if (side[j] == 1 && fluxQuery.queryFlux(sx[i], sz[i], sx[j], sz[j]) > 0) {
                    return null;
                }
            }
        }
        return side;
    }

    private static boolean isClusterSeed(final int load, final int players) {
        return players > 0 || load >= MIN_CLUSTER_SEED_LOAD;
    }

    private static int findPrimarySeed(final int[] loads, final int[] players, final int count) {
        int best = -1;
        long bestScore = -1L;
        for (int i = 0; i < count; i++) {
            if (!isClusterSeed(loads[i], players[i])) {
                continue;
            }
            final long score = ((long) Math.max(0, players[i]) << 20) + loads[i];
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    private static int findSeparatedSecondarySeed(
        final int[] sx,
        final int[] sz,
        final int[] loads,
        final int[] players,
        final int count,
        final int seedA,
        final int minSeedDist
    ) {
        final int ax = sx[seedA];
        final int az = sz[seedA];
        int best = -1;
        long bestScore = -1L;
        for (int i = 0; i < count; i++) {
            if (i == seedA || !isClusterSeed(loads[i], players[i])) {
                continue;
            }
            final int dist = Math.max(Math.abs(sx[i] - ax), Math.abs(sz[i] - az));
            if (dist < minSeedDist) {
                continue;
            }
            // Prefer heavy, populated clusters well separated from seedA.
            final long score = ((long) Math.max(0, players[i]) << 20) + ((long) loads[i] * Math.min(dist, 16));
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }
}
