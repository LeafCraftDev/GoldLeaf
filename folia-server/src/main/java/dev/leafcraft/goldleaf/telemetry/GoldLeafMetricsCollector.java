package dev.leafcraft.goldleaf.telemetry;

import dev.leafcraft.goldleaf.threading.RegionShellPool;
import io.github.dailystruggle.metrics.api.FoliaRegionSample;
import io.github.dailystruggle.metrics.api.MetricsSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Layer 2 per-region telemetry collector backed by {@code api/metrics-api}
 * ({@code goldleaf-ADR-001} Stage 5).
 *
 * <p>Records lock-free per-region TPS/MSPT/player/queue samples from Folia region threads,
 * maintains real time-decayed 1m/5m/15m TPS EWMAs, expires stale regions exceeding
 * {@link #DEFAULT_MAX_REGION_AGE_MS}, and publishes immutable {@link MetricsSnapshot} instances
 * with full {@link FoliaRegionSample} breakdowns ({@code S-002}).</p>
 */
public final class GoldLeafMetricsCollector {

    public static final long DEFAULT_MAX_REGION_AGE_MS = 30_000L;
    private static final double WINDOW_1M_MS = 60_000.0D;
    private static final double WINDOW_5M_MS = 300_000.0D;
    private static final double WINDOW_15M_MS = 900_000.0D;
    private static final long MIN_EWMA_DT_MS = 50L;

    private record TrackedRegionEntry(
        FoliaRegionSample sample,
        long recordedAtMillis,
        double tps1m,
        double tps5m,
        double tps15m
    ) {
    }

    private static final GoldLeafMetricsCollector GLOBAL = new GoldLeafMetricsCollector();

    private final LongSupplier clockMillis;
    private final long maxRegionAgeMs;
    private final ConcurrentHashMap<String, TrackedRegionEntry> regionSamples = new ConcurrentHashMap<>();

    public GoldLeafMetricsCollector() {
        this(System::currentTimeMillis, DEFAULT_MAX_REGION_AGE_MS);
    }

    public GoldLeafMetricsCollector(final LongSupplier clockMillis, final long maxRegionAgeMs) {
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        if (maxRegionAgeMs <= 0L) {
            throw new IllegalArgumentException("maxRegionAgeMs must be > 0, got " + maxRegionAgeMs);
        }
        this.maxRegionAgeMs = maxRegionAgeMs;
    }

    public static GoldLeafMetricsCollector global() {
        return GLOBAL;
    }

    public long maxRegionAgeMs() {
        return this.maxRegionAgeMs;
    }

    public void recordRegionSample(
        final String regionId,
        final double tps1m,
        final double mspt,
        final int playerCount,
        final int queueDepth,
        final long sampleCount,
        final long ageMillis
    ) {
        Objects.requireNonNull(regionId, "regionId");
        final long nowMs = this.clockMillis.getAsLong();
        final FoliaRegionSample sample = new FoliaRegionSample(
            regionId, tps1m, mspt, Math.max(0, playerCount), Math.max(0, queueDepth), sampleCount, ageMillis
        );
        this.regionSamples.compute(regionId, (id, previous) -> {
            if (!Double.isFinite(tps1m)) {
                if (previous == null) {
                    return new TrackedRegionEntry(
                        sample, nowMs, MetricsSnapshot.UNSAMPLED, MetricsSnapshot.UNSAMPLED, MetricsSnapshot.UNSAMPLED
                    );
                }
                return new TrackedRegionEntry(sample, nowMs, previous.tps1m(), previous.tps5m(), previous.tps15m());
            }
            if (previous == null || Double.isNaN(previous.tps1m())) {
                return new TrackedRegionEntry(sample, nowMs, tps1m, tps1m, tps1m);
            }
            final long elapsed = nowMs - previous.recordedAtMillis();
            final double dtMs = (double) Math.max(MIN_EWMA_DT_MS, elapsed);
            final double next1m = updateEwma(previous.tps1m(), tps1m, dtMs, WINDOW_1M_MS);
            final double next5m = updateEwma(previous.tps5m(), tps1m, dtMs, WINDOW_5M_MS);
            final double next15m = updateEwma(previous.tps15m(), tps1m, dtMs, WINDOW_15M_MS);
            return new TrackedRegionEntry(sample, nowMs, next1m, next5m, next15m);
        });
    }

    private static double updateEwma(
        final double previous,
        final double current,
        final double dtMs,
        final double windowMs
    ) {
        if (Double.isNaN(previous)) {
            return current;
        }
        final double alpha = 1.0D - Math.exp(-dtMs / windowMs);
        return previous + alpha * (current - previous);
    }

    public void removeRegion(final String regionId) {
        if (regionId != null) {
            this.regionSamples.remove(regionId);
        }
    }

    public void clear() {
        this.regionSamples.clear();
    }

    public int trackedRegionCount() {
        return this.regionSamples.size();
    }

    /**
     * Returns aggregated {@link RegionShellPool} reuse counters across all active worlds
     * ({@code goldleaf-ADR-003} §4).
     */
    public RegionShellPool.PoolTelemetry regionShellPoolTelemetry() {
        return RegionShellPool.globalTelemetry();
    }

    /**
     * Assembles an immutable {@link MetricsSnapshot} aggregating worst-case region MSPT and
     * minimum region 1m/5m/15m TPS EWMAs across all non-expired tracked regions alongside current
     * JVM heap metrics, pruning stale regions whose effective age exceeds {@link #maxRegionAgeMs()}.
     */
    public MetricsSnapshot snapshot(final int softCap) {
        final long nowMs = this.clockMillis.getAsLong();
        final List<FoliaRegionSample> regions = new ArrayList<>(this.regionSamples.size());
        double minTps1m = Double.POSITIVE_INFINITY;
        double minTps5m = Double.POSITIVE_INFINITY;
        double minTps15m = Double.POSITIVE_INFINITY;
        double maxMspt = Double.NEGATIVE_INFINITY;
        int totalPlayers = 0;

        for (final Map.Entry<String, TrackedRegionEntry> entry : this.regionSamples.entrySet()) {
            final TrackedRegionEntry tracked = entry.getValue();
            final FoliaRegionSample sample = tracked.sample();
            final long sampleAge = Math.max(0L, sample.ageMillis);
            final long wallElapsed = Math.max(0L, nowMs - tracked.recordedAtMillis());
            final long effectiveAgeMs = sampleAge > (Long.MAX_VALUE - wallElapsed)
                ? Long.MAX_VALUE
                : sampleAge + wallElapsed;
            if (effectiveAgeMs > this.maxRegionAgeMs) {
                this.regionSamples.remove(entry.getKey(), tracked);
                continue;
            }
            regions.add(sample);
            totalPlayers += sample.playerCount;
            if (!Double.isNaN(tracked.tps1m()) && tracked.tps1m() < minTps1m) {
                minTps1m = tracked.tps1m();
            }
            if (!Double.isNaN(tracked.tps5m()) && tracked.tps5m() < minTps5m) {
                minTps5m = tracked.tps5m();
            }
            if (!Double.isNaN(tracked.tps15m()) && tracked.tps15m() < minTps15m) {
                minTps15m = tracked.tps15m();
            }
            if (!Double.isNaN(sample.mspt) && sample.mspt > maxMspt) {
                maxMspt = sample.mspt;
            }
        }

        final double aggTps1m = Double.isInfinite(minTps1m) ? MetricsSnapshot.UNSAMPLED : minTps1m;
        final double aggTps5m = Double.isInfinite(minTps5m) ? MetricsSnapshot.UNSAMPLED : minTps5m;
        final double aggTps15m = Double.isInfinite(minTps15m) ? MetricsSnapshot.UNSAMPLED : minTps15m;
        final double aggMspt = Double.isInfinite(maxMspt) ? MetricsSnapshot.UNSAMPLED : maxMspt;
        final Runtime rt = Runtime.getRuntime();
        final long heapUsed = rt.totalMemory() - rt.freeMemory();
        final long heapMax = rt.maxMemory();

        return new MetricsSnapshot(
            aggTps1m,
            aggTps5m,
            aggTps15m,
            aggMspt,
            totalPlayers,
            Math.max(0, softCap),
            heapUsed,
            heapMax,
            nowMs,
            regions
        );
    }
}
