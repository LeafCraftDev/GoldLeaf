package dev.leafcraft.goldleaf.telemetry;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Capability-based, TTL-cached post-GC live-set heap occupancy probe ({@code goldleaf-ADR-012},
 * {@code goldleaf-ADR-053}).
 *
 * <p>Avoids hardcoded GC-vendor pool names by inspecting {@link MemoryType#HEAP} pools exposing
 * post-GC {@link MemoryPoolMXBean#getCollectionUsage()} dynamically, selecting the largest
 * collection-usage-capable pool so Eden/young-generation allocation sawtooths do not trigger
 * false backpressure. Falls back cleanly to {@link MemoryMXBean#getHeapMemoryUsage()} and
 * {@link Runtime} before the first major collection. Caches readings for {@value #DEFAULT_CACHE_TTL_MS}
 * ms so hot-path per-player evaluations perform zero JMX allocations ({@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-012, goldleaf-ADR-053, ADR-115
 * @trace S-004, S-005
 */
public final class PostGcHeapOccupancyProbe {

    /**
     * Strategy interface supplying a raw heap occupancy ratio in {@code [0.0, 1.0]}.
     */
    @FunctionalInterface
    public interface HeapOccupancyStrategy {
        double probeRatio();
    }

    public static final long DEFAULT_CACHE_TTL_MS = 250L;
    public static final long DEFAULT_CACHE_TTL_NANOS = TimeUnit.MILLISECONDS.toNanos(DEFAULT_CACHE_TTL_MS);

    private static final PostGcHeapOccupancyProbe GLOBAL = new PostGcHeapOccupancyProbe();

    private final HeapOccupancyStrategy strategy;
    private final LongSupplier nanoTimeSupplier;
    private final long cacheTtlNanos;
    private final Object refreshLock = new Object();

    private volatile double cachedRatio;
    private volatile long lastSampleNanos = Long.MIN_VALUE;

    public PostGcHeapOccupancyProbe() {
        this(createDefaultStrategy(), System::nanoTime, DEFAULT_CACHE_TTL_NANOS);
    }

    public PostGcHeapOccupancyProbe(
        final HeapOccupancyStrategy strategy,
        final LongSupplier nanoTimeSupplier,
        final long cacheTtlNanos
    ) {
        this.strategy = Objects.requireNonNull(strategy, "strategy");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.cacheTtlNanos = Math.max(0L, cacheTtlNanos);
    }

    public static PostGcHeapOccupancyProbe global() {
        return GLOBAL;
    }

    /**
     * Returns the cached post-GC heap occupancy ratio in {@code [0.0, 1.0]}, refreshing from the
     * underlying {@link HeapOccupancyStrategy} at most once per {@code cacheTtlNanos}.
     */
    public double sampleOccupancy() {
        final long now = this.nanoTimeSupplier.getAsLong();
        final long last = this.lastSampleNanos;
        if (last != Long.MIN_VALUE && (now - last) < this.cacheTtlNanos) {
            return this.cachedRatio;
        }
        synchronized (this.refreshLock) {
            final long recheck = this.lastSampleNanos;
            if (recheck != Long.MIN_VALUE && (now - recheck) < this.cacheTtlNanos) {
                return this.cachedRatio;
            }
            final double raw = this.strategy.probeRatio();
            final double clamped = Double.isFinite(raw) ? Math.max(0.0D, Math.min(1.0D, raw)) : 0.0D;
            this.cachedRatio = clamped;
            this.lastSampleNanos = now;
            return clamped;
        }
    }

    /**
     * Creates the default capability-based JMX strategy that discovers all {@link MemoryType#HEAP}
     * pools without hardcoding GC vendor names, preferring post-GC {@code getCollectionUsage()}
     * from the largest collection-usage-capable heap pool with clean {@link MemoryMXBean} and
     * {@link Runtime} fallbacks.
     */
    public static HeapOccupancyStrategy createDefaultStrategy() {
        final List<MemoryPoolMXBean> heapPools = new ArrayList<>();
        for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool != null && pool.getType() == MemoryType.HEAP) {
                heapPools.add(pool);
            }
        }
        final List<MemoryPoolMXBean> snapshot = List.copyOf(heapPools);
        final MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
        return () -> probeDefaultJvmPools(snapshot, memoryBean);
    }

    static double probeDefaultJvmPools(
        final List<MemoryPoolMXBean> heapPools,
        final MemoryMXBean memoryBean
    ) {
        final long runtimeMax = Runtime.getRuntime().maxMemory();
        long bestDenominator = -1L;
        double bestRatio = -1.0D;

        for (int i = 0, n = heapPools.size(); i < n; i++) {
            final MemoryPoolMXBean pool = heapPools.get(i);
            final MemoryUsage collectionUsage = pool.getCollectionUsage();
            if (collectionUsage == null) {
                continue;
            }
            final long used = collectionUsage.getUsed();
            if (used <= 0L) {
                continue;
            }
            final long denom = resolveDenominator(collectionUsage, runtimeMax);
            if (denom <= 0L) {
                continue;
            }
            if (denom > bestDenominator) {
                bestDenominator = denom;
                bestRatio = Math.min(1.0D, (double) used / (double) denom);
            }
        }
        if (bestRatio >= 0.0D) {
            return bestRatio;
        }

        if (memoryBean != null) {
            final MemoryUsage heapUsage = memoryBean.getHeapMemoryUsage();
            if (heapUsage != null) {
                final long denom = resolveDenominator(heapUsage, runtimeMax);
                if (denom > 0L) {
                    return Math.min(1.0D, (double) Math.max(0L, heapUsage.getUsed()) / (double) denom);
                }
            }
        }

        if (runtimeMax > 0L && runtimeMax != Long.MAX_VALUE) {
            final Runtime rt = Runtime.getRuntime();
            final long used = Math.max(0L, rt.totalMemory() - rt.freeMemory());
            return Math.min(1.0D, (double) used / (double) runtimeMax);
        }
        return 0.0D;
    }

    private static long resolveDenominator(final MemoryUsage usage, final long runtimeMax) {
        final long max = usage.getMax();
        if (max > 0L && max != Long.MAX_VALUE) {
            return max;
        }
        if (runtimeMax > 0L && runtimeMax != Long.MAX_VALUE) {
            return runtimeMax;
        }
        final long committed = usage.getCommitted();
        return committed > 0L ? committed : -1L;
    }
}
