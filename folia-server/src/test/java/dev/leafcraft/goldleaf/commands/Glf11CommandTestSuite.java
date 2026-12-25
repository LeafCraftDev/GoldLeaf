package dev.leafcraft.goldleaf.commands;

import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

/**
 * Dedicated JUnit 5 suite executing all {@code goldleaf-ADR-060} (`GLF-11`) Gate 1 unit and
 * multi-region parity tests under {@code dev.leafcraft.goldleaf.commands}.
 */
@Suite
@SelectPackages("dev.leafcraft.goldleaf.commands")
public class Glf11CommandTestSuite {
}
