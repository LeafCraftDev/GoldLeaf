package dev.leafcraft.goldleaf.compat;

import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

/**
 * Dedicated JUnit 5 suite executing all {@code goldleaf-ADR-044} Gates 1A, 2A, 3A, and 4A
 * across {@code dev.leafcraft.goldleaf.compat}, {@code dev.leafcraft.goldleaf.compat.intake},
 * and {@code dev.leafcraft.goldleaf.diagnostics}.
 */
@Suite
@SelectPackages({
    "dev.leafcraft.goldleaf.compat",
    "dev.leafcraft.goldleaf.diagnostics"
})
public class PaperCompatTestSuite {
}
