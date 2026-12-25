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
        "dev.leafcraft.goldleaf.telemetry.UnifiedHitboxRewindFencingTest",
        "dev.leafcraft.goldleaf.telemetry.LocalVoxelDeltaViewTest",
        "dev.leafcraft.goldleaf.telemetry.PublishedTier1BlockReaderTest",
        "dev.leafcraft.goldleaf.telemetry.GoldLeafVirtualActorPacketServiceTest",
        "dev.leafcraft.goldleaf.telemetry.ReplayWireClientReplicationTest",
        "dev.leafcraft.goldleaf.sharding.GoldLeafCrowdOffloadTest",
        "dev.leafcraft.goldleaf.audit.GoldLeafClipArchiveServiceTest",
        "dev.leafcraft.goldleaf.audit.PluginReplayProofAcceptanceTest"
    }
)
public class KinematicTelemetryTestSuite {
}
