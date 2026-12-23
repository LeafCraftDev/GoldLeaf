package dev.leafcraft.goldleaf.network;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/**
 * Focused JUnit Platform test suite for cross-play wire guards, Quicksilver chunk-ref
 * bypasses, and v3 proxy-tag propagation.
 */
@Suite
@SelectClasses({
    CrossPlayWireGuardTest.class,
    QuicksilverChunkRefSenderTest.class,
    BroadcastPipelineEpochTest.class,
    BroadcastPacketEncoderTest.class,
    BroadcastLodControllerTest.class,
    OutboundBandwidthAndDictWaveTest.class
})
public class CrossPlayWireGuardTestSuite {
}
