package dev.leafcraft.goldleaf.security;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit coverage for {@link AdaptiveChunkGenBackpressure} heap, MSPT, debt decay, and velocity gates.
 */
final class AdaptiveChunkGenBackpressureCoverageTest {

    @Test
    void coversHeapMsptQueueDebtDecayLoadCapAndVelocityPriority() {
        assertTrue(AdaptiveChunkGenBackpressure.currentJvmHeapOccupancy() >= 0.0D);
        assertTrue(AdaptiveChunkGenBackpressure.currentTenuredHeapOccupancy() >= 0.0D);
        AdaptiveChunkGenBackpressure.isHeapAboveSoftRatio();

        final AtomicReference<Double> heap = new AtomicReference<>(0.30D);
        final AdaptiveChunkGenBackpressure bp = new AdaptiveChunkGenBackpressure(heap::get, heap::get);
        final UUID player = UUID.randomUUID();
        final long t0 = TimeUnit.SECONDS.toNanos(100);

        bp.recordNewChunkGenerations(player, 0, t0);
        assertEquals(0, bp.trackedPlayers());
        bp.recordNewChunkGenerations(player, 250, t0);
        assertEquals(1, bp.trackedPlayers());

        // Below saturation, healthy heap, healthy MSPT
        final ChunkLoadBackpressurePolicy.PacingDecision healthy = bp.evaluate(player, 4, 16L, 10, 15.0D, t0);
        assertEquals(16L, healthy.maxGenerationsThisTick());
        assertFalse(healthy.backpressureActive());
        assertEquals(16L, bp.evaluate(player, 4, 16L, 10, t0).maxGenerationsThisTick());

        // Soft heap pressure
        heap.set(0.84D);
        final ChunkLoadBackpressurePolicy.PacingDecision softHeap = bp.evaluate(player, 4, 16L, 10, 15.0D, t0);
        assertTrue(softHeap.backpressureActive());
        assertTrue(softHeap.maxGenerationsThisTick() >= 1L && softHeap.maxGenerationsThisTick() <= 16L);
        assertTrue(bp.evaluateLoadCap(player, 16L, t0) >= 1L);

        // Hard heap pressure
        heap.set(0.99D);
        assertEquals(0L, bp.evaluate(player, 4, 16L, 10, 15.0D, t0).maxGenerationsThisTick());
        assertEquals(0L, bp.evaluateLoadCap(player, 16L, t0));
        assertEquals(0L, bp.evaluateLoadCap(player, 0L, t0));

        // Per-region MSPT soft & hard gating
        heap.set(0.30D);
        assertTrue(bp.evaluate(player, 4, 16L, 10, 36.0D, t0).backpressureActive());
        assertEquals(0L, bp.evaluate(player, 4, 16L, 10, 45.0D, t0).maxGenerationsThisTick());

        // High queue saturation + high player debt
        final ChunkLoadBackpressurePolicy.PacingDecision saturated = bp.evaluate(player, 512, 16L, 10, 15.0D, t0);
        assertTrue(saturated.backpressureActive());
        assertTrue(saturated.maxGenerationsThisTick() < 16L);

        // Unrecorded player traversing pre-generated terrain keeps zero debt penalty
        final UUID pregenPlayer = UUID.randomUUID();
        assertFalse(bp.evaluate(pregenPlayer, 512, 16L, 10, 15.0D, t0).backpressureActive());

        // After long decay window, debt decays to ~0
        final long tLate = t0 + TimeUnit.SECONDS.toNanos(600);
        final ChunkLoadBackpressurePolicy.PacingDecision recovered = bp.evaluate(player, 512, 16L, 10, 15.0D, tLate);
        assertFalse(recovered.backpressureActive());

        // Velocity priority: ahead < behind
        final double ahead = AdaptiveChunkGenBackpressure.velocityAdjustedChunkPriority(0, 0, 1.0, 0.0, 4, 0);
        final double behind = AdaptiveChunkGenBackpressure.velocityAdjustedChunkPriority(0, 0, 1.0, 0.0, -4, 0);
        assertTrue(ahead < behind);
        assertEquals(0.0D, AdaptiveChunkGenBackpressure.velocityAdjustedChunkPriority(0, 0, 0.0, 0.0, 0, 0));

        bp.onPlayerQuit(null);
        bp.onPlayerQuit(player);
        assertEquals(0, bp.trackedPlayers());
        bp.clear();
    }

    @Test
    void sybilCrowdAt63DebtIsThrottledUnderGlobalQueueSaturationWhileZeroDebtTravelerStaysExempt() {
        final AdaptiveChunkGenBackpressure bp = AdaptiveChunkGenBackpressure.withHeapOccupancySupplier(() -> 0.30D);
        final long t0 = TimeUnit.SECONDS.toNanos(500L);
        final int sybilCount = 400;
        final UUID[] sybils = new UUID[sybilCount];
        for (int i = 0; i < sybilCount; i++) {
            sybils[i] = UUID.randomUUID();
            bp.recordNewChunkGenerations(sybils[i], 63, t0);
        }

        // Under severe global queue saturation (10,000 >> watermark), all 400 Sybil accounts at debt 63 are throttled
        int throttled = 0;
        for (int i = 0; i < sybilCount; i++) {
            final var decision = bp.evaluate(sybils[i], 10_000, 16L, 10, 15.0D, t0);
            if (decision.backpressureActive() && decision.maxGenerationsThisTick() < 16L) {
                throttled++;
            }
        }
        assertEquals(sybilCount, throttled, "All 400 Sybil players at debt=63 must be throttled under queue saturation");

        // Zero-debt disk-only traveler remains 100% exempt even at pendingGlobalGenQueue = 10,000
        final UUID diskTraveler = UUID.randomUUID();
        final var exempt = bp.evaluate(diskTraveler, 10_000, 16L, 10, 15.0D, t0);
        assertFalse(exempt.backpressureActive(), "0-debt disk-only traveler must remain unthrottled");
        assertEquals(16L, exempt.maxGenerationsThisTick());
    }

    @Test
    void exactBoundariesForZeroBaseLimitNullPlayerMsptThresholdsAndHeapClamping() {
        final AtomicReference<Double> heap = new AtomicReference<>(0.30D);
        final AdaptiveChunkGenBackpressure bp = new AdaptiveChunkGenBackpressure(heap::get, heap::get);
        final UUID player = UUID.randomUUID();
        final long t0 = TimeUnit.SECONDS.toNanos(200L);

        // Null player fails closed (S-004); non-positive generation count is a safe no-op
        org.junit.jupiter.api.Assertions.assertThrows(
            NullPointerException.class,
            () -> bp.recordNewChunkGenerations(null, 100, t0)
        );
        bp.recordNewChunkGenerations(player, -5, t0);
        assertEquals(0, bp.trackedPlayers());

        // Zero baseMaxGenerations returns 0 immediately
        final var zeroBase = bp.evaluate(player, 0, 0L, 10, 15.0D, t0);
        assertEquals(0L, zeroBase.maxGenerationsThisTick());

        // Exact MSPT thresholds: below 30ms stays unthrottled; >= 42ms returns 0 generations
        assertFalse(bp.evaluate(player, 0, 16L, 10, 29.9D, t0).backpressureActive());
        assertTrue(bp.evaluate(player, 0, 16L, 10, 35.0D, t0).backpressureActive());
        assertEquals(0L, bp.evaluate(player, 0, 16L, 10, 42.0D, t0).maxGenerationsThisTick());

        // Heap ratio boundaries: healthy (< 0.80), soft (0.85), hard (>= 0.92), and NaN fail-safe
        heap.set(Double.NaN);
        assertFalse(bp.evaluate(player, 0, 16L, 10, 15.0D, t0).backpressureActive());
        heap.set(0.85D);
        final var soft = bp.evaluate(player, 0, 16L, 10, 15.0D, t0);
        assertTrue(soft.backpressureActive() && soft.maxGenerationsThisTick() < 16L);
        heap.set(0.95D);
        assertEquals(0L, bp.evaluate(player, 0, 16L, 10, 15.0D, t0).maxGenerationsThisTick());
        assertEquals(0L, bp.evaluateLoadCap(player, 16L, t0));
    }
}
