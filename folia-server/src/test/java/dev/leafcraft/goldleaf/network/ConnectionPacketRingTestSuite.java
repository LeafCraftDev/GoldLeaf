package dev.leafcraft.goldleaf.network;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for {@link io.papermc.paper.network.ConnectionPacketRing}
 * and region-safe flush suspension ({@code goldleaf-ADR-050}, {@code REQ-GL-NET-008}).
 *
 * @governedBy goldleaf-ADR-050
 * @trace REQ-GL-NET-008, REQ-RTP-S-002, REQ-RTP-S-004, REQ-RTP-S-005
 */
@Suite
@SelectClasses({
    ConnectionPacketRingTest.class
})
public class ConnectionPacketRingTestSuite {
}
