package dev.leafcraft.goldleaf.bot;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Fast targeted JUnit suite for {@code dev.leafcraft.goldleaf.bot} ({@code goldleaf-ADR-015}).
 */
@Suite
@SelectClasses(SyntheticPlayerServiceTest.class)
public class BotSpiTestSuite {
}
