package dev.leafcraft.goldleaf.audit;

import dev.leafcraft.goldleaf.diagnostics.GoldLeafHistoryCommandTest;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodecTest;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrDirtyStagingTest;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinatorTest;
import dev.leafcraft.goldleaf.storage.StorageDaemonHistoryIpcClientTest;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for GoldLeaf's lossless 4D spatiotemporal PITR snapshots
 * ({@code goldleaf-ADR-054}, {@code REQ-GL-STOR-010}) and Causal Action DAG action history
 * ({@code goldleaf-ADR-055}, {@code REQ-GL-STOR-011}).
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-003, S-004, S-005, S-007
 */
@Suite
@SelectClasses({
    GoldLeafPitrDirtyStagingTest.class,
    GoldLeafPitrRestoreCoordinatorTest.class,
    GoldLeafAuditRuntimeTest.class,
    GoldLeafHistoryCommandTest.class,
    LshdHistoryRpcCodecTest.class,
    StorageDaemonHistoryIpcClientTest.class
})
public class GoldLeafHistoryTestSuite {
}
