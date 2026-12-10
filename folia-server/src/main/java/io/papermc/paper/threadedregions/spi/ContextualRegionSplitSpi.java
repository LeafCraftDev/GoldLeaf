package io.papermc.paper.threadedregions.spi;

import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for opt-in contextual region-breaking heuristics ({@code Empty-Halo Seam Split},
 * {@code goldleaf-ADR-041}).
 *
 * <p>Defaults to disabled ({@code provider == null}) so Stock Folia's {@code ThreadedRegionizer}
 * executes with zero extra overhead or lock work until Layer 2 registers a {@link Provider}.</p>
 */
public final class ContextualRegionSplitSpi {

    public interface Provider {
        boolean shouldSkipEmptyHaloMerge(
            @Nullable ServerLevel world,
            long neighbourRegionId,
            double neighbourRollingMspt5s,
            long nowNanos
        );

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
