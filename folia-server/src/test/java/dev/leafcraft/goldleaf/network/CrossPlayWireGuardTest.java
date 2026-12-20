package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.sharding.GoldLeafProxyTagCodec;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies GoldLeaf cross-play and multi-version Netty interceptor guards and {@code goldleaf:proxy_tag}
 * v3 client metadata decoding ({@code goldleaf-ADR-009}, {@code goldleaf-ADR-036}, {@code goldleaf-ADR-056},
 * {@code S-001}, {@code S-004}).
 */
final class CrossPlayWireGuardTest {

    @Test
    void sharedBroadcastDetectsFloodgateGeyserAndViaInterceptorNames() {
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("via-encoder"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("via-decoder"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("floodgate_packet_handler"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("floodgate_out_packet_handler"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("geyser_compression_disabler"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("GeyserCustomHandler"));

        // Standard vanilla Netty handler names must remain eligible.
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("encoder"));
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("prepender"));
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("compress"));
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("encrypt"));
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("packet_handler"));
    }

    @Test
    void proxyTagV3DecodesClientProtocolAndCrossPlayFlagsWithHmacVerification() throws IOException {
        final UUID playerId = UUID.randomUUID();
        final long now = 1_766_000_000_000L;
        final String secret = "goldleaf-crossplay-secret";
        final int flags = KinematicTelemetryService.CLIENT_FLAG_BEDROCK_GEYSER
            | KinematicTelemetryService.CLIENT_FLAG_PROXY_REWRITTEN;

        final byte[] encoded = GoldLeafProxyTagCodec.encode(
            "qs-edge-1",
            "na-east",
            playerId,
            now,
            42,
            777,
            flags,
            secret
        );
        final GoldLeafProxyTagCodec.ProxyTag tag = GoldLeafProxyTagCodec.decodeAndVerify(
            encoded, playerId, secret, now + 100L, 30_000L
        );
        assertNotNull(tag);
        assertEquals(GoldLeafProxyTagCodec.VERSION_3, tag.version());
        assertEquals("qs-edge-1", tag.proxyId());
        assertEquals("na-east", tag.localeGroup());
        assertEquals(42, tag.originEntityId());
        assertEquals(777, tag.clientProtocolVersion());
        assertEquals(flags, tag.clientFlags());

        // Tampering with clientFlags fails HMAC verification closed (S-004).
        final byte[] tampered = encoded.clone();
        tampered[tampered.length - GoldLeafProxyTagCodec.HMAC_TAG_LENGTH - 1] ^= 0x01;
        assertThrows(IOException.class, () -> GoldLeafProxyTagCodec.decodeAndVerify(
            tampered, playerId, secret, now + 100L, 30_000L
        ));

        // Legacy v1 and v2 frames remain readable with default protocol=0 and flags=0.
        final byte[] v1 = GoldLeafProxyTagCodec.encode("qs-edge-1", "global", playerId, now, secret);
        final GoldLeafProxyTagCodec.ProxyTag tagV1 = GoldLeafProxyTagCodec.decodeAndVerify(
            v1, playerId, secret, now, 30_000L
        );
        assertEquals(GoldLeafProxyTagCodec.VERSION, tagV1.version());
        assertEquals(0, tagV1.clientProtocolVersion());
        assertEquals(0, tagV1.clientFlags());

        final byte[] v2 = GoldLeafProxyTagCodec.encode("qs-edge-1", "global", playerId, now, 99, secret);
        final GoldLeafProxyTagCodec.ProxyTag tagV2 = GoldLeafProxyTagCodec.decodeAndVerify(
            v2, playerId, secret, now, 30_000L
        );
        assertEquals(GoldLeafProxyTagCodec.VERSION_2, tagV2.version());
        assertEquals(99, tagV2.originEntityId());
        assertEquals(0, tagV2.clientProtocolVersion());
        assertEquals(0, tagV2.clientFlags());
    }
}
