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
}
