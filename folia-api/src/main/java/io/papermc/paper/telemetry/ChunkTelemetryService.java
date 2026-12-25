package io.papermc.paper.telemetry;

import org.bukkit.Chunk;
import org.jspecify.annotations.Nullable;

/**
 * Public plugin-facing service for read-only region tick-phase timings and non-destructive
 * cumulative per-chunk activity counters ({@code goldleaf-ADR-006}).
 *
 * <p>Plugins may discover this service via {@link #get()} (which returns {@code null} when no
 * provider is registered). This service is strictly observational and cannot mutate or suppress
 * simulation execution. When no phase listeners are registered, runtime overhead is a single
 * volatile read per tick ({@code ~0 ns}, {@code 0 B/tick}).</p>
 */
public interface ChunkTelemetryService {

    /**
     * Discrete server tick phases reported by region-level telemetry hooks.
     */
    enum TickPhase {
        /**
         * Region entity ticking phase.
         */
        ENTITY,
        /**
         * Region block-entity ticking phase.
         */
        BLOCK_ENTITY,
        /**
         * Region scheduled block and fluid tick phase.
         */
        SCHEDULED_TICK,
        /**
         * Region random block tick / chunk-source tick phase.
         */
        RANDOM_TICK
    }

    /**
     * Callback receiving region-wide tick-phase duration samples.
     */
    @FunctionalInterface
    interface PhaseListener {
        /**
         * Invoked when a region tick-phase duration sample is recorded.
         *
         * <p>{@code durationNanos} measures the elapsed duration across the entire ticking region
         * for {@code phase}; {@code (regionCenterChunkX, regionCenterChunkZ)} identifies the
         * region's center anchor chunk rather than a single-chunk timing attribution. For
         * per-chunk activity counts, query {@link #readChunkActivity(Chunk)}.</p>
         *
         * @param regionId           owning region identifier
         * @param worldName          name or dimension key of the world containing the region
         * @param regionCenterChunkX region center anchor chunk X coordinate
         * @param regionCenterChunkZ region center anchor chunk Z coordinate
         * @param phase              sampled region tick phase
         * @param durationNanos      elapsed region-wide duration of the phase in nanoseconds
         */
        void onRegionPhaseSample(
            long regionId,
            String worldName,
            int regionCenterChunkX,
            int regionCenterChunkZ,
            TickPhase phase,
            long durationNanos
        );
    }

    /**
     * Immutable cumulative snapshot of monotonic primitive activity counters recorded for a loaded
     * chunk since load.
     *
     * <p>Counters are strictly cumulative and never cleared by readers; independent consumers
     * compute their own deltas between successive calls to {@link #readChunkActivity(Chunk)}.</p>
     *
     * @param redstoneUpdates cumulative count of redstone updates
     * @param hopperTransfers cumulative count of hopper transfer ticks
     * @param pistonMoves     cumulative count of piston extension checks
     * @param blockGrowths    cumulative count of block growth events
     * @param entityTicks     cumulative count of entity ticks
     */
    record ActivitySnapshot(
        long redstoneUpdates,
        long hopperTransfers,
        long pistonMoves,
        long blockGrowths,
        long entityTicks
    ) {
        /**
         * Returns the sum of all recorded cumulative activity counters in this snapshot.
         *
         * @return total cumulative activity count across all categories
         */
        public long total() {
            return this.redstoneUpdates + this.hopperTransfers + this.pistonMoves + this.blockGrowths + this.entityTicks;
        }
    }

    /**
     * Returns whether the chunk telemetry SPI is enabled in server configuration.
     *
     * @return {@code true} if the telemetry SPI is enabled
     */
    boolean isTelemetrySpiEnabled();

    /**
     * Returns whether telemetry sampling is actively collecting data (at least one listener registered).
     *
     * @return {@code true} if telemetry sampling is active
     */
    boolean isTelemetryActive();

    /**
     * Registers a region tick-phase listener.
     *
     * @param listener listener to register
     * @return {@code true} if the listener was added
     */
    boolean registerPhaseListener(PhaseListener listener);

    /**
     * Unregisters a previously registered region tick-phase listener.
     *
     * @param listener listener to remove
     * @return {@code true} if the listener was present and removed
     */
    boolean unregisterPhaseListener(PhaseListener listener);

    /**
     * Reads a non-destructive cumulative snapshot of the lazily allocated primitive activity
     * counters for {@code chunk}, or returns {@code null} if no activity has been recorded since
     * the chunk loaded.
     *
     * <p>Reading never resets or mutates the chunk's counters, allowing multiple independent
     * diagnostic consumers to track their own deltas safely.</p>
     *
     * @param chunk target loaded chunk
     * @return cumulative {@link ActivitySnapshot}, or {@code null} if no activity has been recorded
     */
    @Nullable ActivitySnapshot readChunkActivity(Chunk chunk);

    /**
     * Global service holder populated by the server bootstrap at startup.
     */
    final class Holder {
        private static volatile @Nullable ChunkTelemetryService instance;

        private Holder() {
        }
    }

    /**
     * Returns the registered global {@link ChunkTelemetryService} instance, if available.
     *
     * @return the active {@link ChunkTelemetryService}, or {@code null} if not registered
     */
    static @Nullable ChunkTelemetryService get() {
        return Holder.instance;
    }

    /**
     * Registers or clears the global {@link ChunkTelemetryService} instance.
     *
     * @param service service implementation to register, or {@code null} to clear
     */
    static void register(final @Nullable ChunkTelemetryService service) {
        Holder.instance = service;
    }
}
