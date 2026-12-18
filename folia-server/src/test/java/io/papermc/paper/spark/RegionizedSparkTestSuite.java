package io.papermc.paper.spark;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for Folia's built-in region-aware Spark profiler
 * ({@code goldleaf-ADR-011}, {@code goldleaf-ADR-001}).
 *
 * @governedBy goldleaf-ADR-011
 * @governedBy goldleaf-ADR-001
 * @trace REQ-RTP-S-004, REQ-RTP-S-005
 */
@Suite
@SelectClasses(RegionizedSparkTest.class)
public class RegionizedSparkTestSuite {
}
