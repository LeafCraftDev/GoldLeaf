package dev.leafcraft.goldleaf.threading;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for GoldLeaf's simulation-only {@code ThreadedRegionizer}
 * admission, clean demotion, and region split safety ({@code goldleaf-ADR-046}).
 *
 * @governedBy goldleaf-ADR-046
 * @trace REGION-04, REGION-05, F-001, S-002, S-004
 */
@Suite
@SelectClasses({
    SimulationOnlyRegionizerTest.class,
    CrossRegionFlightAndDisconnectSafetyTest.class,
    RegionShellPoolTest.class,
    LevelTicksSplitSafetyTest.class,
    ContextualRegionSplitTest.class,
    RegionLocalLifecycleTest.class,
    LoadGatedCausalMergeTest.class,
    SpatialNearestPlayerParityTest.class,
    CoalescedWaypointAndNonBlockingClipTest.class,
    BorrowedEdfWorkStealTest.class,
    SingleThreadHotPathParityTest.class,
    SingleThreadHotPathRound2Test.class,
    VirtualSeamAndMinCutSplitTest.class,
    dev.leafcraft.goldleaf.scheduler.DynamicSimulationDistanceControllerTest.class
})
public class GoldLeafThreadingTestSuite {
}
