package dev.leafcraft.goldleaf.diagnostics;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for GoldLeaf boot/shutdown telemetry and lingering non-daemon
 * thread drain hygiene ({@code goldleaf-ADR-016}, {@code REQ-RTP-S-002}, {@code REQ-RTP-S-004}).
 *
 * @governedBy goldleaf-ADR-016
 * @trace REQ-RTP-S-002, REQ-RTP-S-004
 */
@Suite
@SelectClasses({
    BootShutdownTelemetryAndPrefetchTest.class,
    BootShutdownTelemetryCoverageTest.class,
    ShutdownDrainLingeringThreadTest.class
})
public class BootShutdownTelemetryTestSuite {
}
