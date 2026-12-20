package io.papermc.paper.spi;

import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate read-only region tick-phase and region tick-end telemetry SPI.
 *
 * <p>Zero product or config coupling: idle cost when no provider is registered is a single
 * volatile check.</p>
 */
public final class PaperTelemetrySpi {

    public static final int PHASE_ENTITY = 0;
    public static final int PHASE_BLOCK_ENTITY = 1;
    public static final int PHASE_SCHEDULED_TICK = 2;
    public static final int PHASE_RANDOM_TICK = 3;

    public interface Provider {
        default boolean isTelemetryActive() {
            return false;
        }

        default void dispatchRegionPhaseSample(
            final long regionId,
            final String worldName,
            final int regionCenterChunkX,
            final int regionCenterChunkZ,
            final int phaseOrdinal,
            final long durationNanos
        ) {
        }

        default void onRegionTickEnd(
            final long regionId,
            final String worldId,
            final long durationNanos,
            final int playerCount,
            final int chunkCount
        ) {
        }
    }

    private static volatile @Nullable Provider provider;

    private PaperTelemetrySpi() {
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

    public static boolean isTelemetryActive() {
        final Provider p = provider;
        return p != null && p.isTelemetryActive();
    }

    public static void dispatchRegionPhaseSample(
        final long regionId,
        final String worldName,
        final int regionCenterChunkX,
        final int regionCenterChunkZ,
        final int phaseOrdinal,
        final long durationNanos
    ) {
        final Provider p = provider;
        if (p != null) {
            p.dispatchRegionPhaseSample(regionId, worldName, regionCenterChunkX, regionCenterChunkZ, phaseOrdinal, durationNanos);
        }
    }

    public static void onRegionTickEnd(
        final long regionId,
        final String worldId,
        final long durationNanos,
        final int playerCount,
        final int chunkCount
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onRegionTickEnd(regionId, worldId, durationNanos, playerCount, chunkCount);
        }
    }

    public static final class RegionAccumulator {
        private final long[] phaseNanos = new long[4];

        public void addPhaseNanos(final int phaseOrdinal, final long nanos) {
            if (nanos > 0L && phaseOrdinal >= 0 && phaseOrdinal < this.phaseNanos.length) {
                this.phaseNanos[phaseOrdinal] += nanos;
            }
        }

        public long getPhaseNanos(final int phaseOrdinal) {
            return (phaseOrdinal >= 0 && phaseOrdinal < this.phaseNanos.length) ? this.phaseNanos[phaseOrdinal] : 0L;
        }

        public void reset() {
            Arrays.fill(this.phaseNanos, 0L);
        }
    }
}
