package dev.leafcraft.goldleaf.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RegionChunkPacer} ({@code goldleaf-ADR-033}): per-region AIMD cut/recovery,
 * zero-throttle healthy fast path, {@code WaterFillingAllocator} lookahead-deficit fairness,
 * {@code BudgetPacer} tick-headroom gating, split/merge state transfer, and fail-closed config clamping.
 */
public final class RegionChunkPacerTest {

    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1L);

    @Test
    void healthyRegionRemainsUnthrottled() {
        final RegionChunkPacer pacer = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        long now = 1_000_000_000L;
        for (int i = 0; i < 40; i++) {
            now += 50L * MS;
            pacer.onTickStart(now - 18L * MS);
            pacer.onTickEnd(18L * MS, now);
            assertEquals(1.0D, pacer.aimdScale(), 1e-9D);
            assertFalse(pacer.isPacingActive());
        }
    }

    @Test
    void overloadedRegionCutsMultiplicativelyAndRecoversAdditively() {
        final RegionChunkPacer pacer = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        long now = 1_000_000_000L;

        // First breach cuts from 1.0 -> 0.75
        pacer.onTickEnd(55L * MS, now);
        assertEquals(0.75D, pacer.aimdScale(), 1e-6D);
        assertTrue(pacer.isPacingActive());

        // Second breach past 250 ms cooldown cuts 0.75 -> 0.5625
        now += 300L * MS;
        pacer.onTickEnd(60L * MS, now);
        assertEquals(0.5625D, pacer.aimdScale(), 1e-6D);

        // Sustained breach floors cleanly at minScale (0.15)
        for (int i = 0; i < 15; i++) {
            now += 300L * MS;
            pacer.onTickEnd(70L * MS, now);
        }
        assertEquals(RegionChunkPacer.DEFAULT_MIN_SCALE, pacer.aimdScale(), 1e-6D);

        // Clean ticks past recovery wait (1s) + recovery windows restore scale back to 1.0
        for (int i = 0; i < 300; i++) {
            now += 50L * MS;
            pacer.onTickEnd(20L * MS, now);
        }
        assertEquals(1.0D, pacer.aimdScale(), 1e-6D);
        assertFalse(pacer.isPacingActive());
    }

    @Test
    void waterFillingPrioritizesFastLowLookaheadPlayerWhilePreservingMinGuarantee() {
        final double urgentWeight = RegionChunkPacer.computeLookaheadUrgencyWeight(2, 8, true);
        final double bufferedWeight = RegionChunkPacer.computeLookaheadUrgencyWeight(8, 8, false);
        assertTrue(urgentWeight > bufferedWeight * 50.0D,
            "Fast flyer with 2/8 lookahead should heavily outweigh buffered player: "
                + urgentWeight + " vs " + bufferedWeight);

        final Map<Long, Integer> demands = new LinkedHashMap<>();
        demands.put(1L, 16); // fast flyer with low lookahead
        demands.put(2L, 16); // stationary buffered player

        final Map<Long, Double> weights = new LinkedHashMap<>();
        weights.put(1L, urgentWeight);
        weights.put(2L, bufferedWeight);

        final Map<Long, Integer> alloc = RegionChunkPacer.allocateIntegerBudgets(demands, weights, 8, 1);
        assertEquals(8, alloc.get(1L) + alloc.get(2L));
        assertTrue(alloc.get(1L) >= 6, "Urgent flyer should receive dominant share, got " + alloc.get(1L));
        assertTrue(alloc.get(2L) >= 1, "Buffered player must still receive >= minPerActive (1), got " + alloc.get(2L));
    }

    @Test
    void computeChunkDrainBudgetRespectsRemainingTickHeadroomAndForwardProgress() {
        final RegionChunkPacer pacer = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        final long tickStart = 10_000L * MS;
        pacer.onTickStart(tickStart);

        // 34 ms elapsed into a 38 ms target -> 4 ms headroom (< 12 ms static cap)
        final long budget4ms = pacer.computeChunkDrainBudgetNanos(tickStart + 34L * MS, 12L * MS);
        assertEquals(4L * MS, budget4ms);

        // 45 ms elapsed -> 0 ms headroom, but first task still allowed for forward progress
        final long budget0ms = pacer.computeChunkDrainBudgetNanos(tickStart + 45L * MS, 12L * MS);
        assertEquals(0L, budget0ms);
        assertTrue(pacer.canDrainAnotherChunkTask(0L, budget0ms, false));
        assertFalse(pacer.canDrainAnotherChunkTask(1L * MS, budget0ms, true));
    }

    @Test
    void splitAndMergePreservePacerStateConservatively() {
        final RegionChunkPacer parent = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        parent.onTickEnd(60L * MS, 1_000L * MS); // 0.75
        for (int i = 0; i < 16; i++) {
            parent.recordChunkTaskDuration(3L * MS);
        }
        final double parentScale = parent.aimdScale();
        final long parentEwma = parent.chunkDrainPacer().estimator().meanNanos();

        final RegionChunkPacer child = parent.copyForSplit();
        assertEquals(parentScale, child.aimdScale(), 1e-6D);
        assertEquals(parentEwma, child.chunkDrainPacer().estimator().meanNanos());

        // Merge a healthier region with a stricter/slower region -> conservative min(scale), max(ewma)
        final RegionChunkPacer healthy = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        assertEquals(1.0D, healthy.aimdScale(), 1e-6D);
        healthy.mergeConservativeFrom(child);
        assertEquals(parentScale, healthy.aimdScale(), 1e-6D);
        assertEquals(parentEwma, healthy.chunkDrainPacer().estimator().meanNanos());
    }

    @Test
    void disabledAndOutOfRangeConfigFailClosed() {
        final RegionChunkPacer.Config clamped = new RegionChunkPacer.Config(
            true,
            Double.NaN,
            -5.0D,
            999,
            100,
            0.2D
        );
        assertEquals(RegionChunkPacer.DEFAULT_TARGET_MSPT_MS, clamped.targetMsptMs(), 1e-9D);
        assertEquals(0.05D, clamped.minScale(), 1e-9D);
        assertEquals(64, clamped.baseTickingPromotionsPerPlayer());
        assertEquals(16, clamped.minTickingPromotionsPerPlayer());
        assertEquals(1.0D, clamped.drainSafetyMultiplier(), 1e-9D);

        final RegionChunkPacer disabled = new RegionChunkPacer(
            new RegionChunkPacer.Config(false, 38.0D, 0.15D, 8, 1, 1.10D)
        );
        disabled.onTickEnd(200L * MS, 1_000L * MS);
        assertEquals(1.0D, disabled.aimdScale(), 1e-9D);
        assertFalse(disabled.isPacingActive());
    }
}
