package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
}
