package dev.leafcraft.goldleaf;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

@Suite
@SelectPackages("dev.leafcraft.goldleaf")
@SelectClasses(io.papermc.paper.threadedregions.RegionizedChunkTaskDrainBudgetTest.class)
public class GoldLeafTestSuite {
}
