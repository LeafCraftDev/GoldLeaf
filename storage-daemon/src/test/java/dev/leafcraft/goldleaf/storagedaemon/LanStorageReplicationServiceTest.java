package dev.leafcraft.goldleaf.storagedaemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 deterministic verification suite for {@link LanStorageReplicationService} covering
 * {@code STORAGE-01}, {@code STORAGE-02}, {@code STORAGE-06}, {@code STORAGE-07}, {@code S-002},
 * and {@code S-004}.
 *
 * @governedBy goldleaf-ADR-036, goldleaf-ADR-043
 * @trace REQ-GL-SHARD-008, S-002, S-004
 */
final class LanStorageReplicationServiceTest {

    private static final class MeshNode implements AutoCloseable {
        final String nodeId;
        final StorageDaemonLock lock;
        final SingleSegmentChunkWal wal;
        final RegionWalCompactor compactor;
        final LanStorageReplicationService lan;
        volatile boolean networkOffline = false;

        MeshNode(
            final String nodeId,
            final Path root,
            final int port,
            final int rf,
            final int ecK,
            final int ecM,
            final int maxMbps,
            final Map<String, MeshNode> mesh,
            final AtomicLong wallMs,
            final AtomicLong nanoClock
        ) throws IOException {
            this.nodeId = nodeId;
            final StorageDaemonConfig base = StorageDaemonConfig.defaults(nodeId, "cluster-test-secret", root.resolve("storage"));
            final StorageDaemonConfig cfg = new StorageDaemonConfig(
                new StorageDaemonConfig.DaemonSection(
                    nodeId, "us-east", "GOLDLEAF_CLUSTER_SECRET", "cluster-test-secret",
                    "127.0.0.1", port, root.resolve("ipc.sock").toString(),
                    root.resolve("storage").toString(), "reject", 30_000L
                ),
                new StorageDaemonConfig.WalSection(1, false, 256, 30, 4.0D, true, 4),
                new StorageDaemonConfig.RaidSection("hybrid", rf, ecK, ecM, maxMbps, 5_000, 30_000, 600),
                new StorageDaemonConfig.PeersSection(Map.of(), List.of()),
                base.snapshots(),
                base.actions()
            );
            this.lock = StorageDaemonLock.acquire(cfg.resolvedStorageRoot());
            this.wal = SingleSegmentChunkWal.open(cfg.resolvedStorageRoot(), cfg.wal());
            this.compactor = new RegionWalCompactor(cfg, this.lock, this.wal, nanoClock::get);
            this.lan = new LanStorageReplicationService(
                cfg,
                this.wal,
                this.compactor,
                (targetId, frame) -> {
                    final MeshNode peer = mesh.get(targetId);
                    if (peer == null || peer.networkOffline) {
                        return false;
                    }
                    return peer.lan.handleInboundFrame(frame);
                },
                wallMs::get,
                nanoClock::get
            );
        }

        @Override
        public void close() throws IOException {
            this.lan.close();
            this.compactor.close();
            this.wal.close();
            this.lock.close();
        }
    }

    @Test
    void decouplesStorageFromComputeSleepAndReconcilesManifestDeltas(final @TempDir Path tempDir) throws Exception {
        final AtomicLong wallMs = new AtomicLong(1_700_000_000_000L);
        final AtomicLong nanos = new AtomicLong(1_000_000_000L);
        final Map<String, MeshNode> mesh = new LinkedHashMap<>();

        try (MeshNode n1 = new MeshNode("shard-1", tempDir.resolve("n1"), 25586, 2, 2, 1, 16, mesh, wallMs, nanos);
             MeshNode n2 = new MeshNode("shard-2", tempDir.resolve("n2"), 25587, 2, 2, 1, 16, mesh, wallMs, nanos);
             MeshNode n3 = new MeshNode("shard-3", tempDir.resolve("n3"), 25588, 2, 2, 1, 16, mesh, wallMs, nanos)) {
            mesh.put("shard-1", n1);
            mesh.put("shard-2", n2);
            mesh.put("shard-3", n3);
            registerAllPeers(mesh, wallMs.get());

            // Compute JVM on shard-2 and shard-3 enters HIBERNATED: S_storage placement must be 100% unchanged!
            final List<String> backupsBefore = DaemonStoragePlacement.selectBackupStorageNodes(
                "world", 0, 0, "shard-1", n1.lan.currentStorageMembers(), 2
            );
            n1.lan.recordComputeStateHint("shard-2", true);
            n1.lan.recordComputeStateHint("shard-3", true);
            final List<String> backupsAfter = DaemonStoragePlacement.selectBackupStorageNodes(
                "world", 0, 0, "shard-1", n1.lan.currentStorageMembers(), 2
            );
            assertEquals(backupsBefore, backupsAfter);
            assertEquals(0L, n1.lan.raidRemapsOnComputeSleep());

            // Replicate 0x1A delta while backup compute JVMs are asleep -> lands in backup daemon's GWAL.
            final byte[] c0 = RegionWalCompactorTest.buildMinimalChunkNbt(0, 0, "minecraft:obsidian", 100L);
            final byte[] c1 = RegionWalCompactorTest.buildMinimalChunkNbt(1, 0, "minecraft:gold_block", 101L);
            n1.wal.append("world", "region", 0, 0, 0, DaemonStorageWireCodec.computeContentHash64(c0), c0, wallMs.get());
            n1.wal.append("world", "region", 0, 0, 1, DaemonStorageWireCodec.computeContentHash64(c1), c1, wallMs.get());
            final List<String> delivered = n1.lan.replicateChunkDelta("world", "region", 0, 0, 0, c0);
            assertEquals(1, delivered.size());
            final MeshNode backup = mesh.get(delivered.get(0));
            assertNotNull(backup);
            assertNotNull(backup.wal.latestChunkPointer("world", "region", 0, 0, 0));

            // 0x19 manifest reconciliation pulls ONLY missing chunk 1 without re-sending identical chunk 0.
            final long beforeIn = backup.lan.deltasIngestedIn();
            assertTrue(backup.lan.requestManifestReconciliation("shard-1", "world", "region", 0, 0));
            assertEquals(beforeIn + 1L, backup.lan.deltasIngestedIn());
            assertArrayEquals(c1, backup.compactor.readLatestChunkPayload("world", "region", 0, 0, 1));
        }
    }

    @Test
    void enforcesGraceGatedErasureHealingAndPlayerDataMirroring(final @TempDir Path tempDir) throws Exception {
        final AtomicLong wallMs = new AtomicLong(1_700_000_000_000L);
        final AtomicLong nanos = new AtomicLong(1_000_000_000L);
        final Map<String, MeshNode> mesh = new LinkedHashMap<>();

        try (MeshNode n1 = new MeshNode("shard-1", tempDir.resolve("n1"), 25586, 2, 2, 1, 16, mesh, wallMs, nanos);
             MeshNode n2 = new MeshNode("shard-2", tempDir.resolve("n2"), 25587, 2, 2, 1, 16, mesh, wallMs, nanos);
             MeshNode n3 = new MeshNode("shard-3", tempDir.resolve("n3"), 25588, 2, 2, 1, 16, mesh, wallMs, nanos);
             MeshNode n4 = new MeshNode("shard-4", tempDir.resolve("n4"), 25589, 2, 2, 1, 16, mesh, wallMs, nanos)) {
            mesh.put("shard-1", n1);
            mesh.put("shard-2", n2);
            mesh.put("shard-3", n3);
            mesh.put("shard-4", n4);
            registerAllPeers(mesh, wallMs.get());

            // 1. Archive a 96 KiB cold .lca blob with RS (k=2, m=1) across S_storage via 0x21.
            final byte[] coldBlob = new byte[96_000];
            new Random(42L).nextBytes(coldBlob);
            assertTrue(n1.lan.archiveColdBlobErasure("world", "region", 5, -3, coldBlob));
            assertArrayEquals(coldBlob, n1.lan.fetchAndReconstructColdBlob("world", "region", 5, -3));

            // 2. Take one stripe holder offline transiently for 60s (< 600s grace -> STORAGE_DEGRADED, 0 heals!).
            final List<String> stripeNodes = DaemonStoragePlacement.selectEcStripeNodes(
                "world", 5, -3, n1.lan.currentStorageMembers(), 2, 1
            );
            final String victimId = stripeNodes.stream().filter(id -> !"shard-1".equals(id)).findFirst().orElseThrow();
            mesh.get(victimId).networkOffline = true;

            // Surviving peers keep emitting 0x26 heartbeats while victim goes silent.
            wallMs.addAndGet(35_000L);
            for (final MeshNode node : mesh.values()) {
                if (!node.networkOffline) {
                    node.lan.emitStorageHeartbeat(wallMs.get());
                }
            }
            final LanStorageReplicationService.HealReport duringDegraded = n1.lan.healDegradedBlobs(wallMs.get());
            assertTrue(duringDegraded.healerAuthorized());
            assertEquals(1, duringDegraded.degradedPeersCount());
            assertEquals(0, duringDegraded.offlinePeersCount());
            assertEquals(0, duringDegraded.shardsHealed());
            // Even while victim is offline, RS (2+1) still reconstructs exact cold blob from surviving k=2 shards!
            assertArrayEquals(coldBlob, n1.lan.fetchAndReconstructColdBlob("world", "region", 5, -3));

            // 3. Advance continuous outage past storage-heal-grace-sec (600s) -> victim becomes STORAGE_OFFLINE.
            wallMs.addAndGet(605_000L);
            nanos.addAndGet(605_000_000_000L);
            for (final MeshNode node : mesh.values()) {
                if (!node.networkOffline) {
                    node.lan.emitStorageHeartbeat(wallMs.get());
                }
            }
            // Non-lowest online node (shard-4 or shard-3) must NOT run healing (single coordinator).
            final MeshNode nonHealer = !"shard-4".equals(victimId) ? n4 : n3;
            final LanStorageReplicationService.HealReport nonHealerReport = nonHealer.lan.healDegradedBlobs(wallMs.get());
            assertFalse(nonHealerReport.healerAuthorized());
            assertEquals(0, nonHealerReport.shardsHealed());

            // Lowest-ID online node (shard-1) heals the missing shard onto the surviving 4th peer!
            final LanStorageReplicationService.HealReport healReport = n1.lan.healDegradedBlobs(wallMs.get());
            assertTrue(healReport.healerAuthorized());
            assertEquals(1, healReport.offlinePeersCount());
            assertEquals(1, healReport.shardsHealed());
            assertTrue(healReport.bytesHealed() > 0L);
            assertArrayEquals(coldBlob, n1.lan.fetchAndReconstructColdBlob("world", "region", 5, -3));

            // 4. 0x22 Playerdata mirroring (LWW + remote GET recovery + GWAL Layer-3 capture).
            final UUID playerId = UUID.randomUUID();
            final byte[] newSave = "player-state-v2".getBytes(StandardCharsets.UTF_8);
            final byte[] staleSave = "player-state-v1".getBytes(StandardCharsets.UTF_8);
            final List<String> pdTargets = n1.lan.replicatePlayerData(playerId, 2_000L, newSave, wallMs.get());
            assertEquals(1, pdTargets.size());
            // Older timestamp must not overwrite newer state (LWW).
            n1.lan.replicatePlayerData(playerId, 1_000L, staleSave, wallMs.get());
            final LanStorageReplicationService.StoredPlayerData localPd = n1.lan.readLocalPlayerData(playerId);
            assertNotNull(localPd);
            assertArrayEquals(newSave, localPd.payload());
            // Peer without local copy can fetch via 0x22 GET from shard-1.
            final LanStorageReplicationService.StoredPlayerData fetched = nonHealer.lan.fetchPlayerData(playerId, "shard-1");
            assertNotNull(fetched);
            assertArrayEquals(newSave, fetched.payload());
        }
    }

    @Test
    void rejectsForgedAndSkewedFramesAndSupportsLiveLoopbackUdp(final @TempDir Path tempDir) throws Exception {
        final AtomicLong wallMs = new AtomicLong(System.currentTimeMillis());
        final AtomicLong nanos = new AtomicLong(System.nanoTime());

        final StorageDaemonConfig baseA = StorageDaemonConfig.defaults("udp-a", "udp-secret-123", tempDir.resolve("a-store"));
        final StorageDaemonConfig cfgA = new StorageDaemonConfig(
            new StorageDaemonConfig.DaemonSection(
                "udp-a", "us-east", "GOLDLEAF_CLUSTER_SECRET", "udp-secret-123",
                "127.0.0.1", 39186, tempDir.resolve("a.sock").toString(),
                tempDir.resolve("a-store").toString(), "reject", 30_000L
            ),
            new StorageDaemonConfig.WalSection(1, false, 256, 30, 4.0D, true, 4),
            new StorageDaemonConfig.RaidSection("raid1", 2, 2, 1, 16, 5_000, 30_000, 600),
            new StorageDaemonConfig.PeersSection(Map.of("udp-b", "127.0.0.1:39187"), List.of()),
            baseA.snapshots(),
            baseA.actions()
        );
        final StorageDaemonConfig baseB = StorageDaemonConfig.defaults("udp-b", "udp-secret-123", tempDir.resolve("b-store"));
        final StorageDaemonConfig cfgB = new StorageDaemonConfig(
            new StorageDaemonConfig.DaemonSection(
                "udp-b", "us-east", "GOLDLEAF_CLUSTER_SECRET", "udp-secret-123",
                "127.0.0.1", 39187, tempDir.resolve("b.sock").toString(),
                tempDir.resolve("b-store").toString(), "reject", 30_000L
            ),
            new StorageDaemonConfig.WalSection(1, false, 256, 30, 4.0D, true, 4),
            new StorageDaemonConfig.RaidSection("raid1", 2, 2, 1, 16, 5_000, 30_000, 600),
            new StorageDaemonConfig.PeersSection(Map.of("udp-a", "127.0.0.1:39186"), List.of()),
            baseB.snapshots(),
            baseB.actions()
        );

        try (StorageDaemonLock lockA = StorageDaemonLock.acquire(cfgA.resolvedStorageRoot());
             SingleSegmentChunkWal walA = SingleSegmentChunkWal.open(cfgA.resolvedStorageRoot(), cfgA.wal());
             RegionWalCompactor compA = new RegionWalCompactor(cfgA, lockA, walA, nanos::get);
             LanStorageReplicationService lanA = new LanStorageReplicationService(cfgA, walA, compA, null, wallMs::get, nanos::get);
             StorageDaemonLock lockB = StorageDaemonLock.acquire(cfgB.resolvedStorageRoot());
             SingleSegmentChunkWal walB = SingleSegmentChunkWal.open(cfgB.resolvedStorageRoot(), cfgB.wal());
             RegionWalCompactor compB = new RegionWalCompactor(cfgB, lockB, walB, nanos::get);
             LanStorageReplicationService lanB = new LanStorageReplicationService(cfgB, walB, compB, null, wallMs::get, nanos::get)) {

            // Fail-closed rejection: forged secret, raw unauthenticated 0x1A, and skewed 0x26 heartbeat.
            final byte[] rawDelta = DaemonStorageWireCodec.encodeLcaChunkDelta(
                new DaemonStorageWireCodec.LcaChunkDelta(
                    "world", "region", 0, 0, 0,
                    DaemonStorageWireCodec.computeContentHash64(new byte[] { 1, 2, 3 }),
                    DaemonStorageWireCodec.computeCrc32c(new byte[] { 1, 2, 3 }),
                    new byte[] { 1, 2, 3 }
                )
            );
            assertFalse(lanB.handleInboundFrame(rawDelta));
            assertFalse(lanB.handleInboundFrame(DaemonStorageWireCodec.wrapPeerFrame(rawDelta, "wrong-secret")));
            final DaemonStorageWireCodec.StorageHeartbeat skewedHb = lanA.buildLocalHeartbeat(wallMs.get() - 120_000L);
            assertFalse(lanB.handleInboundFrame(
                DaemonStorageWireCodec.encodeStorageHeartbeat(skewedHb, "udp-secret-123")
            ));
            assertEquals(3L, lanB.framesRejected());

            // Live UDP loopback roundtrip of 0x26 heartbeat + 0x1A chunk delta on isolated storagePorts (STORAGE-07).
            lanA.startUdpListener();
            lanB.startUdpListener();
            assertEquals(1, lanA.emitStorageHeartbeat(wallMs.get()));
            final byte[] chunkNbt = RegionWalCompactorTest.buildMinimalChunkNbt(2, 2, "minecraft:iron_block", 7L);
            assertEquals(List.of("udp-b"), lanA.replicateChunkDelta("world", "region", 0, 0, (2 << 5) | 2, chunkNbt));

            final long deadline = System.currentTimeMillis() + 3_000L;
            while (lanB.deltasIngestedIn() < 1L && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(1L, lanB.deltasIngestedIn());
            assertNotNull(walB.latestChunkPointer("world", "region", 0, 0, (2 << 5) | 2));
        }
    }

    private static void registerAllPeers(final Map<String, MeshNode> mesh, final long nowMs) {
        for (final MeshNode src : mesh.values()) {
            for (final MeshNode dst : mesh.values()) {
                if (!src.nodeId.equals(dst.nodeId)) {
                    src.lan.registerPeer(dst.nodeId, "us-east", "127.0.0.1", dst.lan.boundStoragePort(), nowMs);
                }
            }
        }
    }
}
