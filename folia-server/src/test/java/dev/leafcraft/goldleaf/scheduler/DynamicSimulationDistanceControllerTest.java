package dev.leafcraft.goldleaf.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Deterministic unit tests for {@link DynamicSimulationDistanceController} ({@code goldleaf-ADR-038}):
 * opt-in defaults, config validation, asymmetric hysteresis timing, multi-signal pressure triggers,
 * zero-oscillation neutral deadband, non-finite fail-closed behavior, forward velocity-cone
 * retention, and region split/merge.
 */
public final class DynamicSimulationDistanceControllerTest {

    private static DynamicSimulationDistanceController.Config enabledDefaults() {
        return new DynamicSimulationDistanceController.Config(
            true,
            DynamicSimulationDistanceController.DEFAULT_MIN_SIM_DISTANCE,
            DynamicSimulationDistanceController.DEFAULT_PRESSURE_MSPT_MS,
            DynamicSimulationDistanceController.DEFAULT_HEAP_TRIGGER_RATIO,
            DynamicSimulationDistanceController.DEFAULT_SLAB_TRIGGER_RATIO,
            DynamicSimulationDistanceController.DEFAULT_STEP_DOWN_HOLD_TICKS,
            DynamicSimulationDistanceController.DEFAULT_STEP_UP_CALM_TICKS
        );
    }

    @Test
    void defaultsAreOptInWithValidHysteresisDeadbands() {
        final DynamicSimulationDistanceController.Config cfg = DynamicSimulationDistanceController.Config.defaults();
        assertFalse(cfg.enabled(), "Dynamic simulation distance must default to opt-in disabled");
        assertEquals(4, cfg.minSimDistance());
        assertEquals(40.0D, cfg.pressureMsptMs(), 1e-9D);
        assertEquals(30.0D, cfg.calmMsptMs(), 1e-9D);
        assertEquals(0.75D, cfg.heapTriggerRatio(), 1e-9D);
        assertEquals(0.65D, cfg.heapCalmRatio(), 1e-9D);
        assertEquals(0.80D, cfg.slabTriggerRatio(), 1e-9D);
        assertEquals(0.70D, cfg.slabCalmRatio(), 1e-9D);
        assertTrue(cfg.calmMsptMs() < cfg.pressureMsptMs());
        assertTrue(cfg.heapCalmRatio() > 0.0D && cfg.heapCalmRatio() < cfg.heapTriggerRatio());
        assertTrue(cfg.slabCalmRatio() > 0.0D && cfg.slabCalmRatio() < cfg.slabTriggerRatio());
        assertEquals(40, cfg.stepDownHoldTicks());
        assertEquals(200, cfg.stepUpCalmTicks());

        // Small trigger ratios (<= 0.10) still produce a positive calm ratio strictly below trigger
        final DynamicSimulationDistanceController.Config smallRatios =
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.08D, 0.06D, 40, 200);
        assertTrue(smallRatios.heapCalmRatio() > 0.0D && smallRatios.heapCalmRatio() < 0.08D);
        assertTrue(smallRatios.slabCalmRatio() > 0.0D && smallRatios.slabCalmRatio() < 0.06D);
    }

    @Test
    void configRejectsInvalidAndNonFiniteBounds() {
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 1, 40.0D, 0.75D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, Double.NaN, 0.75D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, Double.POSITIVE_INFINITY, 0.75D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 0.0D, 0.75D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, -5.0D, 0.75D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, Double.NaN, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.0D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 1.05D, 0.80D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.75D, Double.POSITIVE_INFINITY, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.75D, -0.1D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.75D, 1.01D, 40, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.75D, 0.80D, 0, 200));
        assertThrows(IllegalArgumentException.class, () ->
            new DynamicSimulationDistanceController.Config(true, 4, 40.0D, 0.75D, 0.80D, 40, 0));
    }

    @Test
    void disabledControllerReturnsConfiguredMaxSimUnchanged() {
        final AtomicReference<DynamicSimulationDistanceController.Config> configRef =
            new AtomicReference<>(DynamicSimulationDistanceController.Config.defaults());
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(configRef::get);

        for (int i = 0; i < 200; i++) {
            assertEquals(10, controller.tickRegionSample(10, 90.0D, 0.99D, 0.99D));
        }
        assertEquals(10, controller.effectiveSimDistance());
        assertEquals(0L, controller.stepDownCount());
        assertEquals(0L, controller.stepUpCount());

        // Enable, step down once, then disable -> immediately restores configuredMaxSim
        configRef.set(enabledDefaults());
        for (int i = 0; i < 40; i++) {
            controller.tickRegionSample(10, 48.0D, 0.40D, 0.30D);
        }
        assertEquals(9, controller.effectiveSimDistance());
        assertEquals(1L, controller.stepDownCount());

        configRef.set(DynamicSimulationDistanceController.Config.defaults());
        assertEquals(10, controller.tickRegionSample(10, 48.0D, 0.95D, 0.95D));
        assertEquals(10, controller.effectiveSimDistance());
        assertEquals(0, controller.pressureStreak());
        assertEquals(0, controller.calmStreak());
    }

    @Test
    void configuredMaxAtOrBelowMinReturnsConfiguredMaxUnchanged() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        for (int i = 0; i < 100; i++) {
            assertEquals(4, controller.tickRegionSample(4, 65.0D, 0.95D, 0.95D));
            assertEquals(3, controller.tickRegionSample(3, 65.0D, 0.95D, 0.95D));
        }
        assertEquals(0L, controller.stepDownCount());
        assertEquals(0L, controller.stepUpCount());
    }

    @Test
    void asymmetricStepDownAndMonotonicRecoveryRespectExactHoldWindowsAndBounds() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        // First 39 ticks of pressure must NOT step down
        for (int tick = 1; tick <= 39; tick++) {
            assertEquals(10, controller.tickRegionSample(10, 42.0D, 0.40D, 0.30D));
            assertEquals(tick, controller.pressureStreak());
            assertEquals(0, controller.calmStreak());
        }
        assertEquals(0L, controller.stepDownCount());

        // 40th tick steps down by exactly 1 and resets pressureStreak
        assertEquals(9, controller.tickRegionSample(10, 42.0D, 0.40D, 0.30D));
        assertEquals(1L, controller.stepDownCount());
        assertEquals(0, controller.pressureStreak());

        // Step down remaining 5 steps (9 -> 4) in exact 40-tick increments, never exceeding step size 1
        int prevSim = 9;
        for (int tick = 1; tick <= 5 * 40; tick++) {
            final int sim = controller.tickRegionSample(10, 45.0D, 0.40D, 0.30D);
            assertTrue(prevSim - sim <= 1 && prevSim - sim >= 0, "Step size must never exceed 1");
            prevSim = sim;
        }
        assertEquals(4, controller.effectiveSimDistance());
        assertEquals(6L, controller.stepDownCount());

        // Sustained pressure at floor must never drop below minSimDistance (4)
        for (int tick = 0; tick < 200; tick++) {
            assertEquals(4, controller.tickRegionSample(10, 80.0D, 0.98D, 0.98D));
        }
        assertEquals(6L, controller.stepDownCount());

        // First 199 calm ticks must NOT step up
        for (int tick = 1; tick <= 199; tick++) {
            assertEquals(4, controller.tickRegionSample(10, 18.0D, 0.30D, 0.25D));
            assertEquals(tick, controller.calmStreak());
            assertEquals(0, controller.pressureStreak());
        }
        assertEquals(0L, controller.stepUpCount());

        // 200th calm tick steps up by exactly 1 and resets calmStreak
        assertEquals(5, controller.tickRegionSample(10, 18.0D, 0.30D, 0.25D));
        assertEquals(1L, controller.stepUpCount());
        assertEquals(0, controller.calmStreak());

        // Remaining 5 recovery steps (5 -> 10) monotonically reach configuredMaxSim and never exceed it
        prevSim = 5;
        for (int tick = 1; tick <= 5 * 200 + 300; tick++) {
            final int sim = controller.tickRegionSample(10, 15.0D, 0.25D, 0.20D);
            assertTrue(sim - prevSim <= 1 && sim - prevSim >= 0, "Recovery step size must never exceed 1");
            assertTrue(sim <= 10, "Must never exceed configuredMaxSim");
            prevSim = sim;
        }
        assertEquals(10, controller.effectiveSimDistance());
        assertEquals(6L, controller.stepUpCount());
        assertEquals(0, controller.calmStreak());
    }

    @Test
    void heapAndSlabPressureTriggerStepDownAndRespectNeutralDeadband() {
        final DynamicSimulationDistanceController.Config cfg = enabledDefaults();
        final DynamicSimulationDistanceController controller = new DynamicSimulationDistanceController(cfg);

        // Low MSPT & low slab, but high heap (>= 0.75) -> steps down 8 -> 7
        for (int i = 0; i < 40; i++) {
            controller.tickRegionSample(8, 12.0D, 0.78D, 0.20D);
        }
        assertEquals(7, controller.effectiveSimDistance());
        assertEquals(1L, controller.stepDownCount());

        // Heap drops into neutral deadband [0.65, 0.75) -> must neither step down nor step up
        for (int i = 0; i < 400; i++) {
            assertEquals(7, controller.tickRegionSample(8, 12.0D, 0.70D, 0.20D));
        }
        assertEquals(1L, controller.stepDownCount());
        assertEquals(0L, controller.stepUpCount());

        // Low MSPT & low heap, but high slab (>= 0.80) -> steps down 7 -> 6
        for (int i = 0; i < 40; i++) {
            controller.tickRegionSample(8, 12.0D, 0.30D, 0.82D);
        }
        assertEquals(6, controller.effectiveSimDistance());
        assertEquals(2L, controller.stepDownCount());

        // Slab drops into neutral deadband [0.70, 0.80) -> must neither step down nor step up
        for (int i = 0; i < 400; i++) {
            assertEquals(6, controller.tickRegionSample(8, 12.0D, 0.30D, 0.75D));
        }
        assertEquals(2L, controller.stepDownCount());
        assertEquals(0L, controller.stepUpCount());
    }

    @Test
    void nonFiniteTelemetryFailsClosedAndNeverStepsUpOnNaN() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        // Step down once to 9
        for (int i = 0; i < 40; i++) {
            controller.tickRegionSample(10, 45.0D, 0.40D, 0.30D);
        }
        assertEquals(9, controller.effectiveSimDistance());

        // Sustained NaN / -Infinity signals must NEVER allow step-up
        for (int i = 0; i < 400; i++) {
            assertEquals(9, controller.tickRegionSample(10, Double.NaN, 0.20D, 0.20D));
            assertEquals(0, controller.calmStreak());
        }
        for (int i = 0; i < 400; i++) {
            assertEquals(9, controller.tickRegionSample(10, 10.0D, Double.NaN, 0.20D));
            assertEquals(0, controller.calmStreak());
        }
        for (int i = 0; i < 400; i++) {
            assertEquals(9, controller.tickRegionSample(10, 10.0D, 0.20D, Double.NEGATIVE_INFINITY));
            assertEquals(0, controller.calmStreak());
        }
        assertEquals(0L, controller.stepUpCount());

        // +Infinity pressure fails closed toward reducing simulation distance
        for (int i = 0; i < 40; i++) {
            controller.tickRegionSample(10, Double.POSITIVE_INFINITY, 0.20D, 0.20D);
        }
        assertEquals(8, controller.effectiveSimDistance());
        assertEquals(2L, controller.stepDownCount());
    }

    @Test
    void zeroOscillationUnderNoisyTracesHoveringAroundThresholds() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        // 1,200 ticks of deterministic noisy spikes (< stepDownHoldTicks) mixed with neutral/calm ticks
        for (int tick = 0; tick < 1_200; tick++) {
            final int cycle = tick % 50;
            final double mspt;
            final double heap;
            final double slab;
            if (cycle < 25) {
                // Brief pressure spike below 40-tick hold window
                mspt = 40.5D + (cycle % 5);
                heap = 0.76D;
                slab = 0.50D;
            } else if (cycle < 38) {
                // Neutral deadband hovering right around trigger/calm band
                mspt = 30.5D + (cycle % 9);
                heap = 0.66D + 0.008D * (cycle % 10);
                slab = 0.71D + 0.008D * (cycle % 10);
            } else if (cycle == 49) {
                // Transient NaN telemetry glitch fails closed to neutral
                mspt = Double.NaN;
                heap = 0.20D;
                slab = 0.20D;
            } else {
                mspt = 22.0D;
                heap = 0.45D;
                slab = 0.40D;
            }
            assertEquals(10, controller.tickRegionSample(10, mspt, heap, slab));
        }
        assertEquals(0L, controller.stepDownCount());
        assertEquals(0L, controller.stepUpCount());

        // Step down cleanly to 7
        for (int tick = 0; tick < 3 * 40; tick++) {
            controller.tickRegionSample(10, 44.0D, 0.50D, 0.50D);
        }
        assertEquals(7, controller.effectiveSimDistance());
        final long downsBeforeHover = controller.stepDownCount();
        final long upsBeforeHover = controller.stepUpCount();

        // 2,000 ticks oscillating across calm (<30), neutral [30,40), and short pressure (<40 ticks)
        for (int tick = 0; tick < 2_000; tick++) {
            final int cycle = tick % 180;
            final double mspt;
            if (cycle < 120) {
                // Calm run shorter than stepUpCalmTicks (200)
                mspt = 25.0D + (cycle % 4);
            } else if (cycle < 150) {
                // Neutral band breaks calm streak cleanly
                mspt = 34.0D + (cycle % 5);
            } else {
                // 30-tick spike shorter than stepDownHoldTicks (40)
                mspt = 41.0D + (cycle % 4);
            }
            assertEquals(7, controller.tickRegionSample(10, mspt, 0.50D, 0.50D));
        }
        assertEquals(downsBeforeHover, controller.stepDownCount(), "Zero spurious step-downs under noisy trace");
        assertEquals(upsBeforeHover, controller.stepUpCount(), "Zero spurious step-ups under noisy trace");
    }

    @Test
    void asymmetricForwardVelocityConeRetainsAheadAndDemotesTrailingWake() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        final int effectiveSim = 5;
        final int configuredMax = 10;

        // Core ring (d <= effectiveSim) is always included, even with NaN/zero velocity
        assertTrue(controller.isWithinAsymmetricSimRing(0, 0, effectiveSim, configuredMax, 0.0D, 0.0D, false));
        assertTrue(controller.isWithinAsymmetricSimRing(-5, 5, effectiveSim, configuredMax, Double.NaN, 0.0D, true));

        // Beyond configuredMaxSim is always excluded, even moving fast straight ahead
        assertFalse(controller.isWithinAsymmetricSimRing(11, 0, effectiveSim, configuredMax, 1.0D, 0.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(11, 0, 10, configuredMax, 1.0D, 0.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(Integer.MIN_VALUE, 0, effectiveSim, configuredMax, 1.0D, 0.0D, true));

        // Ring d == effectiveSim + 2 is excluded even when moving fast ahead
        assertFalse(controller.isWithinAsymmetricSimRing(7, 0, effectiveSim, configuredMax, 1.0D, 0.0D, true));

        // Ring d == effectiveSim + 1 (6) moving fast east (+X): forward cone retained, trailing wake demoted
        assertTrue(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, 1.0D, 0.0D, true));
        assertTrue(controller.isWithinAsymmetricSimRing(6, 6, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // 45 deg
        assertTrue(controller.isWithinAsymmetricSimRing(6, -6, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // -45 deg
        assertTrue(controller.isWithinAsymmetricSimRing(4, 6, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // cos ~ 0.555
        assertFalse(controller.isWithinAsymmetricSimRing(2, 6, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // cos ~ 0.316
        assertFalse(controller.isWithinAsymmetricSimRing(0, 6, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // 90 deg
        assertFalse(controller.isWithinAsymmetricSimRing(-6, 0, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // trailing wake
        assertFalse(controller.isWithinAsymmetricSimRing(-6, 6, effectiveSim, configuredMax, 1.0D, 0.0D, true)); // rear diagonal

        // Unnormalized diagonal velocity vector (+3, +3) retains (+6, +6) and demotes (-6, -6)
        assertTrue(controller.isWithinAsymmetricSimRing(6, 6, effectiveSim, configuredMax, 3.0D, 3.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(-6, -6, effectiveSim, configuredMax, 3.0D, 3.0D, true));

        // Not moving fast -> symmetric ring only
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, 1.0D, 0.0D, false));

        // Already at configuredMaxSim -> never extends beyond configuredMaxSim
        assertFalse(controller.isWithinAsymmetricSimRing(11, 0, configuredMax, configuredMax, 1.0D, 0.0D, true));

        // Zero, near-zero, NaN, and Infinity heading vectors fail closed to symmetric effectiveSim
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, 0.0D, 0.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, 1e-9D, 0.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, Double.NaN, 1.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, 1.0D, Double.NaN, true));
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, Double.POSITIVE_INFINITY, 0.0D, true));
        assertFalse(controller.isWithinAsymmetricSimRing(6, 0, effectiveSim, configuredMax, 1e200D, 1e200D, true));
    }

    @Test
    void resetSplitAndMergePreserveStateSafely() {
        final DynamicSimulationDistanceController parent =
            new DynamicSimulationDistanceController(enabledDefaults());

        for (int i = 0; i < 80; i++) {
            parent.tickRegionSample(10, 48.0D, 0.40D, 0.30D);
        }
        assertEquals(8, parent.effectiveSimDistance());
        assertEquals(2L, parent.stepDownCount());

        // Build partial pressure streak before split
        for (int i = 0; i < 15; i++) {
            parent.tickRegionSample(10, 48.0D, 0.40D, 0.30D);
        }
        assertEquals(15, parent.pressureStreak());

        final DynamicSimulationDistanceController child = parent.copyForSplit();
        assertEquals(8, child.effectiveSimDistance());
        assertEquals(15, child.pressureStreak());

        // Merging stricter child into healthier region keeps lower effectiveSim and max pressureStreak
        final DynamicSimulationDistanceController healthy =
            new DynamicSimulationDistanceController(enabledDefaults());
        healthy.tickRegionSample(10, 15.0D, 0.30D, 0.25D);
        assertEquals(10, healthy.effectiveSimDistance());

        healthy.mergeFrom(child);
        assertEquals(8, healthy.effectiveSimDistance());
        assertEquals(15, healthy.pressureStreak());
        assertEquals(0, healthy.calmStreak());

        // Reset restores configuredMaxSim and clears counters/streaks
        parent.reset(10);
        assertEquals(10, parent.effectiveSimDistance());
        assertEquals(0L, parent.stepDownCount());
        assertEquals(0L, parent.stepUpCount());
        assertEquals(0, parent.pressureStreak());
        assertEquals(0, parent.calmStreak());
    }

    @Test
    void leakyIntegratorStepsDownToFloorUnder97PercentJitteryOverload() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        // 97.2% overload: 35 ticks at 46 ms (>= 40 ms pressure) + 1 tick at 39 ms (neutral) for 2,000 ticks
        for (int tick = 0; tick < 2_000; tick++) {
            final double mspt = (tick % 36 == 35) ? 39.0D : 46.0D;
            controller.tickRegionSample(10, mspt, 0.40D, 0.30D);
        }
        assertEquals(
            DynamicSimulationDistanceController.DEFAULT_MIN_SIM_DISTANCE,
            controller.effectiveSimDistance(),
            "97.2% jittery overload must step simulation distance down to floor instead of zero-resetting streak"
        );
        assertEquals(6L, controller.stepDownCount());
    }

    @Test
    void currentEffectiveSimulationDistanceIsReadOnlyAndPreservesSteppedDownCap() {
        final DynamicSimulationDistanceController controller =
            new DynamicSimulationDistanceController(enabledDefaults());

        // Before first tick sample, read-only query falls back to configuredMaxSim
        assertEquals(8, controller.currentEffectiveSimulationDistance(8));
        assertFalse(controller.isInitialized());

        // Step down twice (8 -> 6)
        for (int i = 0; i < 80; i++) {
            controller.tickRegionSample(8, 45.0D, 0.50D, 0.50D);
        }
        assertEquals(6, controller.effectiveSimDistance());
        final int streakBefore = controller.pressureStreak();
        final long downsBefore = controller.stepDownCount();

        // Repeated read-only queries (e.g., player move packets) return 6 without mutating streaks or counts
        for (int i = 0; i < 50; i++) {
            assertEquals(6, controller.currentEffectiveSimulationDistance(8));
        }
        assertEquals(streakBefore, controller.pressureStreak());
        assertEquals(downsBefore, controller.stepDownCount());

        // Clamps safely if configuredMaxSim drops below current effectiveSimDistance
        assertEquals(5, controller.currentEffectiveSimulationDistance(5));

        // Disabled controller always returns configuredMaxSim
        final DynamicSimulationDistanceController disabled = new DynamicSimulationDistanceController();
        assertEquals(8, disabled.currentEffectiveSimulationDistance(8));
    }
}
