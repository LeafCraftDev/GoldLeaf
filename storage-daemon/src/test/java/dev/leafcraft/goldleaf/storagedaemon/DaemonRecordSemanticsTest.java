package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Value-semantics verification for array-bearing {@code :storage-daemon} records and thread-local cleanup.
 */
final class DaemonRecordSemanticsTest {

    @Test
    void storageWireAndWalRecordsCompareArrayContentsInEqualsHashCodeAndToString() {
        final UUID id = UUID.fromString("00000000-0000-0000-0000-000000000042");
        final byte[] payloadA = new byte[] {1, 2, 3};
        final byte[] payloadB = new byte[] {1, 2, 3};
        final byte[] payloadC = new byte[] {1, 2, 4};

        final var manifestA = new DaemonStorageWireCodec.LcaManifestSync("w", "region", 1, 2, "s1", new int[] {1, 2}, new long[] {10L, 20L});
        final var manifestB = new DaemonStorageWireCodec.LcaManifestSync("w", "region", 1, 2, "s1", new int[] {1, 2}, new long[] {10L, 20L});
        assertEquals(manifestA, manifestB);
        assertEquals(manifestA.hashCode(), manifestB.hashCode());
        assertTrue(manifestA.toString().contains("[1, 2]"));

        final var delta = new DaemonStorageWireCodec.LcaChunkDelta("w", "region", 0, 0, 1, 9L, 7, payloadA);
        assertTrue(delta.toString().contains("[1, 2, 3]"));

        final var ecOp = new DaemonStorageWireCodec.EcBlobOp(
            1, id, "s1", "w", "region", 0, 0, 0, 4, 2, 1L, 3, 11, 22, 0, 1, 0, 100L, payloadA
        );
        assertTrue(ecOp.toString().contains("[1, 2, 3]"));

        final var pdOp = new DaemonStorageWireCodec.PlayerDataBackupOp(1, id, "s1", id, 50L, true, 100L, payloadA);
        assertTrue(pdOp.toString().contains("[1, 2, 3]"));

        final var hb = new DaemonStorageWireCodec.StorageHeartbeat(
            "n1", "loc", "127.0.0.1", 9000, 1L, 2L, 1, 100L, 0L, 1, 0, 100L, payloadA, 200L, 1000
        );
        assertTrue(hb.toString().contains("[1, 2, 3]"));

        final var gopA = new DaemonClipGopStagingSink.StagedGopFragment(id, 0, "n1", 1L, 10L, 20L, payloadA);
        final var gopB = new DaemonClipGopStagingSink.StagedGopFragment(id, 0, "n1", 1L, 10L, 20L, payloadB);
        final var gopC = new DaemonClipGopStagingSink.StagedGopFragment(id, 0, "n1", 1L, 10L, 20L, payloadC);
        assertEquals(gopA, gopB);
        assertEquals(gopA.hashCode(), gopB.hashCode());
        assertNotEquals(gopA, gopC);
        assertNotEquals(gopA, "other");
        assertTrue(gopA.toString().contains("[1, 2, 3]"));

        final var fragA = new DaemonHistoryWireCodec.RpcFragment((byte) 1, 1, 2, id, "a", "b", 1L, 2L, 0, 1, 0, 99, payloadA);
        final var fragB = new DaemonHistoryWireCodec.RpcFragment((byte) 1, 1, 2, id, "a", "b", 1L, 2L, 0, 1, 0, 99, payloadB);
        final var fragC = new DaemonHistoryWireCodec.RpcFragment((byte) 1, 1, 2, id, "a", "b", 1L, 2L, 0, 1, 0, 99, payloadC);
        assertEquals(fragA, fragB);
        assertEquals(fragA.hashCode(), fragB.hashCode());
        assertNotEquals(fragA, fragC);
        assertTrue(fragA.toString().contains("[1, 2, 3]"));

        final var rpcA = new DaemonHistoryWireCodec.ReassembledRpc((byte) 1, 2, id, "a", "b", 1L, 2L, 0, payloadA);
        final var rpcB = new DaemonHistoryWireCodec.ReassembledRpc((byte) 1, 2, id, "a", "b", 1L, 2L, 0, payloadB);
        final var rpcC = new DaemonHistoryWireCodec.ReassembledRpc((byte) 1, 2, id, "a", "b", 1L, 2L, 0, payloadC);
        assertEquals(rpcA, rpcB);
        assertEquals(rpcA.hashCode(), rpcB.hashCode());
        assertNotEquals(rpcA, rpcC);
        assertTrue(rpcA.toString().contains("[1, 2, 3]"));

        final var walReqA = new DaemonHistoryWireCodec.WalAppendRequest(
            id, "w", "region", 0, 0, 1, 9L, payloadA, LeafSubstrateFormat.GWAL_KIND_LCA_DELTA
        );
        final var walReqB = new DaemonHistoryWireCodec.WalAppendRequest(
            id, "w", "region", 0, 0, 1, 9L, payloadB, LeafSubstrateFormat.GWAL_KIND_LCA_DELTA
        );
        final var walReqC = new DaemonHistoryWireCodec.WalAppendRequest(
            id, "w", "region", 0, 0, 1, 9L, payloadC, LeafSubstrateFormat.GWAL_KIND_LCA_DELTA
        );
        assertEquals(walReqA, walReqB);
        assertEquals(walReqA.hashCode(), walReqB.hashCode());
        assertNotEquals(walReqA, walReqC);
        assertTrue(walReqA.toString().contains("[1, 2, 3]"));

        final var rmA = new RegionWalCompactor.RegionManifest(new int[] {1, 2}, new long[] {3L, 4L});
        final var rmB = new RegionWalCompactor.RegionManifest(new int[] {1, 2}, new long[] {3L, 4L});
        final var rmC = new RegionWalCompactor.RegionManifest(new int[] {1, 3}, new long[] {3L, 4L});
        assertEquals(rmA, rmB);
        assertEquals(rmA.hashCode(), rmB.hashCode());
        assertNotEquals(rmA, rmC);
        assertTrue(rmA.toString().contains("[1, 2]"));

        final var walRecA = new SingleSegmentChunkWal.WalRecord(
            1L, 2L, 3L, LeafSubstrateFormat.GWAL_KIND_LCA_DELTA, "w", "region", 0, 0, 1, 9L, payloadA
        );
        final var walRecB = new SingleSegmentChunkWal.WalRecord(
            1L, 2L, 3L, LeafSubstrateFormat.GWAL_KIND_LCA_DELTA, "w", "region", 0, 0, 1, 9L, payloadB
        );
        final var walRecC = new SingleSegmentChunkWal.WalRecord(
            1L, 2L, 3L, LeafSubstrateFormat.GWAL_KIND_LCA_DELTA, "w", "region", 0, 0, 1, 9L, payloadC
        );
        assertEquals(walRecA, walRecB);
        assertEquals(walRecA.hashCode(), walRecB.hashCode());
        assertNotEquals(walRecA, walRecC);
        assertTrue(walRecA.toString().contains("[1, 2, 3]"));

        final var peerA = new LanStorageReplicationService.PeerStorageState(
            "n1", "loc", "127.0.0.1", 9000, 1L, 2L, 1, 10L, 0L, 100L, 0L, 1, 0, payloadA, 200L, 1000
        );
        final var peerB = new LanStorageReplicationService.PeerStorageState(
            "n1", "loc", "127.0.0.1", 9000, 1L, 2L, 1, 10L, 0L, 100L, 0L, 1, 0, payloadB, 200L, 1000
        );
        assertEquals(peerA, peerB);
        assertEquals(peerA.hashCode(), peerB.hashCode());
        assertTrue(peerA.toString().contains("[1, 2, 3]"));

        final var ecA = new LanStorageReplicationService.StoredEcFragment(4, 2, 0, 1L, 3, 11, 22, payloadA);
        final var ecB = new LanStorageReplicationService.StoredEcFragment(4, 2, 0, 1L, 3, 11, 22, payloadB);
        assertEquals(ecA, ecB);
        assertEquals(ecA.hashCode(), ecB.hashCode());
        assertTrue(ecA.toString().contains("[1, 2, 3]"));

        final var pdA = new LanStorageReplicationService.StoredPlayerData(id, 50L, payloadA);
        final var pdB = new LanStorageReplicationService.StoredPlayerData(id, 50L, payloadB);
        assertEquals(pdA, pdB);
        assertEquals(pdA.hashCode(), pdB.hashCode());
        assertTrue(pdA.toString().contains("[1, 2, 3]"));

        DaemonStoragePlacement.clearThreadLocalDigest();
    }

    @Test
    void daemonHistoryWireCodecRoundTripsReassemblyReplayAndErrorPaths() throws IOException {
        final UUID txId = UUID.randomUUID();
        final UUID actorId = UUID.randomUUID();

        // RegionHandoffRequest & RegionHandoffResponse round-trip + trailing bytes rejection.
        final var handoffReq = new DaemonHistoryWireCodec.RegionHandoffRequest(
            txId, "minecraft:overworld", "region", -2, 5, "/srv/world/region/r.-2.5.lca"
        );
        final byte[] handoffReqBytes = DaemonHistoryWireCodec.encodeRegionHandoffRequest(handoffReq);
        assertEquals(handoffReq, DaemonHistoryWireCodec.decodeRegionHandoffRequest(handoffReqBytes));
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.decodeRegionHandoffRequest(Arrays.copyOf(handoffReqBytes, handoffReqBytes.length + 1))
        );

        final var handoffResp = new DaemonHistoryWireCodec.RegionHandoffResponse(true, 42, 131_072L, "promoted");
        final byte[] handoffRespBytes = DaemonHistoryWireCodec.encodeRegionHandoffResponse(handoffResp);
        assertEquals(handoffResp, DaemonHistoryWireCodec.decodeRegionHandoffResponse(handoffRespBytes));

        // ConflictCheckRequest & ConflictCheckResponse round-trip + trailing/malformed rejection.
        final var ccReq = new DaemonHistoryWireCodec.ConflictCheckRequest(
            "minecraft:overworld", 1, -3, 1_000L, 5_000L,
            List.of(
                new DaemonHistoryWireCodec.ConflictCheckCoord(10, 64, -20, 2_000L, 4L, 12),
                new DaemonHistoryWireCodec.ConflictCheckCoord(11, 65, -20, 2_500L, 4L, 13)
            )
        );
        final byte[] ccReqBytes = DaemonHistoryWireCodec.encodeConflictCheckRequest(ccReq);
        assertEquals(ccReq, DaemonHistoryWireCodec.decodeConflictCheckRequest(ccReqBytes));
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.decodeConflictCheckRequest(Arrays.copyOf(ccReqBytes, ccReqBytes.length + 1))
        );

        final var ccResp = new DaemonHistoryWireCodec.ConflictCheckResponse(
            DaemonHistoryWireCodec.COVERAGE_COMPLETE, 1, 9, 9_000L,
            List.of(new DaemonHistoryWireCodec.ConflictEntry(10, 64, -20, actorId, "Griefer", 3_000L, 2))
        );
        final byte[] ccRespBytes = DaemonHistoryWireCodec.encodeConflictCheckResponse(ccResp);
        assertEquals(ccResp, DaemonHistoryWireCodec.decodeConflictCheckResponse(ccRespBytes));
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.decodeConflictCheckResponse(Arrays.copyOf(ccRespBytes, ccRespBytes.length + 1))
        );

        // Multi-fragment encode, decode, out-of-order reassembly, duplicate chunk idempotency, CRC failure, TTL eviction.
        final String secret = "test-cluster-secret";
        final byte[] bigPayload = new byte[250];
        for (int i = 0; i < bigPayload.length; i++) {
            bigPayload[i] = (byte) (i * 31 + 7);
        }
        final List<byte[]> frames = DaemonHistoryWireCodec.encodeFragmented(
            DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC,
            DaemonHistoryWireCodec.HQ_OP_CONFLICT_CHECK,
            txId, "compute-a", "storage-b", 10L, 1_700_000_000_000L,
            DaemonHistoryWireCodec.STATUS_OK, bigPayload, 100, secret
        );
        assertEquals(3, frames.size());

        final DaemonHistoryWireCodec.RpcFragment f0 = DaemonHistoryWireCodec.decodeFragment(
            frames.get(0), DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, "storage-b", secret
        );
        final DaemonHistoryWireCodec.RpcFragment f1 = DaemonHistoryWireCodec.decodeFragment(
            frames.get(1), DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, "storage-b", secret
        );
        final DaemonHistoryWireCodec.RpcFragment f2 = DaemonHistoryWireCodec.decodeFragment(
            frames.get(2), DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, "storage-b", secret
        );

        // Envelope & fragment failure paths (wrong frameType, bad magic, wrong secret, corrupted CRC, wrong targetNodeId).
        assertThrows(IOException.class, () -> DaemonHistoryWireCodec.peekFrameType(new byte[3]));
        final byte[] badMagic = Arrays.copyOf(frames.get(0), frames.get(0).length);
        badMagic[0] ^= 0x55;
        assertThrows(IOException.class, () -> DaemonHistoryWireCodec.peekFrameType(badMagic));
        final byte[] badVer = Arrays.copyOf(frames.get(0), frames.get(0).length);
        badVer[4] = 99;
        assertThrows(IOException.class, () -> DaemonHistoryWireCodec.peekFrameType(badVer));
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
                frames.get(0), DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC, secret
            )
        );
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
                frames.get(0), DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, "wrong-secret"
            )
        );
        final byte[] badCrc = Arrays.copyOf(frames.get(0), frames.get(0).length);
        badCrc[badCrc.length - 1] ^= 0x01;
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
                badCrc, DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, secret
            )
        );
        assertThrows(
            IOException.class,
            () -> DaemonHistoryWireCodec.decodeFragment(
                frames.get(0), DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, "other-node", secret
            )
        );

        // Reassemble out-of-order + duplicate chunk 2.
        final var reassembler = new DaemonHistoryWireCodec.FragmentReassembler();
        final var o2 = reassembler.offer(f2, 10_000L);
        assertEquals(DaemonHistoryWireCodec.STATUS_OK, o2.statusCode());
        assertNull(o2.completed());
        final var o2Dup = reassembler.offer(f2, 10_100L);
        assertEquals(DaemonHistoryWireCodec.STATUS_OK, o2Dup.statusCode());
        assertNull(o2Dup.completed());
        final var o0 = reassembler.offer(f0, 10_200L);
        assertEquals(DaemonHistoryWireCodec.STATUS_OK, o0.statusCode());
        assertNull(o0.completed());
        final var o1 = reassembler.offer(f1, 10_300L);
        assertEquals(DaemonHistoryWireCodec.STATUS_OK, o1.statusCode());
        assertNotNull(o1.completed());
        assertArrayEquals(bigPayload, o1.completed().payload());

        // Single-chunk corrupt CRC and multi-chunk mismatched op/CRC + TTL eviction.
        final var badSingle = new DaemonHistoryWireCodec.RpcFragment(
            DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, DaemonHistoryWireCodec.WIRE_VERSION,
            DaemonHistoryWireCodec.HQ_OP_HEALTH, UUID.randomUUID(), "a", "b", 1L, 1_000L, 0, 1, 0, 0x12345678,
            new byte[] {1, 2, 3}
        );
        assertEquals(
            DaemonHistoryWireCodec.STATUS_CORRUPT_ARCHIVE,
            reassembler.offer(badSingle, 10_400L).statusCode()
        );

        final UUID mismatchId = UUID.randomUUID();
        final var m0 = new DaemonHistoryWireCodec.RpcFragment(
            DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, DaemonHistoryWireCodec.WIRE_VERSION,
            DaemonHistoryWireCodec.HQ_OP_HEALTH, mismatchId, "a", "b", 2L, 1_000L, 0, 2, 0, 111, new byte[] {1}
        );
        final var m1Bad = new DaemonHistoryWireCodec.RpcFragment(
            DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, DaemonHistoryWireCodec.WIRE_VERSION,
            DaemonHistoryWireCodec.HQ_OP_STATUS, mismatchId, "a", "b", 3L, 1_000L, 1, 2, 0, 222, new byte[] {2}
        );
        assertEquals(DaemonHistoryWireCodec.STATUS_OK, reassembler.offer(m0, 20_000L).statusCode());
        assertEquals(DaemonHistoryWireCodec.STATUS_CORRUPT_ARCHIVE, reassembler.offer(m1Bad, 20_100L).statusCode());

        // Start a partial stream and let it expire past REASSEMBLY_TTL_MS.
        final var expiring = new DaemonHistoryWireCodec.RpcFragment(
            DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, DaemonHistoryWireCodec.WIRE_VERSION,
            DaemonHistoryWireCodec.HQ_OP_HEALTH, UUID.randomUUID(), "a", "b", 4L, 1_000L, 0, 2, 0, 111, new byte[] {9}
        );
        assertEquals(DaemonHistoryWireCodec.STATUS_OK, reassembler.offer(expiring, 30_000L).statusCode());
        final byte[] singleOkBytes = new byte[] {7, 8};
        final var okSingle = new DaemonHistoryWireCodec.RpcFragment(
            DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, DaemonHistoryWireCodec.WIRE_VERSION,
            DaemonHistoryWireCodec.HQ_OP_HEALTH, UUID.randomUUID(), "a", "b", 5L, 1_000L, 0, 1, 0,
            DaemonHistoryWireCodec.crc32c(singleOkBytes), singleOkBytes
        );
        assertNotNull(reassembler.offer(okSingle, 30_000L + DaemonHistoryWireCodec.REASSEMBLY_TTL_MS + 1_000L).completed());

        // ReplayAndClockGuard + IdempotencyCache (hit, miss, overwrite, TTL expiry).
        assertThrows(IllegalArgumentException.class, () -> new DaemonHistoryWireCodec.ReplayAndClockGuard(0L));
        final var guard = new DaemonHistoryWireCodec.ReplayAndClockGuard(5_000L);
        assertTrue(guard.accept("node-a", DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC, 1L, 10_000L, 10_000L));
        assertFalse(guard.accept("node-a", DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC, 1L, 10_000L, 10_000L));
        assertFalse(guard.accept("node-a", DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC, 2L, 10_000L, 20_000L));
        assertFalse(guard.accept("node-a", DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC, 0L, 10_000L, 10_000L));

        final var idem = new DaemonHistoryWireCodec.IdempotencyCache();
        final UUID idemKey = UUID.randomUUID();
        assertNull(idem.lookup(idemKey, 1_000L));
        idem.record(idemKey, new byte[] {9, 8}, 1_000L);
        assertArrayEquals(new byte[] {9, 8}, idem.lookup(idemKey, 2_000L));
        assertNull(idem.lookup(idemKey, 1_000L + DaemonHistoryWireCodec.IDEMPOTENCY_TTL_MS + 1_000L));
    }
}
