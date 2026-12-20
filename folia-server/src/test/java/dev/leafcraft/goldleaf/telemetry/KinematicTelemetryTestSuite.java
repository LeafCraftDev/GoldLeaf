package dev.leafcraft.goldleaf.telemetry;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit 5 suite for {@code goldleaf-ADR-056} kinematic telemetry and unified
 * {@code CrowdOffloadCoordinator} hitbox rewind verification.
 */
@Suite
@SelectClasses(
    names = {
        "dev.leafcraft.goldleaf.telemetry.GoldLeafKinematicTelemetryServiceTest",
        "dev.leafcraft.goldleaf.telemetry.ClipTriggerCoalescerTest",
        "dev.leafcraft.goldleaf.sharding.GoldLeafCrowdOffloadTest",
        "dev.leafcraft.goldleaf.audit.GoldLeafClipArchiveServiceTest"
    }
)
public class KinematicTelemetryTestSuite {
}
