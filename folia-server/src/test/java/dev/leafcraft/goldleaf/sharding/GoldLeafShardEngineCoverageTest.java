package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafShardEngineCoverageTest {

    @Test
    void residentPlayerDrainSnapshotEqualityHashCodeAndToString() {
        final UUID pid = UUID.randomUUID();
        final var a = new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(pid, "world", 1, 2, new byte[]{1, 2});
        final var b = new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(pid, "world", 1, 2, new byte[]{1, 2});
        assertEquals(a, a);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertTrue(a.toString().contains("ResidentPlayerDrainSnapshot"));
        assertNotEquals(a, "other");
        assertNotEquals(a, new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(UUID.randomUUID(), "world", 1, 2, new byte[]{1, 2}));
        assertNotEquals(a, new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(pid, "nether", 1, 2, new byte[]{1, 2}));
        assertNotEquals(a, new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(pid, "world", 9, 2, new byte[]{1, 2}));
        assertNotEquals(a, new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(pid, "world", 1, 9, new byte[]{1, 2}));
        assertNotEquals(a, new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(pid, "world", 1, 2, new byte[]{9}));
    }

    @Test
    void shardEngineInboundFramesHeartbeatLeasesDrainAndStaticTerritories() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-a";
        cfg.localeGroup = "us-east";
        cfg.serverGroup = "survival";
        cfg.clusterSecret = "sec-123";
        cfg.peers = Map.of("shard-b", "127.0.0.1:25666", "shard-c", "127.0.0.1:25667");
        final var terr = new GoldLeafConfig.Sharding.Placement.StaticTerritory();
        terr.world = "world";
        terr.primaryShard = "shard-a";
        terr.minRegionX = 0;
        terr.maxRegionX = 2;
        terr.minRegionZ = 0;
        terr.maxRegionZ = 2;
        cfg.placement.staticTerritories = new java.util.ArrayList<>(List.of(terr));

        final List<byte[]> outbound = new CopyOnWriteArrayList<>();
        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
        try (GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
                 "shard-a", java.util.Set.of("shard-b", "shard-c"), (target, frame) -> outbound.add(frame));
             GoldLeafShardEngine engine = new GoldLeafShardEngine(
                 cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get)) {

            // Null / empty / malformed / unknown frame types fail closed
            engine.onInboundFrame("shard-b", null);
            engine.onInboundFrame("shard-b", new byte[0]);
            engine.onInboundFrame("shard-b", new byte[]{1, 2, 3});
            final byte[] unknownFrame = new byte[]{0x4C, 0x53, 0x48, 0x44, 0x01, (byte) 0x7E, 0, 0};
            engine.onInboundFrame("shard-b", unknownFrame);
            assertTrue(engine.malformedFramesRejected() >= 1L);

            // Receive healthy heartbeats from shard-b (low load) and shard-c (draining)
            final var hbB = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "shard-b", "us-east", "127.0.0.1", 25566, "127.0.0.1", 25666,
                1L, 1L, 8_000, 10_000, 3, 1, 50_000L, 1_000, 100, 40_000, 0, clock.get(), "survival"
            );
            final var hbC = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "shard-c", "eu-west", "127.0.0.1", 25567, "127.0.0.1", 25667,
                1L, 1L, 35_000, 45_000, 90, 5, 10_000L, 1_000, 100, 40_000,
                GoldLeafShardPeerTransport.NODE_FLAG_DRAINING, clock.get(), "survival"
            );
            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hbB, cfg.clusterSecret));
            engine.onInboundFrame("shard-c", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hbC, cfg.clusterSecret));

            assertEquals("shard-b", engine.selectHealthiestDrainTarget(null));
            assertEquals("shard-b", engine.selectHealthiestDrainTarget("shard-b"));
            assertNull(engine.selectHealthiestDrainTarget("shard-a"));
            assertNull(engine.selectHealthiestDrainTarget("shard-c"));
            assertTrue(engine.knownPeerShardIds().contains("shard-b"));

            // Ensure & renew local leases + broadcast heartbeat
            engine.ensureAndRenewLocalLeases(List.of(new GoldLeafShardLeaseTable.SectionKey("world", 0, 0)));
            engine.broadcastHeartbeat(10_000, 12_000, 2, 50_000L);
            assertTrue(outbound.size() >= 1);

            // Listeners receive halo v1, halo v11, seam tick, combat, handoff
            final AtomicLong received = new AtomicLong();
            engine.setHaloBatchListener(b -> received.incrementAndGet());
            engine.setHaloBatchV11Listener(b -> received.incrementAndGet());
            engine.setSeamTickListener(t -> received.incrementAndGet());
            engine.setCombatListener(c -> received.incrementAndGet());
            engine.setHandoffListener(h -> received.incrementAndGet());

            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.wrapPeerFrame(GoldLeafShardPeerTransport.encodeHaloVoxelBatch(
                "world", 1L, new long[]{0L}, new int[]{0}, new int[]{1}, 1), cfg.clusterSecret));
            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.wrapPeerFrame(GoldLeafShardPeerTransport.encodeHaloVoxelBatchV11(
                new GoldLeafShardPeerTransport.HaloVoxelBatchV11("world", 1L, 0, 1L, 0, new byte[]{1}, new int[0])), cfg.clusterSecret));
            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.wrapPeerFrame(GoldLeafShardPeerTransport.encodeSeamScheduledTick(
                new GoldLeafShardPeerTransport.SeamScheduledTick("world", true, 1, 64, 1, 10L, 0, "minecraft:stone")), cfg.clusterSecret));
            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.wrapPeerFrame(GoldLeafShardPeerTransport.encodeCombatArbitration(
                new GoldLeafShardPeerTransport.CombatArbitration("world", UUID.randomUUID(), UUID.randomUUID(), 4.0f, "generic", false, true)), cfg.clusterSecret));
            engine.onInboundFrame("shard-b", GoldLeafShardPeerTransport.wrapPeerFrame(GoldLeafShardPeerTransport.encodePlayerHandoff(
                new GoldLeafShardPeerTransport.PlayerHandoff("world", UUID.randomUUID(), "shard-b", "shard-a", 1, 2)), cfg.clusterSecret));
            assertEquals(5L, received.get());

            // Playerdata backup local + fetch with no peer response
            final UUID pid = UUID.randomUUID();
            engine.replicatePlayerDataBackup(pid, new byte[]{7, 8, 9});
            assertNotNull(engine.getLocalPlayerDataBackup(pid));
            assertEquals(1, engine.healPlayerDataReplicas());

            // Pre-warm lease transfer + expiry sweep
            final var status = engine.startPreWarmLeaseTransfer("world", 0, 0, "shard-b", null);
            assertNotNull(status);
            clock.addAndGet(60_000L);
            engine.sweepExpiredLeaseTransfers();

            // Failback & rebalancing & crowd offload calls
            engine.evaluateStaticTerritoryFailback(null);
            engine.evaluateLoadRebalancing(null);
            engine.evaluateAllLocalLocaleMigrations(null);
            engine.evaluateCrashFailoverTakeovers();
            assertNull(engine.evaluateCrowdOffloadForSection("world", 0, 0, 1, 5.0));

            engine.close();
            assertEquals(0, engine.healPlayerDataReplicas());
            engine.onInboundFrame("shard-b", unknownFrame);
        }
    }

    @Test
    void membershipSyncLwwAntiReplayAndLoadRebalancingGuards() throws Exception {
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-a";
        cfg.localeGroup = "us-east";
        cfg.serverGroup = "survival";
        cfg.clusterSecret = "sec-456";
        cfg.peers = Map.of("shard-b", "127.0.0.1:25666", "shard-c", "127.0.0.1:25667");
        cfg.placement.rebalanceEnabled = true;
        cfg.placement.rebalanceMsptDelta = 10.0D;
        cfg.placement.rebalanceHoldSec = 5;
        cfg.placement.rebalanceCooldownSec = 30;

        final List<byte[]> outbound = new CopyOnWriteArrayList<>();
        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
        try (GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
                 "shard-a", java.util.Set.of("shard-b", "shard-c"), (target, frame) -> outbound.add(frame));
             GoldLeafShardEngine engine = new GoldLeafShardEngine(
                 cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get)) {

            final long now = clock.get();
            // 1. Clock-skew rejection
            assertFalse(engine.handleInboundClusterMembershipSync(
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-1", 1L, 1L, 0, now - 600_000L, List.of(), List.of(), List.of()
                )
            ));

            // 2. Valid sync epoch 2, seq 1 with active shard-b & proxy-1
            final var shardBActive = new GoldLeafShardPeerTransport.ShardMemberRecord(
                "shard-b", "us-east", "127.0.0.1", 25566, "127.0.0.1", 25666,
                1000, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, now
            );
            final var proxy1Active = new GoldLeafShardPeerTransport.ProxyMemberRecord(
                "proxy-1", "us-east", "127.0.0.1", 25677, "127.0.0.1", 25577,
                0, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, now
            );
            assertTrue(engine.handleInboundClusterMembershipSync(
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-1", 2L, 1L, 0, now, List.of(shardBActive), List.of(proxy1Active), List.of()
                )
            ));
            assertTrue(engine.knownShardMembers().containsKey("shard-b"));
            assertTrue(engine.knownProxyMembers().containsKey("proxy-1"));

            // 3. Replayed frameSeq <= 1 rejected
            assertFalse(engine.handleInboundClusterMembershipSync(
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-1", 2L, 1L, 0, now, List.of(shardBActive), List.of(proxy1Active), List.of()
                )
            ));

            // 4. Stale membershipEpoch < 2 rejected (even with newer frameSeq)
            assertFalse(engine.handleInboundClusterMembershipSync(
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-1", 1L, 2L, 0, now, List.of(shardBActive), List.of(proxy1Active), List.of()
                )
            ));

            // 5. Higher-epoch LWW merge + suspect transition
            final var shardBSuspect = new GoldLeafShardPeerTransport.ShardMemberRecord(
                "shard-b", "us-east", "127.0.0.1", 25566, "127.0.0.1", 25666,
                1000, GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT, now + 10L
            );
            final var shardCActive = new GoldLeafShardPeerTransport.ShardMemberRecord(
                "shard-c", "eu-west", "127.0.0.1", 25567, "127.0.0.1", 25667,
                1000, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, now + 10L
            );
            assertTrue(engine.handleInboundClusterMembershipSync(
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-1", 3L, 3L, 0, now, List.of(shardBSuspect, shardCActive), List.of(proxy1Active), List.of()
                )
            ));
            assertEquals(GoldLeafShardPeerTransport.MEMBER_STATE_SUSPECT, engine.knownShardMembers().get("shard-b").state());
            assertEquals(GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, engine.knownShardMembers().get("shard-c").state());

            // 6. Placement candidates include local + healthy peer, excluding suspect shard-b
            final var hbC = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "shard-c", "eu-west", "127.0.0.1", 25567, "127.0.0.1", 25667,
                3L, 1L, 5_000, 7_000, 1, 0, 80_000L, 1_000, 100, 40_000, 0, now, "survival"
            );
            engine.onInboundFrame("shard-c", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hbC, cfg.clusterSecret));
            engine.broadcastHeartbeat(35_000, 42_000, 20, 40_000L);
            final var candidates = engine.collectHealthyPlacementCandidates();
            assertTrue(candidates.stream().anyMatch(c -> "shard-a".equals(c.shardId())));
            assertTrue(candidates.stream().anyMatch(c -> "shard-c".equals(c.shardId())));
            assertFalse(candidates.stream().anyMatch(c -> "shard-b".equals(c.shardId())));

            // 7. Rebalancing guards: non-finite / negative rejected, hold window enforced, then transfer starts
            assertNull(engine.evaluateLoadRebalancing(Double.NaN, 10, null));
            assertNull(engine.evaluateLoadRebalancing(-1.0D, 10, null));
            engine.ensureAndRenewLocalLeases(List.of(
                new GoldLeafShardLeaseTable.SectionKey("world", 4, 4),
                new GoldLeafShardLeaseTable.SectionKey("world", 5, 4)
            ));
            // First call starts hold window -> null
            assertNull(engine.evaluateLoadRebalancing(35.0D, 20, null));
            // Advance past 5s hold window with fresh heartbeat -> initiates 0x20 rebalance transfer
            clock.addAndGet(6_000L);
            final var hbC2 = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "shard-c", "eu-west", "127.0.0.1", 25567, "127.0.0.1", 25667,
                3L, 2L, 5_000, 7_000, 1, 0, 80_000L, 1_000, 100, 40_000, 0, clock.get(), "survival"
            );
            engine.onInboundFrame("shard-c", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hbC2, cfg.clusterSecret));
            final UUID transferId = engine.evaluateLoadRebalancing(35.0D, 20, null);
            assertNotNull(transferId);

            // 8. Locale presence recording, removal & migration guard
            final UUID pid = UUID.randomUUID();
            engine.recordPlayerLocalePresence("world", 5, 4, pid, "eu-west");
            engine.removePlayerLocalePresence("world", 5, 4, pid);
            final var localeDecision = engine.evaluateLocaleLeaseMigration("world", 5, 4, null);
            assertNotNull(localeDecision);
        }
    }
}
