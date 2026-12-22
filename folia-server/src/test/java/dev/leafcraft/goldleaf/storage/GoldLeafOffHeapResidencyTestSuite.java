package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.scheduler.RegionChunkPacerTest;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for off-heap ActiveSlab residency, sparse-slab evacuation,
 * fail-closed Java block-section heap tripwire, and off-heap slab generation backpressure
 * ({@code goldleaf-ADR-040}, {@code goldleaf-ADR-045}, {@code goldleaf-ADR-053}).
 *
 * @governedBy goldleaf-ADR-040, goldleaf-ADR-045, goldleaf-ADR-053
 * @trace S-002, S-004, S-005
 */
@Suite
@SelectClasses({
    ActiveSlabUnifiedResidencyTest.class,
    StorageMemoryEnvelopeTest.class,
    JavaBlockSectionHeapTripwireTest.class,
    RegionChunkPacerTest.class
})
public class GoldLeafOffHeapResidencyTestSuite {
}
