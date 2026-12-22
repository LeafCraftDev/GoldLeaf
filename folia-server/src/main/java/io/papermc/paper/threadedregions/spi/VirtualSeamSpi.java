package io.papermc.paper.threadedregions.spi;

import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 SPI for in-JVM local virtual seam fences and load-weighted min-cut region splitting
 * ({@code goldleaf-ADR-061}, {@code REQ-GL-SCHED-009}).
 *
 * <p>Unlike {@link RegionShardFence#isRemoteLeasedSection}, both sides of an active local virtual
 * seam remain authoritative, ticking local Folia regions in the same JVM. When no provider is
 * registered or no seams are active, {@link #hasActiveSeams(ServerLevel)} returns {@code false}
 * in a single volatile read with zero allocation overhead.</p>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-061
 * @trace REQ-GL-SCHED-009, F-001, S-002
 */
public final class VirtualSeamSpi {

    private static volatile @Nullable Provider current;

    private VirtualSeamSpi() {
    }

    /**
     * Layer 2 provider contract for local virtual seam management and load-weighted min-cut
     * region partitioning.
     */
    public interface Provider {

        /**
         * Fast-path check returning {@code true} only when at least one active virtual seam exists
         * in {@code world}.
         *
         * @param world target server level, if available
         * @return {@code true} if {@code world} currently has active virtual seam edges
         */
        boolean hasActiveSeams(@Nullable ServerLevel world);

        /**
         * Returns {@code true} if the undirected section boundary between {@code (sx1, sz1)} and
         * {@code (sx2, sz2)} is currently fenced by an active local virtual seam.
         *
         * @param world target server level, if available
         * @param sx1   first section X coordinate
         * @param sz1   first section Z coordinate
         * @param sx2   second section X coordinate
         * @param sz2   second section Z coordinate
         * @return {@code true} if the section pair is fenced by an active virtual seam
         */
        boolean isVirtualSeamEdge(@Nullable ServerLevel world, int sx1, int sz1, int sx2, int sz2);

        /**
         * Returns {@code true} if section {@code (sx, sz)} borders at least one active virtual seam.
         *
         * @param world target server level, if available
         * @param sx    section X coordinate
         * @param sz    section Z coordinate
         * @return {@code true} if any active virtual seam touches {@code (sx, sz)}
         */
        boolean isSectionAdjacentToVirtualSeam(@Nullable ServerLevel world, int sx, int sz);

        /**
         * Installs or refreshes an active local virtual seam between {@code (sx1, sz1)} and
         * {@code (sx2, sz2)}.
         *
         * @param world    target server level, if available
         * @param sx1      first section X coordinate
         * @param sz1      first section Z coordinate
         * @param sx2      second section X coordinate
         * @param sz2      second section Z coordinate
         * @param nowNanos monotonic timestamp in nanoseconds
         */
        void installVirtualSeamEdge(
            @Nullable ServerLevel world,
            int sx1,
            int sz1,
            int sx2,
            int sz2,
            long nowNanos
        );

        /**
         * Dissolves an active local virtual seam between {@code (sx1, sz1)} and {@code (sx2, sz2)}.
         *
         * @param world target server level, if available
         * @param sx1   first section X coordinate
         * @param sz1   first section Z coordinate
         * @param sx2   second section X coordinate
         * @param sz2   second section Z coordinate
         * @return {@code true} if an active seam edge was removed
         */
        boolean dissolveVirtualSeamEdge(@Nullable ServerLevel world, int sx1, int sz1, int sx2, int sz2);

        /**
         * Records a cross-seam causal event (redstone, neighbor update, block edit, or combat)
         * across {@code (sx1, sz1) <-> (sx2, sz2)}. Dissolves the seam automatically once causal
         * flux reaches the strong-merge threshold.
         *
         * @param world target server level, if available
         * @param sx1   first section X coordinate
         * @param sz1   first section Z coordinate
         * @param sx2   second section X coordinate
         * @param sz2   second section Z coordinate
         * @return {@code true} if the virtual seam was dissolved and regions should re-merge
         */
        boolean recordCrossSeamCausalFlux(@Nullable ServerLevel world, int sx1, int sz1, int sx2, int sz2);

        /**
         * Decides whether a direct Pass 1 bridge merge between {@code sourceRegionId} and
         * {@code neighbourRegionId} should be fenced with a virtual seam instead of welding
         * two loaded regions together.
         *
         * @param world                  target server level, if available
         * @param sourceRegionId         primary region ID already touching the incoming section
         * @param sourceRollingMspt5s    5-second rolling MSPT of the primary region
         * @param neighbourRegionId      candidate neighbor region ID
         * @param neighbourRollingMspt5s 5-second rolling MSPT of the candidate neighbor region
         * @param seamFluxScore          recent causal flux across the candidate boundary
         * @param nowNanos               monotonic timestamp in nanoseconds
         * @return {@code true} if the bridge merge should be fenced via a virtual seam
         */
        boolean shouldFenceBridgeMerge(
            @Nullable ServerLevel world,
            long sourceRegionId,
            double sourceRollingMspt5s,
            long neighbourRegionId,
            double neighbourRollingMspt5s,
            int seamFluxScore,
            long nowNanos
        );

        /**
         * Computes a zero-flux, load-weighted 2-way min-cut partition for an overloaded region's
         * section graph.
         *
         * @param world          target server level, if available
         * @param sectionKeys    packed section coordinates ({@code CoordinateUtils.getChunkKey})
         * @param sectionLoads   per-section load weights ({@code 0} for empty halo sections)
         * @param sectionPlayers per-section player counts
         * @param sectionCount   number of valid entries in the parallel arrays
         * @param mergeRadius    regionizer adjacency radius in sections
         * @return partition assignment array ({@code 0} or {@code 1} per section), or {@code null}
         *     when no valid zero-flux balanced cut exists
         */
        byte @Nullable [] computeMinCutPartition(
            @Nullable ServerLevel world,
            long[] sectionKeys,
            int[] sectionLoads,
            int[] sectionPlayers,
            int sectionCount,
            int mergeRadius
        );

        /**
         * Releases all virtual seam state tracked for {@code world} ({@code S-002}).
         *
         * @param world server level being unloaded, if available
         */
        void clearWorld(@Nullable ServerLevel world);
    }

    /**
     * Returns the currently registered provider, or {@code null} if disabled.
     *
     * @return active {@link Provider}, or {@code null}
     */
    public static @Nullable Provider get() {
        return current;
    }

    /**
     * Registers the active virtual seam provider.
     *
     * @param provider provider implementation, or {@code null} to disable
     */
    public static void register(final @Nullable Provider provider) {
        current = provider;
    }

    /**
     * Resets the provider to {@code null}.
     */
    public static void resetDefault() {
        current = null;
    }

    /**
     * Fast-path check for whether {@code world} currently has any active virtual seams.
     *
     * @param world server level to inspect
     * @return {@code true} if active virtual seams exist
     */
    public static boolean hasActiveSeams(final @Nullable ServerLevel world) {
        final Provider p = current;
        return p != null && p.hasActiveSeams(world);
    }

    /**
     * Checks whether the undirected section boundary is fenced by an active local virtual seam.
     *
     * @param world target server level
     * @param sx1   first section X coordinate
     * @param sz1   first section Z coordinate
     * @param sx2   second section X coordinate
     * @param sz2   second section Z coordinate
     * @return {@code true} if fenced by an active virtual seam
     */
    public static boolean isVirtualSeamEdge(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2
    ) {
        final Provider p = current;
        return p != null && p.isVirtualSeamEdge(world, sx1, sz1, sx2, sz2);
    }

    /**
     * Checks whether section {@code (sx, sz)} touches any active local virtual seam.
     *
     * @param world target server level
     * @param sx    section X coordinate
     * @param sz    section Z coordinate
     * @return {@code true} if an active virtual seam borders {@code (sx, sz)}
     */
    public static boolean isSectionAdjacentToVirtualSeam(
        final @Nullable ServerLevel world,
        final int sx,
        final int sz
    ) {
        final Provider p = current;
        return p != null && p.isSectionAdjacentToVirtualSeam(world, sx, sz);
    }

    /**
     * Installs or refreshes an active virtual seam edge.
     *
     * @param world    target server level
     * @param sx1      first section X coordinate
     * @param sz1      first section Z coordinate
     * @param sx2      second section X coordinate
     * @param sz2      second section Z coordinate
     * @param nowNanos monotonic timestamp in nanoseconds
     */
    public static void installVirtualSeamEdge(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2,
        final long nowNanos
    ) {
        final Provider p = current;
        if (p != null) {
            p.installVirtualSeamEdge(world, sx1, sz1, sx2, sz2, nowNanos);
        }
    }

    /**
     * Dissolves an active virtual seam edge.
     *
     * @param world target server level
     * @param sx1   first section X coordinate
     * @param sz1   first section Z coordinate
     * @param sx2   second section X coordinate
     * @param sz2   second section Z coordinate
     * @return {@code true} if an active edge was dissolved
     */
    public static boolean dissolveVirtualSeamEdge(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2
    ) {
        final Provider p = current;
        return p != null && p.dissolveVirtualSeamEdge(world, sx1, sz1, sx2, sz2);
    }

    /**
     * Records a cross-seam causal event and returns {@code true} if the seam dissolved.
     *
     * @param world target server level
     * @param sx1   first section X coordinate
     * @param sz1   first section Z coordinate
     * @param sx2   second section X coordinate
     * @param sz2   second section Z coordinate
     * @return {@code true} if the seam was dissolved for causal re-merge
     */
    public static boolean recordCrossSeamCausalFlux(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2
    ) {
        final Provider p = current;
        return p != null && p.recordCrossSeamCausalFlux(world, sx1, sz1, sx2, sz2);
    }

    /**
     * Releases all virtual seam state for {@code world}.
     *
     * @param world server level being unloaded
     */
    public static void clearWorld(final @Nullable ServerLevel world) {
        final Provider p = current;
        if (p != null) {
            p.clearWorld(world);
        }
    }
}
