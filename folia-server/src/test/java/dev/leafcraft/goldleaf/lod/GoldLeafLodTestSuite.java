package dev.leafcraft.goldleaf.lod;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for GoldLeaf's zero-copy {@code .lca} LOD supply pipeline
 * ({@code goldleaf-ADR-052}).
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-002, S-004, S-005
 */
@Suite
@SelectClasses({
    GoldLeafLodWireCodecTest.class,
    LcaLodChunkEncoderTest.class,
    GoldLeafLodServiceTest.class
})
public class GoldLeafLodTestSuite {
}
