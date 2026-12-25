package dev.leafcraft.goldleaf.telemetry;

import io.github.dailystruggle.metrics.api.MetricsSnapshot;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic Gate 1 tests for {@link GoldLeafMetricsCollector} verifying stale-region expiry
 * and real time-decayed 1m/5m/15m TPS EWMA aggregation ({@code goldleaf-ADR-001}, {@code S-002}).
 *
 * @governedBy goldleaf-ADR-001
 * @trace S-002
 */
class GoldLeafMetricsCollectorTest {

    @Test
    void deadStaleRegionIsExpiredAndDoesNotPoisonHealthyGlobalSnapshot() {
        final AtomicLong clock = new AtomicLong(100_000L);
        final GoldLeafMetricsCollector collector = new GoldLeafMetricsCollector(
            clock::get,
            GoldLeafMetricsCollector.DEFAULT_MAX_REGION_AGE_MS
        );
        // Dead region whose last sample is 1 hour stale with catastrophic 4.0 TPS / 180.0 ms MSPT
        collector.recordRegionSample("dead-region", 4.0D, 180.0D, 0, 0, 1L, 3_600_000L);
        for (int i = 0; i < 10; i++) {
            collector.recordRegionSample("healthy-" + i, 20.0D, 8.0D, 5, 0, 100L, 50L);
        }

        final MetricsSnapshot snap = collector.snapshot(400);
        assertEquals(10, snap.foliaRegions.size(), "1h-stale dead region must be pruned from snapshot");
        assertEquals(10, collector.trackedRegionCount(), "1h-stale dead region must be removed from collector map");
        assertEquals(20.0D, snap.tps1m, 1e-6D);
        assertEquals(20.0D, snap.tps5m, 1e-6D);
        assertEquals(20.0D, snap.tps15m, 1e-6D);
        assertEquals(8.0D, snap.mspt, 1e-6D);
        assertEquals(50, snap.playerCount);

        // Advancing wall clock past 30s without fresh samples expires all regions cleanly -> UNSAMPLED
        clock.addAndGet(31_000L);
        final MetricsSnapshot expiredSnap = collector.snapshot(400);
        assertEquals(0, expiredSnap.foliaRegions.size());
        assertEquals(0, collector.trackedRegionCount());
        assertTrue(Double.isNaN(expiredSnap.tps1m));
        assertTrue(Double.isNaN(expiredSnap.tps5m));
        assertTrue(Double.isNaN(expiredSnap.tps15m));
        assertTrue(Double.isNaN(expiredSnap.mspt));
    }

    @Test
    void multiWindowTpsEwmaDivergesAcross1m5m15mWindows() {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final GoldLeafMetricsCollector collector = new GoldLeafMetricsCollector(
            clock::get,
            GoldLeafMetricsCollector.DEFAULT_MAX_REGION_AGE_MS
        );
        collector.recordRegionSample("r0", 20.0D, 10.0D, 10, 0, 1L, 50L);
        // Feed 10.0 TPS once per second for 60 seconds -> 1m decays ~63%, 5m ~18%, 15m ~6%
        for (int s = 1; s <= 60; s++) {
            clock.addAndGet(1_000L);
            collector.recordRegionSample("r0", 10.0D, 45.0D, 10, 0, 1L + s, 50L);
        }
        final MetricsSnapshot snap = collector.snapshot(100);
        assertTrue(snap.tps1m > 12.5D && snap.tps1m < 15.0D, "Expected ~13.7 TPS for 1m window, got " + snap.tps1m);
        assertTrue(snap.tps5m > 17.5D && snap.tps5m < 19.0D, "Expected ~18.2 TPS for 5m window, got " + snap.tps5m);
        assertTrue(snap.tps15m > 19.0D && snap.tps15m < 19.8D, "Expected ~19.4 TPS for 15m window, got " + snap.tps15m);
        assertTrue(
            snap.tps1m < snap.tps5m && snap.tps5m < snap.tps15m,
            "1m/5m/15m windows must strictly diverge after 60s TPS drop: 1m=" + snap.tps1m
                + " 5m=" + snap.tps5m + " 15m=" + snap.tps15m
        );
    }
}
