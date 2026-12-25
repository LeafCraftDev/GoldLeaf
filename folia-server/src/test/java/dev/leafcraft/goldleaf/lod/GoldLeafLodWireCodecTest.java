package dev.leafcraft.goldleaf.lod;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-trip and fail-closed validation tests for {@link GoldLeafLodWireCodec}
 * ({@code goldleaf-ADR-052}, {@code S-004}).
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-004
 */
class GoldLeafLodWireCodecTest {

    @Test
    void helloAndSessionConfigRoundTrip() {
        final GoldLeafLodWireCodec.HelloPayload hello = new GoldLeafLodWireCodec.HelloPayload(
            GoldLeafLodWireCodec.PROTOCOL_VERSION,
            GoldLeafLodWireCodec.CAP_LCA_V3_RAW
                | GoldLeafLodWireCodec.CAP_REALTIME_DELTA
                | GoldLeafLodWireCodec.CAP_CLIENT_VOXY,
            192,
            48,
            0x1234_5678_9ABC_DEF0L
        );
        final byte[] encodedHello = GoldLeafLodWireCodec.encodeHello(hello);
        assertEquals(GoldLeafLodWireCodec.OP_HELLO, GoldLeafLodWireCodec.peekOpcode(encodedHello));
        assertEquals(hello, GoldLeafLodWireCodec.decodeHello(encodedHello));

        final GoldLeafLodWireCodec.SessionConfigPayload cfg = new GoldLeafLodWireCodec.SessionConfigPayload(
            GoldLeafLodWireCodec.PROTOCOL_VERSION,
            hello.capabilities(),
            GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW,
            "minecraft:overworld",
            -4,
            24,
            true,
            192,
            48,
            64,
            512,
            true,
            true,
            false,
            0x1234_5678_9ABC_DEF0L,
            7L
        );
        final byte[] encodedCfg = GoldLeafLodWireCodec.encodeSessionConfig(cfg);
        assertEquals(GoldLeafLodWireCodec.OP_SESSION_CONFIG, GoldLeafLodWireCodec.peekOpcode(encodedCfg));
        assertEquals(cfg, GoldLeafLodWireCodec.decodeSessionConfig(encodedCfg));
    }

    @Test
    void chunkDataRoundTripsRawLcaAndVanillaSections() {
        final byte[] rawLcaBytes = new byte[] {0x10, 0x01, 0x02, 0x03, 0x04, 0x05};
        final byte[] vanillaBytes = new byte[] {0x00, 0x01, 0x00};
        final byte[] light2048 = new byte[GoldLeafLodWireCodec.LIGHT_NIBBLE_BYTES];
        light2048[0] = (byte) 0xAB;
        light2048[2047] = (byte) 0x5C;

        final byte[] biomeCells = new byte[64];
        for (int i = 0; i < 64; i++) {
            biomeCells[i] = (byte) (i & 1);
        }

        final GoldLeafLodWireCodec.ChunkDataFrame frame = new GoldLeafLodWireCodec.ChunkDataFrame(
            11L,
            -12,
            34,
            999L,
            GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW,
            (byte) (GoldLeafLodWireCodec.DATA_FLAG_HAS_SKYLIGHT | GoldLeafLodWireCodec.DATA_FLAG_DISTANT_GENERATED),
            -4,
            List.of("minecraft:plains", "minecraft:desert"),
            List.of(
                new GoldLeafLodWireCodec.SectionLodPayload(
                    -4,
                    GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE,
                    42,
                    null,
                    GoldLeafLodWireCodec.SectionBiomePayload.uniform(0),
                    GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO,
                    null,
                    GoldLeafLodWireCodec.LIGHT_KIND_ABSENT,
                    null
                ),
                new GoldLeafLodWireCodec.SectionLodPayload(
                    4,
                    GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME,
                    0,
                    rawLcaBytes,
                    new GoldLeafLodWireCodec.SectionBiomePayload(new int[] {0, 1}, biomeCells),
                    GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048,
                    light2048,
                    GoldLeafLodWireCodec.LIGHT_KIND_FULL_15,
                    null
                ),
                new GoldLeafLodWireCodec.SectionLodPayload(
                    5,
                    GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED,
                    0,
                    vanillaBytes,
                    GoldLeafLodWireCodec.SectionBiomePayload.uniform(1),
                    GoldLeafLodWireCodec.LIGHT_KIND_FULL_15,
                    null,
                    GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO,
                    null
                ),
                new GoldLeafLodWireCodec.SectionLodPayload(
                    6,
                    GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR,
                    0,
                    null,
                    GoldLeafLodWireCodec.SectionBiomePayload.uniform(0),
                    GoldLeafLodWireCodec.LIGHT_KIND_FULL_15,
                    null,
                    GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO,
                    null
                )
            )
        );

        final byte[] encoded = GoldLeafLodWireCodec.encodeChunkData(frame);
        final GoldLeafLodWireCodec.ChunkDataFrame decoded = GoldLeafLodWireCodec.decodeChunkData(encoded);
        assertNotNull(decoded);
        assertEquals(11L, decoded.sessionGen());
        assertEquals(-12, decoded.chunkX());
        assertEquals(34, decoded.chunkZ());
        assertEquals(999L, decoded.epoch());
        assertEquals(GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, decoded.format());
        assertEquals(4, decoded.sections().size());

        assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE, decoded.sections().get(0).blockKind());
        assertEquals(42, decoded.sections().get(0).uniformStateId());

        assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME, decoded.sections().get(1).blockKind());
        assertArrayEquals(rawLcaBytes, decoded.sections().get(1).blockPayload());
        assertArrayEquals(light2048, decoded.sections().get(1).skyLightBytes());
        assertArrayEquals(biomeCells, decoded.sections().get(1).biomes().cellIndices64());

        assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED, decoded.sections().get(2).blockKind());
        assertArrayEquals(vanillaBytes, decoded.sections().get(2).blockPayload());
    }

    @Test
    void requestStatusInvalidateAndCancelRoundTripAndFailClosedOnMalformed() {
        final GoldLeafLodWireCodec.ChunkRequestBatch req = new GoldLeafLodWireCodec.ChunkRequestBatch(
            3L,
            List.of(
                new GoldLeafLodWireCodec.ChunkRequestEntry(10, -20, (byte) 0, 0L),
                new GoldLeafLodWireCodec.ChunkRequestEntry(11, -20, (byte) 2, 55L)
            )
        );
        final byte[] reqWire = GoldLeafLodWireCodec.encodeChunkRequestBatch(req);
        assertEquals(req, GoldLeafLodWireCodec.decodeChunkRequestBatch(reqWire, 64));
        // Exceeding maxBatchSize fails closed
        assertNull(GoldLeafLodWireCodec.decodeChunkRequestBatch(reqWire, 1));
        // Truncated input fails closed
        assertNull(GoldLeafLodWireCodec.decodeChunkRequestBatch(new byte[] {GoldLeafLodWireCodec.OP_CHUNK_REQUEST_BATCH, 0, 0}, 64));

        final GoldLeafLodWireCodec.ChunkStatusBatch status = new GoldLeafLodWireCodec.ChunkStatusBatch(
            3L,
            List.of(new GoldLeafLodWireCodec.ChunkStatusEntry(10, -20, GoldLeafLodWireCodec.STATUS_QUEUED_GEN, 1L))
        );
        assertEquals(status, GoldLeafLodWireCodec.decodeStatusBatch(GoldLeafLodWireCodec.encodeStatusBatch(status)));

        final GoldLeafLodWireCodec.ChunkInvalidateBatch inv = new GoldLeafLodWireCodec.ChunkInvalidateBatch(
            3L,
            List.of(new GoldLeafLodWireCodec.ChunkStatusEntry(10, -20, GoldLeafLodWireCodec.STATUS_UNCHANGED, 8L))
        );
        assertEquals(inv, GoldLeafLodWireCodec.decodeInvalidateBatch(GoldLeafLodWireCodec.encodeInvalidateBatch(inv)));

        final GoldLeafLodWireCodec.CancelRequestsPayload cancel = new GoldLeafLodWireCodec.CancelRequestsPayload(9L);
        assertEquals(cancel, GoldLeafLodWireCodec.decodeCancelRequests(GoldLeafLodWireCodec.encodeCancelRequests(cancel)));

        // Invalid opcodes / null / empty fail closed
        assertNull(GoldLeafLodWireCodec.decodeHello(null));
        assertNull(GoldLeafLodWireCodec.decodeHello(new byte[] {0x01, 0x02}));
        assertNull(GoldLeafLodWireCodec.decodeChunkData(new byte[] {0x04, 0x00}));
        assertTrue(GoldLeafLodWireCodec.computeRegistryHash64(List.of("minecraft:air", "minecraft:stone")) != 0L);
    }

    @Test
    void everyFrameTruncationWrongOpcodeAndMalformedFuzzFailsClosedWithoutException() {
        assertEquals(0, GoldLeafLodWireCodec.peekOpcode(null));
        assertEquals(0, GoldLeafLodWireCodec.peekOpcode(new byte[0]));

        final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
            GoldLeafLodWireCodec.PROTOCOL_VERSION,
            GoldLeafLodWireCodec.CAP_LCA_V3_RAW,
            64,
            16,
            12345L
        ));
        final byte[] cfg = GoldLeafLodWireCodec.encodeSessionConfig(new GoldLeafLodWireCodec.SessionConfigPayload(
            GoldLeafLodWireCodec.PROTOCOL_VERSION,
            GoldLeafLodWireCodec.CAP_LCA_V3_RAW,
            GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW,
            "minecraft:overworld",
            -4, 24, true, 64, 16, 32, 120, true, true, false, 12345L, 2L
        ));
        final byte[] req = GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(
            2L, List.of(new GoldLeafLodWireCodec.ChunkRequestEntry(1, 2, (byte) 0, 3L))
        ));
        final byte[] status = GoldLeafLodWireCodec.encodeStatusBatch(new GoldLeafLodWireCodec.ChunkStatusBatch(
            2L, List.of(new GoldLeafLodWireCodec.ChunkStatusEntry(1, 2, GoldLeafLodWireCodec.STATUS_MISSING, 0L))
        ));
        final byte[] inv = GoldLeafLodWireCodec.encodeInvalidateBatch(new GoldLeafLodWireCodec.ChunkInvalidateBatch(
            2L, List.of(new GoldLeafLodWireCodec.ChunkStatusEntry(1, 2, GoldLeafLodWireCodec.STATUS_UNCHANGED, 4L))
        ));
        final byte[] cancel = GoldLeafLodWireCodec.encodeCancelRequests(new GoldLeafLodWireCodec.CancelRequestsPayload(2L));

        // Every strict prefix truncation of every frame type fails closed to null
        for (int len = 0; len < hello.length; len++) {
            assertNull(GoldLeafLodWireCodec.decodeHello(java.util.Arrays.copyOf(hello, len)));
        }
        for (int len = 0; len < cfg.length; len++) {
            assertNull(GoldLeafLodWireCodec.decodeSessionConfig(java.util.Arrays.copyOf(cfg, len)));
        }
        for (int len = 0; len < req.length; len++) {
            assertNull(GoldLeafLodWireCodec.decodeChunkRequestBatch(java.util.Arrays.copyOf(req, len), 64));
        }
        for (int len = 0; len < status.length; len++) {
            assertNull(GoldLeafLodWireCodec.decodeStatusBatch(java.util.Arrays.copyOf(status, len)));
        }
        for (int len = 0; len < inv.length; len++) {
            assertNull(GoldLeafLodWireCodec.decodeInvalidateBatch(java.util.Arrays.copyOf(inv, len)));
        }
        for (int len = 0; len < cancel.length; len++) {
            assertNull(GoldLeafLodWireCodec.decodeCancelRequests(java.util.Arrays.copyOf(cancel, len)));
        }

        // Wrong opcode on every decoder fails closed
        assertNull(GoldLeafLodWireCodec.decodeHello(cfg));
        assertNull(GoldLeafLodWireCodec.decodeSessionConfig(hello));
        assertNull(GoldLeafLodWireCodec.decodeChunkRequestBatch(status, 64));
        assertNull(GoldLeafLodWireCodec.decodeChunkData(req));
        assertNull(GoldLeafLodWireCodec.decodeStatusBatch(inv));
        assertNull(GoldLeafLodWireCodec.decodeInvalidateBatch(status));
        assertNull(GoldLeafLodWireCodec.decodeCancelRequests(hello));

        // Deterministic malformed/opcode-targeted fuzz (500 unit payloads; full 5,000 in @Tag("Canary"))
        final java.util.Random rng = new java.util.Random(20261216L);
        for (int i = 0; i < 500; i++) {
            final int size = rng.nextInt(128);
            final byte[] payload = new byte[size];
            rng.nextBytes(payload);
            if (size > 0 && (i & 1) == 0) {
                payload[0] = (byte) (1 + rng.nextInt(7));
            }
            GoldLeafLodWireCodec.peekOpcode(payload);
            GoldLeafLodWireCodec.decodeHello(payload);
            GoldLeafLodWireCodec.decodeSessionConfig(payload);
            GoldLeafLodWireCodec.decodeChunkRequestBatch(payload, GoldLeafLodWireCodec.MAX_REQUEST_BATCH_LIMIT);
            GoldLeafLodWireCodec.decodeChunkData(payload);
            GoldLeafLodWireCodec.decodeStatusBatch(payload);
            GoldLeafLodWireCodec.decodeInvalidateBatch(payload);
            GoldLeafLodWireCodec.decodeCancelRequests(payload);
        }
    }

    @Test
    void sectionPayloadsCompareArrayContentsInEqualsHashCodeAndToString() {
        final var bioA = new GoldLeafLodWireCodec.SectionBiomePayload(new int[] {1, 2}, new byte[] {3, 4});
        final var bioB = new GoldLeafLodWireCodec.SectionBiomePayload(new int[] {1, 2}, new byte[] {3, 4});
        final var bioC = new GoldLeafLodWireCodec.SectionBiomePayload(new int[] {1, 2}, new byte[] {3, 5});
        assertEquals(bioA, bioB);
        assertEquals(bioA.hashCode(), bioB.hashCode());
        assertNotEquals(bioA, bioC);
        assertTrue(bioA.toString().contains("[1, 2]"));

        final var secA = new GoldLeafLodWireCodec.SectionLodPayload(
            0, GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE, 1, new byte[] {7}, bioA,
            GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, new byte[] {8},
            GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, new byte[] {9}
        );
        final var secB = new GoldLeafLodWireCodec.SectionLodPayload(
            0, GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE, 1, new byte[] {7}, bioB,
            GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, new byte[] {8},
            GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, new byte[] {9}
        );
        final var secC = new GoldLeafLodWireCodec.SectionLodPayload(
            0, GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE, 1, new byte[] {6}, bioA,
            GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, new byte[] {8},
            GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, new byte[] {9}
        );
        assertEquals(secA, secB);
        assertEquals(secA.hashCode(), secB.hashCode());
        assertNotEquals(secA, secC);
        assertTrue(secA.toString().contains("[7]"));
        assertNull(GoldLeafLodWireCodec.decodeStatusBatch(null));
        assertNull(GoldLeafLodWireCodec.decodeInvalidateBatch(null));
    }
}
