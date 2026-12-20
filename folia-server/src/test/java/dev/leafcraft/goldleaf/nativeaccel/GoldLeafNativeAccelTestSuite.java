package dev.leafcraft.goldleaf.nativeaccel;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform suite for Tier 1 {@code libgoldleaf_native} ABI {@code 4u} bridge,
 * {@code LCP-ICD-1.0} PITR, and {@code LCAU-1.0} Audit native parity, residency, leak, and
 * {@code Gate 10} verification ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-054},
 * {@code goldleaf-ADR-055}).
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004, S-005
 */
@Suite
@SelectClasses({
    GoldLeafNativeBridgeTest.class,
    GoldLeafPitrAuditNativeParityBenchmarkTest.class
})
public class GoldLeafNativeAccelTestSuite {
}
