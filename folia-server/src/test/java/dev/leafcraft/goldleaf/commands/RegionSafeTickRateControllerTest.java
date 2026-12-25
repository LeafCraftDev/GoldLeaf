package dev.leafcraft.goldleaf.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PaperCommandContinuationSpi;
import io.papermc.paper.spi.PaperCommandContinuationSpi.TickRateSnapshot;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link RegionSafeTickRateController} and {@link TickRateSnapshot}
 * ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-010}, {@code S-002}, {@code S-005}).
 */
final class RegionSafeTickRateControllerTest {

    @Test
    void defaultSnapshotMatches20TpsAndClampsRates() {
        final RegionSafeTickRateController controller = new RegionSafeTickRateController();
        final TickRateSnapshot initial = controller.snapshot();
        assertEquals(20.0F, initial.rate());
        assertEquals(PaperCommandContinuationSpi.DEFAULT_NANOS_PER_TICK, initial.nanosPerTick());
        assertFalse(initial.frozen());
        assertFalse(initial.sprinting());

        final TickRateSnapshot fast = controller.setTickRate(40.0F);
        assertEquals(40.0F, fast.rate());
        assertEquals(25_000_000L, fast.nanosPerTick());

        final TickRateSnapshot clampedLow = controller.setTickRate(0.25F);
        assertEquals(1.0F, clampedLow.rate());
        assertEquals(1_000_000_000L, clampedLow.nanosPerTick());

        final TickRateSnapshot clampedHigh = controller.setTickRate(50_000.0F);
        assertEquals(10_000.0F, clampedHigh.rate());
        assertEquals(100_000L, clampedHigh.nanosPerTick());
    }

    @Test
    void independentRegionsExecuteExactStepCountWithoutCrossRegionLocks() {
        final RegionSafeTickRateController controller = new RegionSafeTickRateController();
        assertFalse(controller.requestStep(5), "Cannot step while not frozen");

        controller.setFrozen(true);
        final TickRateSnapshot frozenSnap = controller.snapshot();
        assertFalse(controller.shouldRegionRunSimulationTick(101L, frozenSnap));
        assertFalse(controller.shouldRegionRunSimulationTick(202L, frozenSnap));

        assertTrue(controller.requestStep(3));
        final TickRateSnapshot stepSnap = controller.snapshot();

        int region1Ticks = 0;
        int region2Ticks = 0;
        for (int i = 0; i < 6; i++) {
            if (controller.shouldRegionRunSimulationTick(101L, stepSnap)) {
                region1Ticks++;
            }
            if (controller.shouldRegionRunSimulationTick(202L, stepSnap)) {
                region2Ticks++;
            }
        }
        assertEquals(3, region1Ticks, "Region 1 must consume exactly 3 stepped ticks");
        assertEquals(3, region2Ticks, "Region 2 must independently consume exactly 3 stepped ticks");

        // Second step epoch resets per-region counter cleanly
        assertTrue(controller.requestStep(2));
        final TickRateSnapshot stepSnap2 = controller.snapshot();
        assertTrue(controller.shouldRegionRunSimulationTick(101L, stepSnap2));
        assertTrue(controller.shouldRegionRunSimulationTick(101L, stepSnap2));
        assertFalse(controller.shouldRegionRunSimulationTick(101L, stepSnap2));

        // Stop stepping zeroes remaining ticks on next epoch
        assertTrue(controller.stopStepping());
        assertFalse(controller.shouldRegionRunSimulationTick(202L, controller.snapshot()));
    }

    @Test
    void sprintEpochConsumesExactTicksPerRegionAndClearsOnRetirement() {
        final RegionSafeTickRateController controller = new RegionSafeTickRateController();
        assertFalse(controller.requestSprint(4), "First sprint should not report interruption");
        final TickRateSnapshot sprint1 = controller.snapshot();
        assertTrue(sprint1.sprinting());

        int r1Sprint = 0;
        int r2Sprint = 0;
        for (int i = 0; i < 7; i++) {
            if (controller.shouldRegionSprint(1L, sprint1)) {
                r1Sprint++;
            }
            if (controller.shouldRegionSprint(2L, sprint1)) {
                r2Sprint++;
            }
        }
        assertEquals(4, r1Sprint);
        assertEquals(4, r2Sprint);
        assertEquals(2, controller.trackedRegionCount());

        // Interrupting an active sprint reports true
        assertTrue(controller.requestSprint(2));
        assertTrue(controller.stopSprinting());
        assertFalse(controller.shouldRegionSprint(1L, controller.snapshot()));

        // Region retirement releases per-region state (S-002)
        controller.clearRegionState(1L);
        controller.clearRegionState(2L);
        assertEquals(0, controller.trackedRegionCount());
    }

    @Test
    void snapshotRejectsInvalidBoundsFailClosed() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new TickRateSnapshot(0.5F, 50_000_000L, false, 0L, 0, false, 0L, 0)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new TickRateSnapshot(20.0F, 0L, false, 0L, 0, false, 0L, 0)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new TickRateSnapshot(20.0F, 50_000_000L, true, 1L, -1, false, 0L, 0)
        );
    }
}
