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
}
