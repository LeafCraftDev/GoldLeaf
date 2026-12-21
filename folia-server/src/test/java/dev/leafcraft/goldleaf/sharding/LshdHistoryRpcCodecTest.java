package dev.leafcraft.goldleaf.sharding;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 wire-protocol tests for {@link LshdHistoryRpcCodec} ({@code 0x27} / {@code 0x28},
 * {@code goldleaf-ADR-054} §5.4, {@code goldleaf-ADR-055} §4.3, {@code S-002}, {@code S-004}).
 */
public class LshdHistoryRpcCodecTest {

    @Test
    void authenticatedFragmentationOutOfOrderReassemblyAndTamperRejection() throws Exception {
        final String secret = "goldleaf-cluster-hmac-key-054";
        final byte[] payload = new byte[3_100]; // Forces 4 WAN fragments at 960 B each
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 31) ^ 0x5A);
        }
        final UUID reqId = UUID.randomUUID();
        final List<byte[]> frames = LshdHistoryRpcCodec.encodeFragmented(
            GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
            LshdHistoryRpcCodec.HQ_OP_ACTION_QUERY,
            reqId,
            "shard-a",
            "shard-b",
            100L,
            1_700_000_000_000L,
            LshdHistoryRpcCodec.STATUS_OK,
            payload,
            LshdHistoryRpcCodec.WAN_CHUNK_PAYLOAD_BYTES,
            secret
        );
        assertEquals(4, frames.size());

        // Wrong cluster secret fails closed (S-004)
        assertThrows(
            IOException.class,
            () -> LshdHistoryRpcCodec.decodeFragment(
                frames.get(0), GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC, "shard-b", "wrong-secret"
            )
        );
        // Target node mismatch fails closed
        assertThrows(
            IOException.class,
            () -> LshdHistoryRpcCodec.decodeFragment(
                frames.get(0), GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC, "shard-c", secret
            )
        );

        // Out-of-order reassembly verifies full CRC-32C
        final List<byte[]> reversed = new java.util.ArrayList<>(frames);
        Collections.reverse(reversed);
        final LshdHistoryRpcCodec.FragmentReassembler reassembler = new LshdHistoryRpcCodec.FragmentReassembler();
        LshdHistoryRpcCodec.ReassembledRpc done = null;
        for (final byte[] f : reversed) {
            final LshdHistoryRpcCodec.RpcFragment frag = LshdHistoryRpcCodec.decodeFragment(
                f, GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC, "shard-b", secret
            );
            final LshdHistoryRpcCodec.FragmentReassembler.OfferOutcome out = reassembler.offer(frag, 1_700_000_000_100L);
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, out.statusCode());
            if (out.completed() != null) {
                done = out.completed();
            }
        }
        assertNotNull(done);
        assertArrayEquals(payload, done.payload());
        assertEquals(0, reassembler.activeStreams());
        assertEquals(0L, reassembler.inflightBytes());
    }

    @Test
    void boundedReassemblyBackpressureTtlReplayAndIdempotencyGuards() {
        final LshdHistoryRpcCodec.FragmentReassembler reassembler = new LshdHistoryRpcCodec.FragmentReassembler();
        for (int i = 0; i < LshdHistoryRpcCodec.MAX_INFLIGHT_STREAMS; i++) {
            final var out = reassembler.offer(new LshdHistoryRpcCodec.RpcFragment(
                GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
                LshdHistoryRpcCodec.WIRE_VERSION,
                LshdHistoryRpcCodec.HA_OP_REGION_APPLY,
                UUID.randomUUID(),
                "shard-a",
                "shard-b",
                i + 1L,
                1_000L,
                0,
                2,
                LshdHistoryRpcCodec.STATUS_OK,
                1234,
                new byte[16]
            ), 1_000L);
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, out.statusCode());
        }
        // 65th concurrent stream returns STATUS_BUSY_BACKPRESSURE fail-closed
        final var overflow = reassembler.offer(new LshdHistoryRpcCodec.RpcFragment(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            LshdHistoryRpcCodec.WIRE_VERSION,
            LshdHistoryRpcCodec.HA_OP_REGION_APPLY,
            UUID.randomUUID(),
            "shard-a",
            "shard-b",
            999L,
            1_000L,
            0,
            2,
            LshdHistoryRpcCodec.STATUS_OK,
            1234,
            new byte[16]
        ), 1_000L);
        assertEquals(LshdHistoryRpcCodec.STATUS_BUSY_BACKPRESSURE, overflow.statusCode());

        // TTL expiry (15 s) evicts stale streams and frees memory
        final var afterTtl = reassembler.offer(new LshdHistoryRpcCodec.RpcFragment(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            LshdHistoryRpcCodec.WIRE_VERSION,
            LshdHistoryRpcCodec.HA_OP_REGION_APPLY,
            UUID.randomUUID(),
            "shard-a",
            "shard-b",
            1_000L,
            20_000L,
            0,
            2,
            LshdHistoryRpcCodec.STATUS_OK,
            1234,
            new byte[16]
        ), 20_000L);
        assertEquals(LshdHistoryRpcCodec.STATUS_OK, afterTtl.statusCode());
        assertEquals(1, reassembler.activeStreams());

        // Monotonic frameSeq & clock-skew replay guard
        final LshdHistoryRpcCodec.ReplayAndClockGuard replay = new LshdHistoryRpcCodec.ReplayAndClockGuard(30_000L);
        assertTrue(replay.accept("shard-a", GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC, 10L, 100_000L, 100_500L));
        assertFalse(replay.accept("shard-a", GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC, 10L, 100_500L, 100_600L));
        assertFalse(replay.accept("shard-a", GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC, 11L, 10_000L, 100_600L));

        // Idempotency cache deduplication + TTL expiry
        final LshdHistoryRpcCodec.IdempotencyCache<String> cache = new LshdHistoryRpcCodec.IdempotencyCache<>();
        final UUID tx = UUID.randomUUID();
        assertNull(cache.lookup(tx, 1_000L));
        cache.record(tx, "applied-ok", 1_000L);
        assertEquals("applied-ok", cache.lookup(tx, 50_000L));
        assertNull(cache.lookup(tx, 400_000L));
    }

    @Test
    void regionApplyPlayerDataSyncAndConflictCheckBinaryPayloadsRoundTrip() throws Exception {
        // 48-bit PackedVoxelOp rejects non-zero reserved bits[47:46] (S-004)
        assertThrows(IOException.class, () -> LshdHistoryRpcCodec.PackedVoxelOp.fromPacked48(1L << 46));
        final LshdHistoryRpcCodec.PackedVoxelOp op = new LshdHistoryRpcCodec.PackedVoxelOp(1023, 4095, -4, 1);
        assertEquals(op, LshdHistoryRpcCodec.PackedVoxelOp.fromPacked48(op.toPacked48()));

        final LshdHistoryRpcCodec.RegionApplyRequest req = new LshdHistoryRpcCodec.RegionApplyRequest(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "Admin",
            LshdHistoryRpcCodec.SOURCE_REWIND, "minecraft:overworld", -2, 3, 99L,
            LshdHistoryRpcCodec.FLAG_COMMIT_PRE_OP_UNDO | LshdHistoryRpcCodec.FLAG_ENFORCE_CLAIMS_S003,
            0, 0, 0x03, 0, 1, 1, 0x12345678,
            List.of("minecraft:air", "minecraft:diamond_block"),
            List.of(op)
        );
        final LshdHistoryRpcCodec.RegionApplyRequest decodedReq =
            LshdHistoryRpcCodec.decodeRegionApplyRequest(LshdHistoryRpcCodec.encodeRegionApplyRequest(req));
        assertEquals(req, decodedReq);

        final LshdHistoryRpcCodec.RegionApplyResponse resp = new LshdHistoryRpcCodec.RegionApplyResponse(
            req.txId(), req.undoId(), "minecraft:overworld", -2, 3, 0, 99L, 1, 0, 0, 0, 0, 0, 42, "ok"
        );
        assertEquals(resp, LshdHistoryRpcCodec.decodeRegionApplyResponse(LshdHistoryRpcCodec.encodeRegionApplyResponse(resp)));

        final LshdHistoryRpcCodec.PlayerDataSyncRequest pdReq = new LshdHistoryRpcCodec.PlayerDataSyncRequest(
            req.txId(), req.undoId(), req.actorUuid(), "Admin",
            LshdHistoryRpcCodec.PD_PHASE_APPLY_PLAYERDATA, UUID.randomUUID(), 5, 1_700_000_000_000L,
            "dict-nbt".getBytes(StandardCharsets.UTF_8)
        );
        final LshdHistoryRpcCodec.PlayerDataSyncRequest pdDec =
            LshdHistoryRpcCodec.decodePlayerDataSyncRequest(LshdHistoryRpcCodec.encodePlayerDataSyncRequest(pdReq));
        assertEquals(pdReq.txId(), pdDec.txId());
        assertEquals(pdReq.phase(), pdDec.phase());
        assertArrayEquals(pdReq.dictNbtBytes(), pdDec.dictNbtBytes());

        final LshdHistoryRpcCodec.ConflictCheckRequest ccReq = new LshdHistoryRpcCodec.ConflictCheckRequest(
            "minecraft:overworld", 0, 0, 100L, 500L,
            List.of(new LshdHistoryRpcCodec.ConflictCheckCoord(1, 64, 2, 150L, 3L, 7))
        );
        assertEquals(ccReq, LshdHistoryRpcCodec.decodeConflictCheckRequest(LshdHistoryRpcCodec.encodeConflictCheckRequest(ccReq)));

        final LshdHistoryRpcCodec.ConflictCheckResponse ccResp = new LshdHistoryRpcCodec.ConflictCheckResponse(
            LshdHistoryRpcCodec.COVERAGE_COMPLETE, 1, 5, 500L,
            List.of(new LshdHistoryRpcCodec.ConflictEntry(1, 64, 2, UUID.randomUUID(), "Bob", 200L, 1))
        );
        assertEquals(ccResp, LshdHistoryRpcCodec.decodeConflictCheckResponse(LshdHistoryRpcCodec.encodeConflictCheckResponse(ccResp)));
        assertTrue(ccResp.isCoverageComplete());
    }

    @Test
    void rpcRecordsCompareArrayContentsInEqualsHashCodeAndToString() {
        final UUID id = UUID.fromString("00000000-0000-0000-0000-000000000099");
        final byte[] p1 = new byte[] {4, 5, 6};
        final byte[] p2 = new byte[] {4, 5, 6};
        final byte[] p3 = new byte[] {4, 5, 7};

        final var fragA = new LshdHistoryRpcCodec.RpcFragment((byte) 1, 1, 2, id, "a", "b", 1L, 2L, 0, 1, 0, 9, p1);
        final var fragB = new LshdHistoryRpcCodec.RpcFragment((byte) 1, 1, 2, id, "a", "b", 1L, 2L, 0, 1, 0, 9, p2);
        final var fragC = new LshdHistoryRpcCodec.RpcFragment((byte) 1, 1, 2, id, "a", "b", 1L, 2L, 0, 1, 0, 9, p3);
        assertEquals(fragA, fragB);
        assertEquals(fragA.hashCode(), fragB.hashCode());
        assertNotEquals(fragA, fragC);
        assertTrue(fragA.toString().contains("[4, 5, 6]"));

        final var rpcA = new LshdHistoryRpcCodec.ReassembledRpc((byte) 1, 2, id, "a", "b", 1L, 2L, 0, p1);
        final var rpcB = new LshdHistoryRpcCodec.ReassembledRpc((byte) 1, 2, id, "a", "b", 1L, 2L, 0, p2);
        final var rpcC = new LshdHistoryRpcCodec.ReassembledRpc((byte) 1, 2, id, "a", "b", 1L, 2L, 0, p3);
        assertEquals(rpcA, rpcB);
        assertEquals(rpcA.hashCode(), rpcB.hashCode());
        assertNotEquals(rpcA, rpcC);
        assertTrue(rpcA.toString().contains("[4, 5, 6]"));

        final var pdA = new LshdHistoryRpcCodec.PlayerDataSyncRequest(id, id, id, "Admin", 1, id, 2, 3L, p1);
        final var pdB = new LshdHistoryRpcCodec.PlayerDataSyncRequest(id, id, id, "Admin", 1, id, 2, 3L, p2);
        final var pdC = new LshdHistoryRpcCodec.PlayerDataSyncRequest(id, id, id, "Admin", 1, id, 2, 3L, p3);
        assertEquals(pdA, pdB);
        assertEquals(pdA.hashCode(), pdB.hashCode());
        assertNotEquals(pdA, pdC);
        assertTrue(pdA.toString().contains("[4, 5, 6]"));

        final var nbtA = new io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData(
            "world", 1, 2, io.papermc.paper.spi.PaperChunkDataReadSpi.ReadSource.HOT_MEMORY, p1
        );
        final var nbtB = new io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData(
            "world", 1, 2, io.papermc.paper.spi.PaperChunkDataReadSpi.ReadSource.HOT_MEMORY, p2
        );
        assertEquals(nbtA, nbtB);
        assertEquals(nbtA.hashCode(), nbtB.hashCode());
        assertTrue(nbtA.toString().contains("[4, 5, 6]"));

        final var shipA = new LshdHistoryRpcCodec.ClipFragmentShipRequest(id, id, 3, 9L, 100L, 131L, p1);
        final var shipB = new LshdHistoryRpcCodec.ClipFragmentShipRequest(id, id, 3, 9L, 100L, 131L, p2);
        final var shipC = new LshdHistoryRpcCodec.ClipFragmentShipRequest(id, id, 3, 9L, 100L, 131L, p3);
        assertEquals(shipA, shipB);
        assertEquals(shipA.hashCode(), shipB.hashCode());
        assertNotEquals(shipA, shipC);
        assertNotEquals(shipA, "other");
        assertTrue(shipA.toString().contains("gopPayloadBytes=3"));

        ShardPlacementPolicy.clearThreadLocalDigest();
    }
}
