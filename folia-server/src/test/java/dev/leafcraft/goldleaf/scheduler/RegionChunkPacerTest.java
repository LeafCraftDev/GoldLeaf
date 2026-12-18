package dev.leafcraft.goldleaf.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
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

        // First full-budget breach (50 ms -> severity 1.0) cuts from 1.0 -> 0.75
        pacer.onTickEnd(50L * MS, now);
        assertEquals(0.75D, pacer.aimdScale(), 1e-6D);
        assertTrue(pacer.isPacingActive());

        // Second full-budget breach past 250 ms cooldown cuts 0.75 -> 0.5625
        now += 300L * MS;
        pacer.onTickEnd(50L * MS, now);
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
        assertEquals(1.0D, disabled.regionGenMsptScale(), 1e-9D);
        assertFalse(disabled.isGenMsptGatingActive());
    }

    @Test
    void perRegionGenMsptGatingIsolatesHotRegionAndHardPausesWithoutOneChunkLeak() {
        // Pure scale curve checks: healthy/non-finite -> 1.0, [30, 42) -> smooth ramp, >= 42 -> 0.0
        assertEquals(1.0D, RegionChunkPacer.computeRegionGenMsptScale(Double.NaN), 1e-9D);
        assertEquals(1.0D, RegionChunkPacer.computeRegionGenMsptScale(-5.0D), 1e-9D);
        assertEquals(1.0D, RegionChunkPacer.computeRegionGenMsptScale(29.9D), 1e-9D);
        assertEquals(0.5D, RegionChunkPacer.computeRegionGenMsptScale(36.0D), 1e-9D);
        assertEquals(RegionChunkPacer.MIN_GEN_MSPT_SOFT_SCALE, RegionChunkPacer.computeRegionGenMsptScale(41.99D), 1e-9D);
        assertEquals(0.0D, RegionChunkPacer.computeRegionGenMsptScale(42.0D), 1e-9D);
        assertEquals(0.0D, RegionChunkPacer.computeRegionGenMsptScale(55.0D), 1e-9D);

        // Budget calculation: healthy preserves minPerPlayer=1; soft drops floor to 0; >= 42 returns (0, 0)
        final RegionChunkPacer.RegionGenBudget healthyBudget = RegionChunkPacer.computeRegionGenBudget(100L, 4, 1.0D, 18.0D);
        assertEquals(100, healthyBudget.totalBudget());
        assertEquals(1, healthyBudget.minPerPlayer());

        final RegionChunkPacer.RegionGenBudget softBudget = RegionChunkPacer.computeRegionGenBudget(100L, 4, 0.8D, 36.0D);
        assertEquals(40, softBudget.totalBudget());
        assertEquals(0, softBudget.minPerPlayer());

        final RegionChunkPacer.RegionGenBudget hardBudget = RegionChunkPacer.computeRegionGenBudget(100L, 4, 0.5D, 42.5D);
        assertEquals(0, hardBudget.totalBudget());
        assertEquals(0, hardBudget.minPerPlayer());

        // Strict per-region isolation: hot settlement region does not affect independent wilderness region
        final RegionChunkPacer hotSettlement = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        final RegionChunkPacer wilderness = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        long now = 5_000L * MS;
        for (int i = 0; i < 10; i++) {
            now += 50L * MS;
            hotSettlement.onTickEnd(45L * MS, now);
            wilderness.onTickEnd(12L * MS, now);
        }
        assertTrue(hotSettlement.isGenMsptGatingActive());
        assertEquals(0.0D, hotSettlement.regionGenMsptScale(), 1e-9D);
        assertFalse(wilderness.isGenMsptGatingActive(), "Wilderness region must remain unthrottled by hot settlement");
        assertEquals(1.0D, wilderness.regionGenMsptScale(), 1e-9D);

        // Split inherits hot EWMA MSPT; conservative merge keeps the hotter region's EWMA
        final RegionChunkPacer splitChild = hotSettlement.copyForSplit();
        assertTrue(splitChild.isGenMsptGatingActive());
        assertEquals(0.0D, splitChild.regionGenMsptScale(), 1e-9D);

        wilderness.mergeConservativeFrom(splitChild);
        assertTrue(wilderness.isGenMsptGatingActive());
        assertEquals(0.0D, wilderness.regionGenMsptScale(), 1e-9D);
    }

    @Test
    void allocateIntegerBudgetsNeverExceedsTotalBudgetAcrossRandomizedInputs() {
        // Explicit witnesses: zero/negative budget and sumMinGrants > totalBudget
        final Map<Long, Integer> thirteen = new LinkedHashMap<>();
        final Map<Long, Double> thirteenWeights = new LinkedHashMap<>();
        for (long id = 1L; id <= 13L; id++) {
            thirteen.put(id, 5);
            thirteenWeights.put(id, (double) id);
        }
        final Map<Long, Integer> zeroAlloc = RegionChunkPacer.allocateIntegerBudgets(thirteen, thirteenWeights, 0, 2);
        assertEquals(0, zeroAlloc.values().stream().mapToInt(Integer::intValue).sum());
        final Map<Long, Integer> negAlloc = RegionChunkPacer.allocateIntegerBudgets(thirteen, thirteenWeights, -5, 2);
        assertEquals(0, negAlloc.values().stream().mapToInt(Integer::intValue).sum());
        final Map<Long, Integer> tightAlloc = RegionChunkPacer.allocateIntegerBudgets(thirteen, thirteenWeights, 4, 2);
        assertEquals(4, tightAlloc.values().stream().mapToInt(Integer::intValue).sum());

        // 1,000 randomized tuples: sum(grants) <= max(0, totalBudget) and 0 <= grant[k] <= demand[k]
        final Random rng = new Random(20261216L);
        for (int trial = 0; trial < 1_000; trial++) {
            final int n = 1 + rng.nextInt(25);
            final int totalBudget = rng.nextInt(41);
            final int minPerActive = rng.nextInt(6);
            final Map<Long, Integer> demands = new LinkedHashMap<>(n * 2);
            final Map<Long, Double> weights = new LinkedHashMap<>(n * 2);
            int sumDemands = 0;
            for (int i = 0; i < n; i++) {
                final int d = rng.nextInt(16);
                demands.put((long) i, d);
                weights.put((long) i, 0.1D + rng.nextDouble() * 50.0D);
                sumDemands += d;
            }
            final Map<Long, Integer> grants = RegionChunkPacer.allocateIntegerBudgets(demands, weights, totalBudget, minPerActive);
            int sumGrants = 0;
            for (final Map.Entry<Long, Integer> e : demands.entrySet()) {
                final int g = grants.getOrDefault(e.getKey(), 0);
                assertTrue(g >= 0 && g <= e.getValue(), "Grant out of [0, demand] on trial " + trial);
                sumGrants += g;
            }
            assertTrue(
                sumGrants <= totalBudget,
                "Over-budget on trial " + trial + ": sumGrants=" + sumGrants + " > totalBudget=" + totalBudget
            );
            assertEquals(
                Math.min(totalBudget, sumDemands),
                sumGrants,
                "Allocation must conserve available budget up to total demand on trial " + trial
            );
        }
    }

    @Test
    void bimodalTicksKeepSpikeEnvelopeAboveSoftThresholdAndScale400PlayerGenBudgetByAimd() {
        // 1. 400 generating players at aimdScale = 0.15 and low EWMA (14.26 ms) must NOT bypass AIMD
        final RegionChunkPacer.RegionGenBudget throttled400 = RegionChunkPacer.computeRegionGenBudget(
            800L,
            400,
            0.15D,
            14.26D
        );
        assertTrue(
            throttled400.totalBudget() <= 120,
            "400 players at aimdScale=0.15 must stay AIMD-bounded (<= 120), got " + throttled400.totalBudget()
        );
        assertEquals(0, throttled400.minPerPlayer(), "Throttled AIMD must drop per-player floor to 0");

        // 2. Bimodal 3x10ms + 1x100ms trace must keep effectiveRegionMsptMs >= 30ms with zero dips after warmup
        final RegionChunkPacer bimodal = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        long now = 10_000L * MS;
        int dipsBelowSoft = 0;
        for (int tick = 0; tick < 360; tick++) {
            now += 50L * MS;
            final long dur = (tick % 4 == 3) ? 100L * MS : 10L * MS;
            bimodal.onTickEnd(dur, now);
            if (tick >= 4 && bimodal.effectiveRegionMsptMs() < RegionChunkPacer.DEFAULT_GEN_MSPT_SOFT_THRESHOLD_MS) {
                dipsBelowSoft++;
            }
        }
        assertEquals(0, dipsBelowSoft, "Fast-attack/slow-decay envelope must prevent bimodal dips below 30ms");
        assertTrue(bimodal.isGenMsptGatingActive());

        // 3. Variance-aware chunk-drain pacer reflects stdDev on bimodal chunk task durations
        final RegionChunkPacer drainPacer = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        for (int cycle = 0; cycle < 10; cycle++) {
            for (int i = 0; i < 9; i++) {
                drainPacer.recordChunkTaskDuration(100_000L);
            }
            drainPacer.recordChunkTaskDuration(25_000_000L);
        }
        assertTrue(
            drainPacer.chunkDrainPacer().estimator().standardDeviation() > 3_000_000.0D,
            "Fractional EWMA must track bimodal chunk task standard deviation"
        );
        assertTrue(
            drainPacer.chunkDrainPacer().predictedCostNanos()
                > Math.round(drainPacer.chunkDrainPacer().estimator().mean() * 1.10D) + 3_000_000L,
            "Drain pacer prediction must incorporate stdDev cushion"
        );

        // 4. Graded AIMD distinguishes mild overshoot (38.5ms) from severe spike (150ms)
        final RegionChunkPacer mild = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        final RegionChunkPacer severe = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        mild.onTickEnd(38_500_000L, 1_000L * MS);
        severe.onTickEnd(150_000_000L, 1_000L * MS);
        assertTrue(mild.aimdScale() > 0.95D, "Mild 38.5ms tick should apply soft proportional cut, got " + mild.aimdScale());
        assertEquals(0.75D * 0.75D, severe.aimdScale(), 1e-6D, "Severe 150ms spike should apply clamped 2x cut");
    }
}
