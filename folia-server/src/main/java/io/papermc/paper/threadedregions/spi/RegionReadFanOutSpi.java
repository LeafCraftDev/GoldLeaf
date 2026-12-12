package io.papermc.paper.threadedregions.spi;

import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for opt-in Phase-Split Read-Only dynamic intra-region parallelism
 * ({@code goldleaf-ADR-039}).
 *
 * <p>Zero product coupling: defaults to disabled/no-op so upstream Paper/Folia behavior is
 * preserved verbatim until Layer 2 registers a {@link Provider}.</p>
 */
public final class RegionReadFanOutSpi {

    @FunctionalInterface
    public interface RangeTask {
        void accept(int startInclusive, int endExclusive);
    }

    public interface Provider {
        boolean isFanOutActive(@Nullable ServerLevel level, int workloadSize);

        int availableIdleWorkers();

        /**
         * Executes {@code rangeAction} across contiguous disjoint slices of {@code [0, totalItems)}
         * using up to {@link #availableIdleWorkers()} background workers plus the calling
         * {@code TickThread}.
         *
         * @param totalItems        total number of items in the range {@code [0, totalItems)}
         * @param minChunkPerWorker minimum slice size per participating worker
         * @param rangeAction       read-only range callback executed on each disjoint slice
         * @return {@code true} if parallel execution completed without errors; {@code false} if
         *     fan-out was not engaged or failed closed (caller must execute serially).
         */
        boolean dispatchRange(int totalItems, int minChunkPerWorker, RangeTask rangeAction);

        void shutdown();
    }

    private static volatile @Nullable Provider provider;

    private RegionReadFanOutSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        final Provider prev = provider;
        provider = null;
        if (prev != null) {
            prev.shutdown();
        }
    }

    public static boolean isFanOutActive(final @Nullable ServerLevel level, final int workloadSize) {
        final Provider p = provider;
        return p != null && p.isFanOutActive(level, workloadSize);
    }

    public static int availableIdleWorkers() {
        final Provider p = provider;
        return p != null ? p.availableIdleWorkers() : 0;
    }

    public static boolean dispatchRange(final int totalItems, final int minChunkPerWorker, final RangeTask rangeAction) {
        final Provider p = provider;
        return p != null && p.dispatchRange(totalItems, minChunkPerWorker, rangeAction);
    }

    public static void shutdown() {
        final Provider p = provider;
        if (p != null) {
            p.shutdown();
        }
    }
}
