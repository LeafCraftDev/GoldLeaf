package io.papermc.paper.threadedregions.spi;

import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for opt-in contextual region-breaking and load-gated causal merge heuristics
 * ({@code Empty-Halo Seam Split}, {@code goldleaf-ADR-041}, {@code goldleaf-ADR-061}).
 *
 * <p>Defaults to disabled ({@code provider == null}) so Stock Folia's {@code ThreadedRegionizer}
 * executes with zero extra overhead or lock work until Layer 2 registers a {@link Provider}.</p>
 *
 * @governedBy goldleaf-ADR-041, goldleaf-ADR-061
 * @trace REQ-GL-SCHED-006, REQ-GL-SCHED-008, F-001, S-002
 */
public final class ContextualRegionSplitSpi {

    public interface Provider {
        boolean shouldSkipEmptyHaloMerge(
            @Nullable ServerLevel world,
            long neighbourRegionId,
            double neighbourRollingMspt5s,
            long nowNanos
        );

        /**
         * Combined-load and causal-flux merge gate ({@code goldleaf-ADR-061}, {@code REQ-GL-SCHED-008}).
         * Defaults to delegating to the 4-arg {@link #shouldSkipEmptyHaloMerge} for backward compatibility.
         *
         * @param world                  world owning the regions, or {@code null} in synthetic unit harnesses
         * @param sourceRegionId         already-discovered primary source region id, or {@code -1L} if none
         * @param sourceRollingMspt5s    maximum 5-second rolling MSPT of already-discovered regions
         * @param neighbourRegionId      candidate neighbour region id across the empty halo
         * @param neighbourRollingMspt5s 5-second rolling MSPT of the neighbour region
         * @param seamFluxScore          active cross-section causal flux score across the seam
         * @param nowNanos               monotonic timestamp in nanoseconds
         * @return {@code true} to skip merging across the empty halo
         */
        default boolean shouldSkipEmptyHaloMerge(
            final @Nullable ServerLevel world,
            final long sourceRegionId,
            final double sourceRollingMspt5s,
            final long neighbourRegionId,
            final double neighbourRollingMspt5s,
            final int seamFluxScore,
            final long nowNanos
        ) {
            return this.shouldSkipEmptyHaloMerge(world, neighbourRegionId, neighbourRollingMspt5s, nowNanos);
        }

        /**
         * Returns the active cross-section causal flux score across the undirected section edge
         * {@code (sectionX, sectionZ) <-> (neighbourX, neighbourZ)} ({@code goldleaf-ADR-061}).
         *
         * @param world      world owning the sections, or {@code null} in synthetic unit harnesses
         * @param sectionX   first section X coordinate
         * @param sectionZ   first section Z coordinate
         * @param neighbourX adjacent section X coordinate
         * @param neighbourZ adjacent section Z coordinate
         * @return non-negative causal flux score across the seam
         */
        default int querySeamFluxScore(
            final @Nullable ServerLevel world,
            final int sectionX,
            final int sectionZ,
            final int neighbourX,
            final int neighbourZ
        ) {
            return 0;
        }

        boolean shouldAttemptContextualSplit(
            @Nullable ServerLevel world,
            long regionId,
            double regionRollingMspt5s,
            long nowNanos
        );

        void recordRegionSplit(long regionId, long nowNanos);

        void recordRegionMerged(long regionId, long nowNanos);

        void recordRegionRemoved(long regionId);
    }

    private static volatile @Nullable Provider provider;

    private ContextualRegionSplitSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static boolean shouldSkipEmptyHaloMerge(
        final @Nullable ServerLevel world,
        final long neighbourRegionId,
        final double neighbourRollingMspt5s,
        final long nowNanos
    ) {
        final Provider p = provider;
        return p != null && p.shouldSkipEmptyHaloMerge(world, neighbourRegionId, neighbourRollingMspt5s, nowNanos);
    }

    public static boolean shouldAttemptContextualSplit(
        final @Nullable ServerLevel world,
        final long regionId,
        final double regionRollingMspt5s,
        final long nowNanos
    ) {
        final Provider p = provider;
        return p != null && p.shouldAttemptContextualSplit(world, regionId, regionRollingMspt5s, nowNanos);
    }

    public static void recordRegionSplit(final long regionId, final long nowNanos) {
        final Provider p = provider;
        if (p != null) {
            p.recordRegionSplit(regionId, nowNanos);
        }
    }

    public static void recordRegionMerged(final long regionId, final long nowNanos) {
        final Provider p = provider;
        if (p != null) {
            p.recordRegionMerged(regionId, nowNanos);
        }
    }

    public static void recordRegionRemoved(final long regionId) {
        final Provider p = provider;
        if (p != null) {
            p.recordRegionRemoved(regionId);
        }
    }
}
