package dev.leafcraft.goldleaf.sharding;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafShardPeerTransportValidationCoverageTest {

    private static final String SECRET = "test-secret-key";

    @Test
    void heartbeatValidationRejectsAllInvalidFields() throws Exception {
        final var valid = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
            "shard-1", "us-east", "127.0.0.1", 25565, "127.0.0.1", 25665,
            1L, 1L, 10_000, 15_000, 5, 2, 1024L, 1000, 50, 40_000, 0, 1000L, "lobby"
        );
        final byte[] enc = GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(valid, SECRET);
        assertEquals("lobby", GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(enc, SECRET).serverGroup());
        assertTrue(valid.computeLoadScore() > 0.0);

        final var saturated = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
            "shard-1", "us-east", "127.0.0.1", 25565, "127.0.0.1", 25665,
            1L, 1L, 50_000, 55_000, 60, 2, 1024L, 1000, 50, 40_000,
            GoldLeafShardPeerTransport.NODE_FLAG_DRAINING | GoldLeafShardPeerTransport.NODE_FLAG_EMPTY_DISK_BOOTSTRAP,
            1000L
        );
        assertTrue(saturated.isDraining());
        assertTrue(saturated.isEmptyDiskBootstrap());
        assertTrue(saturated.computeLoadScore() >= 100.0);

        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad(" ", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("a".repeat(65), "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", " ", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "a".repeat(33), "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", null, 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 0, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 70000, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 0, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 70000, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, -1, 1, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 0, 0, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, -1, 0, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, -1, 0, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, -1, 0, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, -1, 0, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, -1, 1000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 100, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 20000, 10, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 0, 40000, 0, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(
            new GoldLeafShardPeerTransport.ShardHeartbeatLoad("s1", "us", "h", 25565, "h", 25665, 1, 1, 0, 0, 0, 0, 0, 1000, 10, 0, 0, 1), SECRET));
    }

    @Test
    void leaseTransferAndEcBlobAndPlayerDataAndCrowdOffloadAndWorldClockValidation() throws Exception {
        final UUID id = UUID.randomUUID();
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(null, "w", 0, 0, "s1", "s2", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, " ", 0, 0, "s1", "s2", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, " ", "s2", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", " ", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", "s1", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", "s2", -1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", "s2", 1L, 0, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", "s2", 1L, 99, 0L, 0, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", "s2", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_PRE_WARM_REQ, 0L, -1, "", 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(
            new GoldLeafShardPeerTransport.LeaseTransferCtrl(id, "w", 0, 0, "s1", "s2", 1L, GoldLeafShardPeerTransport.TRANSFER_OP_TRANSFER_ABORT, 0L, 0, " ", 1L), SECRET));

        // EcBlobOp validation
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(0, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(99, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, " ", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", " ", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", " ", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, -2, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, 256, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, -1, 0, 0, 0, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, -1, 1, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 2, 2, 0, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 9, 1, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeEcBlobOp(
            new GoldLeafShardPeerTransport.EcBlobOp(1, id, "s1", "w", "r", 0, 0, 0, 2, 1, 1, 1, 0, 0, 0, 1, 0, 1, new byte[GoldLeafShardPeerTransport.MAX_EC_CHUNK_PAYLOAD_BYTES + 1]), SECRET));

        // PlayerDataBackupOp validation
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodePlayerDataBackupOp(
            new GoldLeafShardPeerTransport.PlayerDataBackupOp(0, id, "s1", id, 1L, true, 1L, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodePlayerDataBackupOp(
            new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, null, "s1", id, 1L, true, 1L, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodePlayerDataBackupOp(
            new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, id, " ", id, 1L, true, 1L, new byte[0]), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodePlayerDataBackupOp(
            new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, id, "s1", id, 1L, true, 1L, new byte[GoldLeafShardPeerTransport.MAX_PLAYER_DATA_BACKUP_BYTES + 1]), SECRET));

        // CrowdOffloadSync validation
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync(" ", 0, 0, "p1", 1L, 10, 100L, List.of("o1"), GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync("w", 0, 0, " ", 1L, 10, 100L, List.of("o1"), GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync("w", 0, 0, "p1", 0L, 10, 100L, List.of("o1"), GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync("w", 0, 0, "p1", 1L, 0, 100L, List.of("o1"), GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync("w", 0, 0, "p1", 1L, 10, 100L, List.of("p1"), GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync("w", 0, 0, "p1", 1L, 10, 100L, List.of("o1"), 99, "", 0, 1L), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeCrowdOffloadSync(
            new GoldLeafShardPeerTransport.CrowdOffloadSync("w", 0, 0, "p1", 1L, 10, 100L, List.of("o1"), GoldLeafShardPeerTransport.TOPOLOGY_LAN_MULTICAST, "", 0, 1L), SECRET));

        // WorldClockSync validation + roundtrip
        final var wc = new GoldLeafShardPeerTransport.WorldClockSync("s1", "Lobby", "world", 6000L, 12000L, 0.5f, 0.25f, true, false, 1234L);
        final byte[] wcBytes = GoldLeafShardPeerTransport.encodeWorldClockSync(wc, SECRET);
        assertEquals("lobby", GoldLeafShardPeerTransport.decodeWorldClockSync(wcBytes, SECRET).serverGroup());
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeWorldClockSync(
            new GoldLeafShardPeerTransport.WorldClockSync(" ", "default", "world", 0, 0, 0, 0, false, false, 1), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeWorldClockSync(
            new GoldLeafShardPeerTransport.WorldClockSync("s1", "default", " ", 0, 0, 0, 0, false, false, 1), SECRET));
    }

    @Test
    void clusterMembershipSyncValidationRejectsAllInvalidEntries() {
        final var goodShard = new GoldLeafShardPeerTransport.ShardMemberRecord("s1", "us", "127.0.0.1", 25565, "127.0.0.1", 25665, 1000, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, 100L);
        final var goodProxy = new GoldLeafShardPeerTransport.ProxyMemberRecord("p1", "us", "127.0.0.1", 25665, "127.0.0.1", 25577, 10, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, 100L);
        final var goodKick = new GoldLeafShardPeerTransport.DuplicateKickNotice(UUID.randomUUID(), "p1", 100L);

        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync(" ", 1L, 1L, 0, 1L, List.of(), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 0L, 1L, 0, 1L, List.of(), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 0L, 0, 1L, List.of(), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, -1, 1L, List.of(), List.of(), List.of()), SECRET));

        // Bad shard records
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord(" ", "us", "h", 25565, "h", 25665, 1000, 0, 1L)), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord("s1", " ", "h", 25565, "h", 25665, 1000, 0, 1L)), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord("s1", "us", null, 25565, "h", 25665, 1000, 0, 1L)), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord("s1", "us", "h", 0, "h", 25665, 1000, 0, 1L)), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord("s1", "us", "h", 25565, "h", 70000, 1000, 0, 1L)), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord("s1", "us", "h", 25565, "h", 25665, 100, 0, 1L)), List.of(), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(
                new GoldLeafShardPeerTransport.ShardMemberRecord("s1", "us", "h", 25565, "h", 25665, 1000, 99, 1L)), List.of(), List.of()), SECRET));

        // Bad proxy records
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(
                new GoldLeafShardPeerTransport.ProxyMemberRecord(" ", "us", "h", 25665, "h", 25577, 0, 0, 1L)), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(
                new GoldLeafShardPeerTransport.ProxyMemberRecord("p2", " ", "h", 25665, "h", 25577, 0, 0, 1L)), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(
                new GoldLeafShardPeerTransport.ProxyMemberRecord("p2", "us", null, 25665, "h", 25577, 0, 0, 1L)), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(
                new GoldLeafShardPeerTransport.ProxyMemberRecord("p2", "us", "h", 0, "h", 25577, 0, 0, 1L)), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(
                new GoldLeafShardPeerTransport.ProxyMemberRecord("p2", "us", "h", 25665, "h", 25577, -1, 0, 1L)), List.of()), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(
                new GoldLeafShardPeerTransport.ProxyMemberRecord("p2", "us", "h", 25665, "h", 25577, 0, 99, 1L)), List.of()), SECRET));

        // Bad kick records
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(goodProxy), List.of(
                new GoldLeafShardPeerTransport.DuplicateKickNotice(null, "p1", 1L))), SECRET));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.encodeClusterMembershipSync(
            new GoldLeafShardPeerTransport.ClusterMembershipSync("p1", 1L, 1L, 0, 1L, List.of(goodShard), List.of(goodProxy), List.of(
                new GoldLeafShardPeerTransport.DuplicateKickNotice(UUID.randomUUID(), " ", 1L))), SECRET));
        assertEquals("p1", goodKick.winningProxyId());
    }

    @Test
    void authenticated0x24EnvelopeRoundTripsAndRejectsTamperedOrNestedFrames() throws Exception {
        assertTrue(GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(GoldLeafShardPeerTransport.FRAME_LEASE_SYNC));
        assertTrue(GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_SNAPSHOT));
        assertTrue(GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(GoldLeafShardPeerTransport.FRAME_PLAYER_KINEMATICS));
        assertTrue(GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(
            dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_REQ));
        assertTrue(GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(
            dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient.FRAME_TIER4_CHUNK_PROBE_RESP));
        org.junit.jupiter.api.Assertions.assertFalse(
            GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(GoldLeafShardPeerTransport.FRAME_SHARD_HEARTBEAT_LOAD));
        org.junit.jupiter.api.Assertions.assertFalse(
            GoldLeafShardPeerTransport.requiresOuterAuthEnvelope(GoldLeafShardPeerTransport.FRAME_AUTHENTICATED_ENVELOPE));

        final byte[] inner = GoldLeafShardPeerTransport.encodeLeaseSync(
            new io.papermc.paper.threadedregions.spi.RegionShardFence.RegionLeaseRecord(
                "minecraft:overworld", 1, 2, "shard-a", 5L, 999_999L
            )
        );
        final byte[] wrapped = GoldLeafShardPeerTransport.wrapPeerFrame(inner, SECRET);
        assertEquals(GoldLeafShardPeerTransport.FRAME_AUTHENTICATED_ENVELOPE, GoldLeafShardPeerTransport.peekFrameType(wrapped));
        final byte[] unwrapped = GoldLeafShardPeerTransport.unwrapPeerFrame(wrapped, SECRET);
        org.junit.jupiter.api.Assertions.assertArrayEquals(inner, unwrapped);

        // Wrong secret fails closed
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.unwrapPeerFrame(wrapped, "wrong-secret"));
        // Bit-flipped HMAC tag fails closed
        final byte[] badTag = wrapped.clone();
        badTag[12] ^= 0x01;
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.unwrapPeerFrame(badTag, SECRET));
        // Bit-flipped payload fails closed
        final byte[] badBody = wrapped.clone();
        badBody[badBody.length - 1] ^= 0x01;
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.unwrapPeerFrame(badBody, SECRET));
        // Nested 0x24 rejected on wrap and unwrap
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.wrapPeerFrame(wrapped, SECRET));
        final byte[] forgedNested = GoldLeafShardPeerTransport.wrapAuthenticatedEnvelope(
            GoldLeafShardPeerTransport.FRAME_AUTHENTICATED_ENVELOPE, wrapped, SECRET
        );
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.unwrapPeerFrame(forgedNested, SECRET));
    }
}
