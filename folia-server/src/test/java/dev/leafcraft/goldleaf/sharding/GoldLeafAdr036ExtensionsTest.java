package dev.leafcraft.goldleaf.sharding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@code goldleaf-ADR-036} A.5 ({@code goldleaf:proxy_tag} + O(1) {@code 0x14}
 * unicast), §3.10 (multi-realm {@code server-group}), and A.6 (Ring 2 packet-only virtual replicas
 * + zero-flicker Ring 2-&gt;1 {@code entityId} promotion).
 */
class GoldLeafAdr036ExtensionsTest {

    @Test
    void proxyTagVerifiesFailClosedAndEnablesO1UnicastPlayerHandoff() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final UUID playerId = UUID.randomUUID();
        final byte[] encoded = GoldLeafProxyTagCodec.encode(
            "proxy-eu-1", "EU-Central", playerId, clock.get(), "secret-123");

        final GoldLeafProxyTagCodec.ProxyTag tag = GoldLeafProxyTagCodec.decodeAndVerify(
            encoded, playerId, "secret-123", clock.get() + 200L, 30_000L);
        assertEquals("proxy-eu-1", tag.proxyId());
        assertEquals("eu-central", tag.localeGroup());

        assertThrows(IOException.class, () -> GoldLeafProxyTagCodec.decodeAndVerify(
            encoded, playerId, "bad-secret", clock.get() + 200L, 30_000L));
        assertThrows(IOException.class, () -> GoldLeafProxyTagCodec.decodeAndVerify(
            encoded, playerId, "secret-123", clock.get() + 60_000L, 30_000L));

        final List<byte[]> proxyInbox = new CopyOnWriteArrayList<>();
        final List<byte[]> targetInbox = new CopyOnWriteArrayList<>();
        final List<byte[]> unrelatedProxyInbox = new CopyOnWriteArrayList<>();

        try (GoldLeafShardPeerTransport proxyTransport = GoldLeafShardPeerTransport.openUdp(
                 "proxy-eu-1", "127.0.0.1", 0, Map.of(), (from, bytes) -> proxyInbox.add(bytes));
             GoldLeafShardPeerTransport unrelatedProxy = GoldLeafShardPeerTransport.openUdp(
                 "proxy-na-1", "127.0.0.1", 0, Map.of(), (from, bytes) -> unrelatedProxyInbox.add(bytes));
             GoldLeafShardPeerTransport targetTransport = GoldLeafShardPeerTransport.openUdp(
                 "shard-b", "127.0.0.1", 0, Map.of(), (from, bytes) -> targetInbox.add(bytes))) {

            final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
            cfg.enabled = true;
            cfg.nodeId = "shard-a";
            cfg.clusterSecret = "secret-123";
            cfg.clockSkewMaxMs = 30_000L;
            cfg.peers = Map.of(
                "proxy-eu-1", "127.0.0.1:" + proxyTransport.boundPort(),
                "proxy-na-1", "127.0.0.1:" + unrelatedProxy.boundPort(),
                "shard-b", "127.0.0.1:" + targetTransport.boundPort()
            );

            final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
            try (GoldLeafShardPeerTransport localTransport = GoldLeafShardPeerTransport.openUdp(
                     "shard-a", "127.0.0.1", 0, cfg.peers, (from, bytes) -> { });
                 GoldLeafShardEngine engine = new GoldLeafShardEngine(
                     cfg, leaseTable, localTransport, new LcaResidencyManager(64), clock::get)) {

                assertFalse(engine.handleInboundProxyTag(playerId, new byte[]{1, 2, 3}));
                assertTrue(engine.handleInboundProxyTag(playerId, encoded));
                final GoldLeafShardEngine.PlayerProxyBinding binding = engine.getPlayerProxyBinding(playerId);
                assertNotNull(binding);
                assertEquals("proxy-eu-1", binding.proxyId());
                assertEquals("eu-central", binding.localeGroup());

                engine.onProxyPlayerSwitchRequest(null, playerId, "shard-b", 32, 0);
                assertEquals(1L, engine.playerHandoffsEmitted());
                assertEquals(1L, engine.playerHandoffsUnicast());

                final long deadline = System.currentTimeMillis() + 2_000L;
                while ((proxyInbox.isEmpty() || targetInbox.isEmpty()) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L);
                }
                assertEquals(1, proxyInbox.size(), "Owner proxy must receive unicast 0x14");
                assertEquals(1, targetInbox.size(), "Target shard must receive 0x14 pending handoff");
                assertEquals(0, unrelatedProxyInbox.size(), "Unrelated proxy must not receive unicast 0x14");
            }
        }
    }

    @Test
    void heartbeatServerGroupRoundTripsAndIgnoresCrossRealmPeers() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_200_000L);
        final var hb = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
            "fac-1", "na-east", "127.0.0.1", 25565, "127.0.0.1", 25575,
            1L, 1L, 10_000, 12_000, 4, 1, 50_000L, 1_000, 100, 40_000, 0, clock.get(), "Factions"
        );
        final byte[] wire = GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hb, "realm-sec");
        final var decoded = GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(wire, "realm-sec");
        assertEquals("factions", decoded.serverGroup());

        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "surv-1";
        cfg.serverGroup = "survival";
        cfg.clusterSecret = "realm-sec";
        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("surv-1");
        try (GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.openUdp(
                 "surv-1", "127.0.0.1", 0, Map.of(), (from, bytes) -> { });
             GoldLeafShardEngine engine = new GoldLeafShardEngine(
                 cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get)) {

            engine.onInboundFrame("fac-1", wire);
            assertNull(engine.getPeerHeartbeat("fac-1"),
                "Heartbeats from a different server-group must be ignored");

            final var sameGroupHb = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "surv-2", "na-east", "127.0.0.1", 25566, "127.0.0.1", 25576,
                1L, 1L, 10_000, 12_000, 4, 1, 50_000L, 1_000, 100, 40_000, 0, clock.get(), "survival"
            );
            engine.onInboundFrame(
                "surv-2",
                GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(sameGroupHb, "realm-sec")
            );
            assertNotNull(engine.getPeerHeartbeat("surv-2"),
                "Heartbeats from the same server-group must be accepted");
        }
    }

    @Test
    void ring2VirtualReplicasThrottleUpdatesAndPreserveEntityIdOnPromotionToRing1() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_300_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-a";
        cfg.visibility.enabled = true;
        cfg.visibility.viewDistanceBlocks = 128;
        cfg.visibility.maxVisibleShadowPlayers = 16;
        cfg.crowdOffload.ring1MaxLiveReplicas = 2;
        cfg.crowdOffload.ring2MaxDecimatedPlayers = 2;
        cfg.crowdOffload.ring2UpdateHz = 4; // 250ms cadence
        cfg.crowdOffload.perObserverMaxBytesPerSec = 32_768;

        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
        try (GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.openUdp(
                 "shard-a", "127.0.0.1", 0, Map.of(), (from, bytes) -> { });
             GoldLeafShardEngine engine = new GoldLeafShardEngine(
                 cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get);
             CrossShardPlayerReplicaManager mgr = new CrossShardPlayerReplicaManager(
                 engine, cfg.visibility, clock::get, false)) {

            // Inject 5 remote players at distances 5, 10, 20, 30, 40 blocks from observer (0,0)
            final List<UUID> ids = new ArrayList<>();
            final List<GoldLeafShardPeerTransport.PlayerKinematicEntry> entries = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                final UUID id = UUID.randomUUID();
                ids.add(id);
                entries.add(new GoldLeafShardPeerTransport.PlayerKinematicEntry(
                    id, "Bot" + i, (i + 1) * 10.0D, 64.0D, 0.0D, 0.0F, 0.0F, 0.0F, (byte) 0));
            }
            mgr.onInboundKinematicBatch(new GoldLeafShardPeerTransport.PlayerKinematicBatch(
                "shard-b", "minecraft:overworld", entries));

            final CrowdOffloadCoordinator.LodPlan plan1 =
                mgr.applyCrowdLodForObserver("minecraft:overworld", 0.0D, 0.0D, 0);
            assertEquals(2, plan1.ring1Live().size());
            assertEquals(2, plan1.ring2Decimated().size());
            assertEquals(1, plan1.ring3Culled().size());
            assertEquals(2, mgr.ring2VirtualReplicaCount());
            assertEquals(2L, mgr.ring2VirtualSpawns());

            // Verify Ring 2 cadence throttling (< 250ms skips update; >= 250ms emits update)
            final UUID ring2Player = plan1.ring2Decimated().get(0);
            final int originalVirtualEntityId = mgr.getRing2VirtualReplica(ring2Player).entityId();
            clock.addAndGet(100L);
            mgr.applyCrowdLodForObserver("minecraft:overworld", 0.0D, 0.0D, 0);
            assertEquals(0L, mgr.ring2VirtualUpdates());

            clock.addAndGet(200L);
            mgr.applyCrowdLodForObserver("minecraft:overworld", 0.0D, 0.0D, 0);
            assertEquals(2L, mgr.ring2VirtualUpdates());

            // Move observer next to ring2Player so it promotes Ring 2 -> Ring 1 preserving exact entityId
            final double r2x = mgr.getRemoteSnapshot(ring2Player).entry().x();
            final CrowdOffloadCoordinator.LodPlan plan2 =
                mgr.applyCrowdLodForObserver("minecraft:overworld", r2x, 0.0D, 0);
            assertTrue(plan2.ring1Live().contains(ring2Player));
            assertNull(mgr.getRing2VirtualReplica(ring2Player));
            assertEquals(originalVirtualEntityId, mgr.peekPromotedEntityId(ring2Player));
            assertTrue(mgr.ring2ToRing1Promotions() >= 1L);
        }
    }

    @Test
    void sustainedCrowdOffloadRenewsRosterExpiryWhenPrimaryLeaseRenews() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_400_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-a";
        cfg.leaseTtlMs = 10_000L;
        cfg.crowdOffload.enabled = true;
        cfg.crowdOffload.playerThreshold = 3;
        cfg.crowdOffload.releaseThreshold = 1;
        cfg.crowdOffload.holdSec = 2;
        cfg.crowdOffload.cooldownSec = 3;
        cfg.crowdOffload.maxOffloadShardsPerSection = 1;

        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a", clock::get);
        try (GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.openUdp(
                 "shard-a", "127.0.0.1", 0, Map.of(), (from, bytes) -> { });
             GoldLeafShardEngine engine = new GoldLeafShardEngine(
                 cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get)) {

            // Register a healthy peer shard-b via 0x1D heartbeat
            final var peerHb = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "shard-b", "global", "127.0.0.1", 25566, "127.0.0.1", 25576,
                1L, 1L, 5_000, 6_000, 0, 0, 0L, 1_000, 100, 40_000, 0, clock.get(), "default"
            );
            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(peerHb, ""));

            // Acquire primary lease for (0,0) and trigger 0x1E scale-up after holdSec=2s
            final var sectionKey = new GoldLeafShardLeaseTable.SectionKey("minecraft:overworld", 0, 0);
            engine.ensureAndRenewLocalLeases(List.of(sectionKey));
            assertNull(engine.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 4, 10.0D));
            clock.addAndGet(2_500L);
            final var initialSync = engine.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 4, 10.0D);
            assertNotNull(initialSync);
            assertEquals(List.of("shard-b"), initialSync.offloadShardIds());
            final long initialExpiry = initialSync.expiresAtMillis();

            // Advance 6s (> half of 10s leaseTtlMs), renew primary lease, and evaluate again with sustained crowd
            clock.addAndGet(6_000L);
            engine.ensureAndRenewLocalLeases(List.of(sectionKey));
            final var renewedSync = engine.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 4, 10.0D);
            assertNotNull(renewedSync, "Active 0x1E roster must renew its expiresAtMillis when primary lease advances");
            assertEquals(List.of("shard-b"), renewedSync.offloadShardIds());
            assertTrue(renewedSync.expiresAtMillis() > initialExpiry,
                "Renewed 0x1E roster expiry must advance beyond initial expiry");

            // Advance past original expiry — roster must STILL be active!
            clock.set(initialExpiry + 1_000L);
            final var activeAfterInitialExpiry =
                engine.crowdOffloadCoordinator().getActiveRoster("minecraft:overworld", 0, 0, clock.get());
            assertNotNull(activeAfterInitialExpiry,
                "Sustained 0x1E roster must remain active past its original lease-ttl-ms");
        }
    }

    @Test
    void nasLessPlayerDataBackupSurvivesPrimaryLossAndRecoversOnSurvivingPeer() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_500_000L);
        final UUID playerId = UUID.randomUUID();
        final byte[] nbtPayload = "gzip-playerdata-diamond-sword-xp29".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // Verify 0x22 HMAC tamper rejection (S-004)
        final var op = new GoldLeafShardPeerTransport.PlayerDataBackupOp(
            GoldLeafShardPeerTransport.PLAYER_DATA_OP_PUT,
            UUID.randomUUID(),
            "shard-a",
            playerId,
            clock.get(),
            true,
            clock.get(),
            nbtPayload
        );
        final byte[] wire = GoldLeafShardPeerTransport.encodePlayerDataBackupOp(op, "pd-secret");
        assertEquals(playerId, GoldLeafShardPeerTransport.decodePlayerDataBackupOp(wire, "pd-secret").playerId());
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.decodePlayerDataBackupOp(wire, "wrong-secret"));

        final GoldLeafShardEngine[] engines = new GoldLeafShardEngine[3];
        try (GoldLeafShardPeerTransport tA = GoldLeafShardPeerTransport.openUdp(
                 "shard-a", "127.0.0.1", 0, Map.of(), (from, bytes) -> { if (engines[0] != null) engines[0].onInboundFrame(from, bytes); });
             GoldLeafShardPeerTransport tB = GoldLeafShardPeerTransport.openUdp(
                 "shard-b", "127.0.0.1", 0, Map.of(), (from, bytes) -> { if (engines[1] != null) engines[1].onInboundFrame(from, bytes); });
             GoldLeafShardPeerTransport tC = GoldLeafShardPeerTransport.openUdp(
                 "shard-c", "127.0.0.1", 0, Map.of(), (from, bytes) -> { if (engines[2] != null) engines[2].onInboundFrame(from, bytes); })) {

            tA.upsertPeer("shard-b", new java.net.InetSocketAddress("127.0.0.1", tB.boundPort()));
            tB.upsertPeer("shard-a", new java.net.InetSocketAddress("127.0.0.1", tA.boundPort()));
            tB.upsertPeer("shard-c", new java.net.InetSocketAddress("127.0.0.1", tC.boundPort()));
            tC.upsertPeer("shard-b", new java.net.InetSocketAddress("127.0.0.1", tB.boundPort()));

            final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
            cfgA.enabled = true; cfgA.nodeId = "shard-a"; cfgA.clusterSecret = "pd-secret";
            cfgA.placement.replicationFactor = 2;
            final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
            cfgB.enabled = true; cfgB.nodeId = "shard-b"; cfgB.clusterSecret = "pd-secret";
            cfgB.placement.replicationFactor = 2;
            final GoldLeafConfig.Sharding cfgC = new GoldLeafConfig.Sharding();
            cfgC.enabled = true; cfgC.nodeId = "shard-c"; cfgC.clusterSecret = "pd-secret";
            cfgC.placement.replicationFactor = 2;

            try (GoldLeafShardEngine engA = new GoldLeafShardEngine(
                     cfgA, new GoldLeafShardLeaseTable("shard-a", clock::get), tA, new LcaResidencyManager(32), clock::get);
                 GoldLeafShardEngine engB = new GoldLeafShardEngine(
                     cfgB, new GoldLeafShardLeaseTable("shard-b", clock::get), tB, new LcaResidencyManager(32), clock::get);
                 GoldLeafShardEngine engC = new GoldLeafShardEngine(
                     cfgC, new GoldLeafShardLeaseTable("shard-c", clock::get), tC, new LcaResidencyManager(32), clock::get)) {
                engines[0] = engA;
                engines[1] = engB;
                engines[2] = engC;

                // shard-a replicates playerdata to shard-b
                assertEquals(1, engA.replicatePlayerDataBackup(playerId, nbtPayload));
                final long deadline = System.currentTimeMillis() + 2_000L;
                while (engB.getLocalPlayerDataBackup(playerId) == null && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L);
                }
                assertNotNull(engB.getLocalPlayerDataBackup(playerId), "Backup peer shard-b must persist 0x22 replica");

                // Simulate permanent loss of shard-a: close engA, then shard-c hydrates from surviving shard-b
                engA.close();
                final byte[] recovered = engC.fetchPlayerDataBackupFromPeers(playerId, 1_500L);
                assertNotNull(recovered, "Surviving peer shard-c must recover playerdata after shard-a dies");
                org.junit.jupiter.api.Assertions.assertArrayEquals(nbtPayload, recovered);
            }
        }
    }

    @Test
    void maintenanceTickDrivesRing2CrowdLodAutomatically() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_600_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-a";
        cfg.crowdOffload.enabled = true;
        cfg.crowdOffload.ring1MaxLiveReplicas = 2;
        cfg.crowdOffload.ring2MaxDecimatedPlayers = 10;
        cfg.crowdOffload.ring2UpdateHz = 4;
        cfg.visibility.enabled = true;
        cfg.visibility.viewDistanceBlocks = 128;

        try (GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.openUdp(
                 "shard-a", "127.0.0.1", 0, Map.of(), (from, bytes) -> { });
             GoldLeafShardEngine engine = new GoldLeafShardEngine(
                 cfg, new GoldLeafShardLeaseTable("shard-a", clock::get), transport, new LcaResidencyManager(32), clock::get);
             CrossShardPlayerReplicaManager manager = new CrossShardPlayerReplicaManager(
                 engine, cfg.visibility, clock::get, false)) {

            // One local observer at (0, 64, 0)
            manager.recordLocalSampleForTest(
                "minecraft:overworld",
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(
                    UUID.randomUUID(), "Observer", 0.0, 64.0, 0.0, 0f, 0f, 0f, (byte) 0
                )
            );
            // Four remote players at increasing distances (ring1MaxLiveReplicas=2 minus 1 local player -> 1 Ring 1, 3 Ring 2)
            final List<GoldLeafShardPeerTransport.PlayerKinematicEntry> remotes = List.of(
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(UUID.randomUUID(), "R1", 5.0, 64.0, 0.0, 0f, 0f, 0f, (byte) 0),
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(UUID.randomUUID(), "R2", 10.0, 64.0, 0.0, 0f, 0f, 0f, (byte) 0),
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(UUID.randomUUID(), "R3", 30.0, 64.0, 0.0, 0f, 0f, 0f, (byte) 0),
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(UUID.randomUUID(), "R4", 45.0, 64.0, 0.0, 0f, 0f, 0f, (byte) 0)
            );
            manager.onInboundKinematicBatch(new GoldLeafShardPeerTransport.PlayerKinematicBatch(
                "shard-b", "minecraft:overworld", remotes
            ));

            manager.runMaintenanceTick();
            assertEquals(3, manager.ring2VirtualReplicaCount(),
                "runMaintenanceTick must automatically drive 3-ring LOD and spawn Ring 2 virtual entities");
            assertEquals(3L, manager.ring2VirtualSpawns());
        }
    }

    @Test
    void handoffWaitsFor0x16AckAndRejectsStaleOutOfOrder0x15Snapshots() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_700_000L);
        final UUID playerId = UUID.randomUUID();
        final byte[] staleCheckpoint = "pos=-127.5,120.0,-47.5".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final byte[] freshHandoff = "pos=545.2,120.0,16.0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final byte[] lateCheckpoint = "pos=500.0,120.0,16.0".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";

        final java.util.List<byte[]> heldForB = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicBoolean delayFramesToB = new java.util.concurrent.atomic.AtomicBoolean(false);
        final GoldLeafShardEngine[] engines = new GoldLeafShardEngine[2];

        try (GoldLeafShardPeerTransport tA = GoldLeafShardPeerTransport.openUdp(
                 "shard-a", "127.0.0.1", 0, Map.of(), (from, bytes) -> { if (engines[0] != null) engines[0].onInboundFrame(from, bytes); });
             GoldLeafShardPeerTransport tB = GoldLeafShardPeerTransport.openUdp(
                 "shard-b", "127.0.0.1", 0, Map.of(), (from, bytes) -> {
                     try {
                         if (delayFramesToB.get()
                             && GoldLeafShardPeerTransport.peekFrameType(bytes) == GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_SNAPSHOT) {
                             heldForB.add(bytes);
                             return;
                         }
                     } catch (final IOException ignored) {
                         // fall through
                     }
                     if (engines[1] != null) {
                         engines[1].onInboundFrame(from, bytes);
                     }
                 })) {

            tA.upsertPeer("shard-b", new java.net.InetSocketAddress("127.0.0.1", tB.boundPort()));
            tB.upsertPeer("shard-a", new java.net.InetSocketAddress("127.0.0.1", tA.boundPort()));

            try (GoldLeafShardEngine engA = new GoldLeafShardEngine(
                     cfgA, new GoldLeafShardLeaseTable("shard-a", clock::get), tA, new LcaResidencyManager(32), clock::get);
                 GoldLeafShardEngine engB = new GoldLeafShardEngine(
                     cfgB, new GoldLeafShardLeaseTable("shard-b", clock::get), tB, new LcaResidencyManager(32), clock::get)) {
                engines[0] = engA;
                engines[1] = engB;
                tB.setInboundHandler((from, bytes) -> {
                    try {
                        if (delayFramesToB.get()
                            && GoldLeafShardPeerTransport.peekFrameType(bytes) == GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_SNAPSHOT) {
                            heldForB.add(bytes);
                            return;
                        }
                    } catch (final IOException ignored) {
                        // fall through
                    }
                    engB.onInboundFrame(from, bytes);
                });

                // 1. Periodic 0x15 failover checkpoint arrives on shard-b earlier
                engA.onPlayerStateSnapshotReady(null, playerId, "shard-b", staleCheckpoint);
                final long ackDeadline = System.currentTimeMillis() + 2_000L;
                while (engA.playerStateAcksReceived() < 1L && System.currentTimeMillis() < ackDeadline) {
                    Thread.sleep(5L);
                }
                assertEquals(1L, engA.playerStateAcksReceived());

                // 2. Player crosses seam: hold fresh 0x15 in transit so 0x14 cannot outrun it
                delayFramesToB.set(true);
                engA.onPlayerStateSnapshotReady(null, playerId, "shard-b", freshHandoff);
                engA.onProxyPlayerSwitchRequest(null, playerId, "shard-b", 34, 1);

                // 0x14 must be deferred until 0x16 ACK confirms shard-b stored freshHandoff
                assertEquals(0L, engA.playerHandoffsEmitted(),
                    "0x14 handoff must wait for 0x16 ACK of fresh 0x15 snapshot instead of racing ahead");

                // Late periodic checkpoint attempted while player is in handoff must be ignored
                final long heldDeadline = System.currentTimeMillis() + 2_000L;
                while (heldForB.isEmpty() && System.currentTimeMillis() < heldDeadline) {
                    Thread.sleep(5L);
                }
                engA.onPlayerStateSnapshotReady(null, playerId, "shard-b", lateCheckpoint);
                Thread.sleep(25L);
                assertEquals(1, heldForB.size(), "Late checkpoint during active handoff must not emit another 0x15");

                // 3. Deliver held fresh 0x15 to shard-b -> shard-b sends 0x16 -> shard-a immediately emits 0x14
                delayFramesToB.set(false);
                for (final byte[] f : heldForB) {
                    engB.onInboundFrame("shard-a", f);
                }
                final long handoffDeadline = System.currentTimeMillis() + 2_000L;
                while (engA.playerHandoffsEmitted() < 1L && System.currentTimeMillis() < handoffDeadline) {
                    Thread.sleep(5L);
                }
                assertEquals(1L, engA.playerHandoffsEmitted(), "0x16 ACK must release the deferred 0x14 handoff");

                // 4. Even if an out-of-order stale 0x15 (older transferId=1) arrives later, it must NOT overwrite transferId=2
                final byte[] outOfOrderStale = GoldLeafShardPeerTransport.encodePlayerStateFragment(
                    new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment(
                        "minecraft:overworld", playerId, "shard-a", "shard-b",
                        1L, 0, 1, GoldLeafShardPeerTransport.computeCrc32c(staleCheckpoint), staleCheckpoint
                    )
                );
                engB.onInboundFrame("shard-a", outOfOrderStale);
                org.junit.jupiter.api.Assertions.assertArrayEquals(
                    freshHandoff,
                    engB.consumePendingPlayerState(playerId),
                    "Target shard must consume fresh handoff 0x15 and ignore stale out-of-order 0x15"
                );

                // 5. Fallback timeout: if target never sends 0x16 ACK, retransmitUnackedPlayerStates flushes 0x14
                final UUID player2 = UUID.randomUUID();
                delayFramesToB.set(true);
                engA.onPlayerStateSnapshotReady(null, player2, "shard-b", freshHandoff);
                engA.onProxyPlayerSwitchRequest(null, player2, "shard-b", 35, 1);
                assertEquals(1L, engA.playerHandoffsEmitted(), "Second player 0x14 should initially wait for 0x16");
                clock.addAndGet(200L);
                engA.retransmitUnackedPlayerStates();
                assertEquals(2L, engA.playerHandoffsEmitted(), "Deferred 0x14 must flush after ACK wait timeout");
            }
        }
    }

    @Test
    void worldClockSync0x23RoundTripsElectsLeaderAndRejectsTamperedFrames() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_800_000L);
        final String secret = "phase1-clock-secret";
        final GoldLeafShardPeerTransport.WorldClockSync sync = new GoldLeafShardPeerTransport.WorldClockSync(
            "shard-a", "survival", "minecraft:overworld", 12_345L, 99_999L, 0.75F, 0.25F, true, false, clock.get()
        );
        final byte[] encoded = GoldLeafShardPeerTransport.encodeWorldClockSync(sync, secret);
        final GoldLeafShardPeerTransport.WorldClockSync decoded =
            GoldLeafShardPeerTransport.decodeWorldClockSync(encoded, secret);
        assertEquals("shard-a", decoded.leaderNodeId());
        assertEquals("survival", decoded.serverGroup());
        assertEquals("minecraft:overworld", decoded.worldId());
        assertEquals(12_345L, decoded.dayTicks());
        assertEquals(99_999L, decoded.gameTime());
        assertEquals(0.75F, decoded.rainLevel(), 0.001F);
        assertTrue(decoded.raining());
        assertFalse(decoded.thundering());

        // Tampered HMAC must fail closed (S-004)
        final byte[] tampered = encoded.clone();
        tampered[tampered.length - 1] ^= 0x55;
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.decodeWorldClockSync(tampered, secret));

        // Deterministic leader election & follower delivery over real UDP
        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        cfgA.serverGroup = "survival";
        cfgA.clusterSecret = secret;

        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";
        cfgB.serverGroup = "survival";
        cfgB.clusterSecret = secret;

        final GoldLeafShardEngine[] engines = new GoldLeafShardEngine[2];
        final java.util.concurrent.atomic.AtomicReference<GoldLeafShardPeerTransport.WorldClockSync> receivedOnB =
            new java.util.concurrent.atomic.AtomicReference<>();

        try (GoldLeafShardPeerTransport tA = GoldLeafShardPeerTransport.openUdp(
                 "shard-a", "127.0.0.1", 0, Map.of(), (from, bytes) -> { if (engines[0] != null) engines[0].onInboundFrame(from, bytes); });
             GoldLeafShardPeerTransport tB = GoldLeafShardPeerTransport.openUdp(
                 "shard-b", "127.0.0.1", 0, Map.of(), (from, bytes) -> { if (engines[1] != null) engines[1].onInboundFrame(from, bytes); })) {
            tA.upsertPeer("shard-b", new java.net.InetSocketAddress("127.0.0.1", tB.boundPort()));
            tB.upsertPeer("shard-a", new java.net.InetSocketAddress("127.0.0.1", tA.boundPort()));

            try (GoldLeafShardEngine engA = new GoldLeafShardEngine(
                     cfgA, new GoldLeafShardLeaseTable("shard-a", clock::get), tA, new LcaResidencyManager(32), clock::get);
                 GoldLeafShardEngine engB = new GoldLeafShardEngine(
                     cfgB, new GoldLeafShardLeaseTable("shard-b", clock::get), tB, new LcaResidencyManager(32), clock::get)) {
                engines[0] = engA;
                engines[1] = engB;
                engB.setWorldClockSyncListener(receivedOnB::set);

                // Exchange 0x1D heartbeats so shard-b sees shard-a (lexicographically lower)
                engA.broadcastHeartbeat(1, 0, 1, 100L);
                engB.broadcastHeartbeat(1, 0, 0, 100L);
                final long hbDeadline = System.currentTimeMillis() + 2_000L;
                while (engB.isClockLeader() && System.currentTimeMillis() < hbDeadline) {
                    Thread.sleep(5L);
                }
                assertTrue(engA.isClockLeader(), "shard-a must be elected clock leader");
                assertFalse(engB.isClockLeader(), "shard-b must defer clock leadership to shard-a");

                assertTrue(engA.broadcastWorldClockSync("minecraft:overworld", 18_000L, 50_000L, 1.0F, 0.5F, true, true) >= 1);
                final long syncDeadline = System.currentTimeMillis() + 2_000L;
                while (receivedOnB.get() == null && System.currentTimeMillis() < syncDeadline) {
                    Thread.sleep(5L);
                }
                assertNotNull(receivedOnB.get(), "Follower shard-b must receive 0x23 world clock sync");
                assertEquals(18_000L, receivedOnB.get().dayTicks());
                assertTrue(receivedOnB.get().raining());
                assertTrue(receivedOnB.get().thundering());

                // Rotating weather/clock ownership: shard-b claims authority on a local weather/sleep event
                final java.util.concurrent.atomic.AtomicReference<GoldLeafShardPeerTransport.WorldClockSync> receivedOnA =
                    new java.util.concurrent.atomic.AtomicReference<>();
                engA.setWorldClockSyncListener(syncOnA -> {
                    if (engA.acceptWorldClockAuthority(syncOnA.leaderNodeId(), syncOnA.timestampMillis())) {
                        receivedOnA.set(syncOnA);
                    }
                });
                assertTrue(engB.acceptWorldClockAuthority(receivedOnB.get().leaderNodeId(), receivedOnB.get().timestampMillis()));
                clock.addAndGet(500L);
                assertTrue(engB.broadcastWorldClockSync("minecraft:overworld", 1_000L, 51_000L, 0.0F, 0.0F, false, false) >= 1);
                final long rotDeadline = System.currentTimeMillis() + 2_000L;
                while (receivedOnA.get() == null && System.currentTimeMillis() < rotDeadline) {
                    Thread.sleep(5L);
                }
                assertNotNull(receivedOnA.get(), "shard-a must accept rotating weather/clock update from shard-b");
                assertEquals("shard-b", engA.activeClockAuthorityNodeId());
                assertTrue(engB.isClockLeader(), "shard-b must hold rotating clock authority after claiming it");
                assertFalse(engA.isClockLeader(), "shard-a must defer to rotating authority shard-b");
            }
        }
    }

    @Test
    void playerStateSnapshotRoundTripsTransientSprintPoseAndEntityIdTags() throws Exception {
        final net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
        tag.putInt("GoldLeafClientEntityId", 1_454_329_861);
        tag.putBoolean("GoldLeafSprinting", true);
        tag.putBoolean("GoldLeafShiftKeyDown", true);
        tag.putBoolean("GoldLeafSwimming", false);
        tag.putBoolean("GoldLeafFallFlying", true);

        final byte[] wire = io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec.encode(tag);
        final net.minecraft.nbt.CompoundTag decoded =
            io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec.decode(wire);
        assertEquals(1_454_329_861, decoded.getIntOr("GoldLeafClientEntityId", -1));
        assertTrue(decoded.getBooleanOr("GoldLeafSprinting", false));
        assertTrue(decoded.getBooleanOr("GoldLeafShiftKeyDown", false));
        assertFalse(decoded.getBooleanOr("GoldLeafSwimming", false));
        assertTrue(decoded.getBooleanOr("GoldLeafFallFlying", false));
    }

    @Test
    void transientPlayerStateSnapshotRoundTripsCooldownsInputAndCombatCounters() throws Exception {
        final Map<String, Integer> cooldowns = new java.util.LinkedHashMap<>();
        cooldowns.put("minecraft:ender_pearl", 18);
        cooldowns.put("minecraft:shield", 75);
        final byte inputFlags = (byte) (1 | 16 | 64); // forward + jump + sprint
        final var original = new BuiltInShardingDataContributors.TransientPlayerStateSnapshot(
            inputFlags,
            0.42D,
            -0.05D,
            0.11D,
            14,
            9,
            120,
            7,
            3,
            1,
            45,
            cooldowns
        );
        final byte[] encoded = BuiltInShardingDataContributors.encodeTransientPlayerState(original);
        final var decoded = BuiltInShardingDataContributors.decodeTransientPlayerState(encoded);
        assertNotNull(decoded);
        assertEquals(inputFlags, decoded.inputFlags());
        assertEquals(0.42D, decoded.knownMoveX(), 1.0E-9);
        assertEquals(-0.05D, decoded.knownMoveY(), 1.0E-9);
        assertEquals(0.11D, decoded.knownMoveZ(), 1.0E-9);
        assertEquals(14, decoded.attackStrengthTicker());
        assertEquals(9, decoded.invulnerableTime());
        assertEquals(120, decoded.fallFlyTicks());
        assertEquals(7, decoded.autoSpinAttackTicks());
        assertEquals(3, decoded.arrowCount());
        assertEquals(1, decoded.stingerCount());
        assertEquals(45, decoded.ticksFrozen());
        assertEquals(Map.of("minecraft:ender_pearl", 18, "minecraft:shield", 75), decoded.cooldowns());

        // Fail-closed on unsupported version or truncated payload (S-004)
        final byte[] badVersion = encoded.clone();
        badVersion[0] = 99;
        assertNull(BuiltInShardingDataContributors.decodeTransientPlayerState(badVersion));
        assertNull(BuiltInShardingDataContributors.decodeTransientPlayerState(new byte[]{1}));
    }

    @Test
    void itemCooldownsSnapshotReturnsOnlyActiveRemainingCooldowns() {
        final net.minecraft.world.item.ItemCooldowns cooldowns = new net.minecraft.world.item.ItemCooldowns();
        final net.minecraft.resources.Identifier pearl = net.minecraft.resources.Identifier.parse("minecraft:ender_pearl");
        final net.minecraft.resources.Identifier shield = net.minecraft.resources.Identifier.parse("minecraft:shield");
        cooldowns.addCooldown(pearl, 3, false);
        cooldowns.addCooldown(shield, 10, false);

        for (int i = 0; i < 3; i++) {
            cooldowns.tick();
        }
        final Map<net.minecraft.resources.Identifier, Integer> snap = cooldowns.goldleaf$snapshotRemainingCooldowns();
        assertFalse(snap.containsKey(pearl), "Expired cooldown must not be included in 0x15 snapshot");
        assertEquals(7, snap.get(shield));
    }
}
