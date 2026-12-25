package dev.leafcraft.goldleaf.telemetry;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 1 zero-external-dependency read-only region tick-phase telemetry registry and non-destructive
 * chunk activity snapshot helper ({@code goldleaf-ADR-006} §1.1–§1.2).
 *
 * <p>When no listener is registered or {@code diagnostics.chunk-telemetry-spi} is {@code false},
 * {@link #isActive()} is {@code false} (a single predicted volatile read, {@code ~0 ns} idle cost
 * and zero object allocations).</p>
 */
public final class ChunkTickTelemetry {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkTickTelemetry.class);

    private static final CopyOnWriteArrayList<RegionTickTelemetryListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile boolean telemetryActive = false;

    private ChunkTickTelemetry() {
    }

    /**
     * Fast-path idle guard (~1 ns predicted branch when idle).
     */
    public static boolean isActive() {
        return telemetryActive;
    }

    public static int listenerCount() {
        return LISTENERS.size();
    }

    /**
     * Registers a telemetry listener subject to {@code diagnostics.chunk-telemetry-spi} and the
     * bounded {@code diagnostics.chunk-telemetry-max-listeners} cap.
     *
     * @return {@code true} if registered, {@code false} if SPI is disabled, already registered, or cap reached
     */
    public static synchronized boolean registerListener(final RegionTickTelemetryListener listener) {
        Objects.requireNonNull(listener, "listener");
        final GoldLeafConfig.Diagnostics diag = GoldLeafConfig.get().diagnostics;
        if (!diag.chunkTelemetrySpi) {
            return false;
        }
        if (LISTENERS.contains(listener)) {
            return false;
        }
        if (LISTENERS.size() >= diag.chunkTelemetryMaxListeners) {
            LOGGER.warn(
                "GoldLeaf ChunkTickTelemetry rejected listener {}: cap of {} reached",
                listener.getClass().getName(),
                diag.chunkTelemetryMaxListeners
            );
            return false;
        }
        LISTENERS.add(listener);
        telemetryActive = !LISTENERS.isEmpty();
        return true;
    }

    public static synchronized boolean unregisterListener(final RegionTickTelemetryListener listener) {
        if (listener == null) {
            return false;
        }
        final boolean removed = LISTENERS.remove(listener);
        telemetryActive = !LISTENERS.isEmpty();
        return removed;
    }

    public static synchronized void clearAllListeners() {
        LISTENERS.clear();
        telemetryActive = false;
    }

    /**
     * Dispatches a single region tick-phase sample to all registered listeners. Any listener that
     * throws is logged once at {@code WARNING} and immediately quarantined (unregistered) so a
     * faulty plugin never crashes a region tick thread ({@code S-004}).
     */
    public static void dispatchRegionPhaseSample(
        final long regionId,
        final String worldName,
        final int regionCenterChunkX,
        final int regionCenterChunkZ,
        final ChunkTickPhase phase,
        final long durationNanos
    ) {
        if (!telemetryActive) {
            return;
        }
        for (final RegionTickTelemetryListener listener : LISTENERS) {
            try {
                listener.onRegionPhaseSample(regionId, worldName, regionCenterChunkX, regionCenterChunkZ, phase, durationNanos);
            } catch (final Throwable t) {
                LOGGER.warn(
                    "Quarantining faulty GoldLeaf RegionTickTelemetryListener {} after exception",
                    listener.getClass().getName(),
                    t
                );
                unregisterListener(listener);
            }
        }
    }

    /**
     * Reads a non-destructive cumulative snapshot of the lazily allocated
     * {@link ChunkActivityCounters} on {@code chunk}, or returns {@code null} if the chunk has no
     * recorded activity since load.
     */
    public static ChunkActivityCounters.@Nullable Snapshot readChunkActivity(final LevelChunk chunk) {
        Objects.requireNonNull(chunk, "chunk");
        final io.papermc.paper.spi.ChunkActivityCounters counters = chunk.paper$getActivityCountersIfPresent();
        if (counters == null) {
            return null;
        }
        final io.papermc.paper.spi.ChunkActivityCounters.Snapshot snap = counters.snapshot();
        return new ChunkActivityCounters.Snapshot(
            snap.redstoneUpdates(),
            snap.hopperTransfers(),
            snap.pistonMoves(),
            snap.blockGrowths(),
            snap.entityTicks()
        );
    }

    /**
     * Per-region phase duration accumulator attached to {@code RegionizedWorldData} and cleared on
     * region pool reset ({@code goldleaf-ADR-003} §2, {@code goldleaf-ADR-006} §1.1).
     */
    public static final class RegionAccumulator {

        private final long[] phaseNanos = new long[ChunkTickPhase.values().length];

        public void addPhaseNanos(final ChunkTickPhase phase, final long nanos) {
            if (nanos > 0L) {
                this.phaseNanos[phase.ordinal()] += nanos;
            }
        }

        public long getPhaseNanos(final ChunkTickPhase phase) {
            return this.phaseNanos[phase.ordinal()];
        }

        public void reset() {
            java.util.Arrays.fill(this.phaseNanos, 0L);
        }
    }
}
