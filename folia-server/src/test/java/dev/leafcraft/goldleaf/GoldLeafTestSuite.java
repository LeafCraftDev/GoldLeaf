package dev.leafcraft.goldleaf;

import org.junit.platform.suite.api.ExcludeClassNamePatterns;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

// ReplayWireClientReplicationTest runs in its own forked JVM via KinematicTelemetryTestSuite
// because earlier @VanillaFeature tests invoke GlobalConfigTestingBase with MinecraftServer.SERVER==null,
// poisoning ItemComponentSanitizer.<clinit> before ClientboundSetEntityDataPacket wire encoding.
@Suite
@SelectPackages("dev.leafcraft.goldleaf")
@ExcludeClassNamePatterns(".*ReplayWireClientReplicationTest")
@SelectClasses(io.papermc.paper.threadedregions.RegionizedChunkTaskDrainBudgetTest.class)
public class GoldLeafTestSuite {
}
