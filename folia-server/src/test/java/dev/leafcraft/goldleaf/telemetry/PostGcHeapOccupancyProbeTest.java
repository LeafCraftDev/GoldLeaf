package dev.leafcraft.goldleaf.telemetry;

import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link PostGcHeapOccupancyProbe}: 250 ms TTL caching, capability-based post-GC
 * {@code getCollectionUsage()} pool selection, and clean fallback before the first major GC.
 */
final class PostGcHeapOccupancyProbeTest {

    @Test
    void ttlCacheServesZeroProbeCallsWithinWindowAndRefreshesAfterTtl() {
        final AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(10L));
        final AtomicInteger probeCalls = new AtomicInteger();
        final AtomicReference<Double> ratio = new AtomicReference<>(0.42D);

        final PostGcHeapOccupancyProbe probe = new PostGcHeapOccupancyProbe(
            () -> {
                probeCalls.incrementAndGet();
                return ratio.get();
            },
            clockNanos::get,
            PostGcHeapOccupancyProbe.DEFAULT_CACHE_TTL_NANOS
        );

        // 1,000 hot-path evaluations within 250 ms invoke the underlying strategy exactly once
        for (int i = 0; i < 1_000; i++) {
            assertEquals(0.42D, probe.sampleOccupancy(), 1e-9D);
            clockNanos.addAndGet(TimeUnit.MICROSECONDS.toNanos(200L)); // total 200 ms < 250 ms
        }
        assertEquals(1, probeCalls.get(), "TTL cache must coalesce all calls within 250 ms window");

        // Advancing past 250 ms triggers a single fresh sample and clamps out-of-range/NaN values
        ratio.set(0.68D);
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100L));
        assertEquals(0.68D, probe.sampleOccupancy(), 1e-9D);
        assertEquals(2, probeCalls.get());

        ratio.set(Double.NaN);
        clockNanos.addAndGet(PostGcHeapOccupancyProbe.DEFAULT_CACHE_TTL_NANOS + 1L);
        assertEquals(0.0D, probe.sampleOccupancy(), 1e-9D);
    }

    @Test
    void capabilityDiscoverySelectsLargestPostGcPoolAndFallsBackBeforeFirstGc() {
        final MemoryPoolMXBean smallYoung = Mockito.mock(MemoryPoolMXBean.class);
        final MemoryPoolMXBean largeTenured = Mockito.mock(MemoryPoolMXBean.class);
        final MemoryMXBean memoryBean = Mockito.mock(MemoryMXBean.class);

        // Young pool has high post-GC ratio (0.90) on 256 MiB max; tenured has low post-GC live set (0.25) on 4 GiB max
        Mockito.when(smallYoung.getCollectionUsage()).thenReturn(new MemoryUsage(0L, 230L << 20, 256L << 20, 256L << 20));
        Mockito.when(largeTenured.getCollectionUsage()).thenReturn(new MemoryUsage(0L, 1024L << 20, 4096L << 20, 4096L << 20));

        final double postGc = PostGcHeapOccupancyProbe.probeDefaultJvmPools(List.of(smallYoung, largeTenured), memoryBean);
        assertEquals(0.25D, postGc, 1e-6D, "Must select the largest collection-usage-capable heap pool");

        // Before first major GC (all getCollectionUsage() return null or used == 0), falls back to MemoryMXBean
        final MemoryPoolMXBean uncollected = Mockito.mock(MemoryPoolMXBean.class);
        Mockito.when(uncollected.getCollectionUsage()).thenReturn(new MemoryUsage(0L, 0L, 4096L << 20, 4096L << 20));
        Mockito.when(memoryBean.getHeapMemoryUsage()).thenReturn(new MemoryUsage(0L, 1536L << 20, 2048L << 20, 4096L << 20));

        final double fallback = PostGcHeapOccupancyProbe.probeDefaultJvmPools(List.of(uncollected), memoryBean);
        assertEquals(0.375D, fallback, 1e-6D, "Must fall back cleanly to MemoryMXBean before first GC");

        // Global JVM probe always returns a valid ratio in [0.0, 1.0]
        final double live = PostGcHeapOccupancyProbe.global().sampleOccupancy();
        assertTrue(live >= 0.0D && live <= 1.0D);

        // Null collectionUsage + null MemoryMXBean falls back cleanly to Runtime heap ratio in [0.0, 1.0]
        final MemoryPoolMXBean nullUsage = Mockito.mock(MemoryPoolMXBean.class);
        Mockito.when(nullUsage.getCollectionUsage()).thenReturn(null);
        final double rtFallback = PostGcHeapOccupancyProbe.probeDefaultJvmPools(List.of(nullUsage), null);
        assertTrue(rtFallback > 0.0D && rtFallback <= 1.0D);

        // Unbounded pool max (-1) resolves denominator via runtimeMax, and negative/over-1.0 strategy outputs clamp to [0, 1]
        final MemoryPoolMXBean unbounded = Mockito.mock(MemoryPoolMXBean.class);
        Mockito.when(unbounded.getCollectionUsage()).thenReturn(new MemoryUsage(0L, 1024L * 1024L, 2L * 1024L * 1024L, -1L));
        final double unboundedRatio = PostGcHeapOccupancyProbe.probeDefaultJvmPools(List.of(unbounded), memoryBean);
        assertTrue(unboundedRatio > 0.0D && unboundedRatio <= 1.0D);

        final AtomicLong clampClock = new AtomicLong(1_000L);
        final AtomicReference<Double> clampVal = new AtomicReference<>(-0.5D);
        final PostGcHeapOccupancyProbe clampProbe = new PostGcHeapOccupancyProbe(clampVal::get, clampClock::get, 100L);
        assertEquals(0.0D, clampProbe.sampleOccupancy(), 1e-9D);
        clampVal.set(1.75D);
        clampClock.set(1_099L); // exact TTL - 1 -> still cached
        assertEquals(0.0D, clampProbe.sampleOccupancy(), 1e-9D);
        clampClock.set(1_100L); // exact TTL -> refreshes and clamps 1.75 -> 1.0
        assertEquals(1.0D, clampProbe.sampleOccupancy(), 1e-9D);
    }
}
