package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafWarmRebootTest {

    private static GoldLeafConfig.Sharding shardingConfig(final String nodeId, final String secret) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.clusterSecret = secret;
        cfg.clockSkewMaxMs = 5_000L;
        cfg.leaseTtlMs = 15_000L;
        cfg.handoffCooldownMs = 1_500L;
        cfg.placement.heartbeatIntervalMs = 2_000L;
        cfg.placement.heartbeatMissThreshold = 3;
        cfg.placement.leaseTransferPrewarmTimeoutMs = 1_000L;
        cfg.placement.leaseTransferQuiesceTimeoutMs = 500L;
        return cfg;
    }

    @Test
    void authenticated0x1DAnd0x20RoundTripAndFailClosedOnBadSecretOrCorruptBody() throws IOException {
        final var hb = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
            "node-a",
            "na-east",
            "10.0.0.1",
            25565,
            "10.0.0.1",
            25590,
            3L,
            1L,
            12_500,
            18_000,
            24,
            8,
            65_536L,
            1_000,
            100,
            40_000,
            GoldLeafShardPeerTransport.NODE_FLAG_DRAINING,
            100_000L
        );
        final byte[] encodedHb = GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hb, "cluster-key-1");
        assertEquals(
            GoldLeafShardPeerTransport.FRAME_SHARD_HEARTBEAT_LOAD,
            GoldLeafShardPeerTransport.peekFrameType(encodedHb)
        );
        final var decodedHb = GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(encodedHb, "cluster-key-1");
        assertEquals(hb, decodedHb);
        assertTrue(decodedHb.isDraining());

        assertThrows(
            IOException.class,
            () -> GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(encodedHb, "wrong-secret")
        );
        final byte[] unauthenticated = GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hb, "");
        assertThrows(
            IOException.class,
            () -> GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(unauthenticated, "cluster-key-1")
        );
        final byte[] corrupted = encodedHb.clone();
        corrupted[corrupted.length - 1] ^= 0x55;
        assertThrows(
            IOException.class,
            () -> GoldLeafShardPeerTransport.decodeShardHeartbeatLoad(corrupted, "cluster-key-1")
        );

        final var ctrl = new GoldLeafShardPeerTransport.LeaseTransferCtrl(
            UUID.randomUUID(),
            "minecraft:overworld",
            3,
            -2,
            "node-a",
            "node-b",
            7L,
            GoldLeafShardPeerTransport.TRANSFER_OP_QUIESCE_FLUSH_DONE,
            42L,
            2,
            "",
            100_000L
        );
        final byte[] encodedCtrl = GoldLeafShardPeerTransport.encodeLeaseTransferCtrl(ctrl, "cluster-key-1");
        assertEquals(ctrl, GoldLeafShardPeerTransport.decodeLeaseTransferCtrl(encodedCtrl, "cluster-key-1"));
        assertThrows(
            IOException.class,
            () -> GoldLeafShardPeerTransport.decodeLeaseTransferCtrl(encodedCtrl, "wrong-secret")
        );
    }

    @Test
    void antiReplayRejectsSkewedTimestampAndReplayedHeartbeatSeq() throws IOException {
        final AtomicLong clock = new AtomicLong(100_000L);
        final GoldLeafShardPeerTransport transport =
            GoldLeafShardPeerTransport.createLoopback("node-b", Set.of("node-a"), (t, b) -> {
            });
        try (GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
            shardingConfig("node-b", "sec"),
            new GoldLeafShardLeaseTable("node-b", clock::get),
            transport,
            new LcaResidencyManager(16),
            clock::get
        )) {
            final var valid = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "node-a", "global", "127.0.0.1", 25565, "127.0.0.1", 25590,
                0L, 5L, 8_000, 10_000, 10, 2, 10_000L, 1_000, 100, 40_000, 0, 100_000L
            );
            nodeB.onInboundFrame("node-a", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(valid, "sec"));
            assertEquals(1L, nodeB.heartbeatsReceived());

            // Replay with same frameSeq must be rejected fail-closed.
            nodeB.onInboundFrame("node-a", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(valid, "sec"));
            assertEquals(1L, nodeB.heartbeatsReceived());
            assertEquals(1L, nodeB.malformedFramesRejected());

            // Timestamp outside clockSkewMaxMs (5000 ms) must be rejected fail-closed.
            final var skewed = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                "node-a", "global", "127.0.0.1", 25565, "127.0.0.1", 25590,
                0L, 6L, 8_000, 10_000, 10, 2, 10_000L, 1_000, 100, 40_000, 0, 110_000L
            );
            nodeB.onInboundFrame("node-a", GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(skewed, "sec"));
            assertEquals(1L, nodeB.heartbeatsReceived());
            assertEquals(2L, nodeB.malformedFramesRejected());
        }
    }

    @Test
    void warmRebootDrainExecutesPreWarmAtomicCutoverTransfersLeasesAndPlayerState() {
        final AtomicLong clock = new AtomicLong(50_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final List<GoldLeafShardPeerTransport.PlayerHandoff> observedHandoffs = new ArrayList<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b"),
            (target, bytes) -> {
                if ("node-b".equals(target) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a"),
            (target, bytes) -> {
                if ("node-a".equals(target) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a", "warm-secret"),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(16),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b", "warm-secret"),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(16),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            nodeB.setHandoffListener(observedHandoffs::add);

            // node-b advertises healthy 0x1D heartbeat so node-a selects it automatically.
            nodeB.broadcastHeartbeat(10_000, 14_000, 5, 50_000L);
            assertNotNull(nodeA.getPeerHeartbeat("node-b"));

            // node-a owns section (2, -1) at epoch 1.
            final RegionShardFence.RegionLeaseRecord initial =
                nodeA.claimLocalSectionLease("minecraft:overworld", 2, -1);
            assertNotNull(initial);
            assertEquals(1L, initial.leaseEpoch());

            final UUID playerId = UUID.randomUUID();
            final byte[] playerNbt = "authoritative-player-nbt".getBytes(StandardCharsets.UTF_8);

            final GoldLeafShardEngine.WarmRebootDrainReport report = nodeA.drainShardForWarmReboot(
                null,
                (worldId, sx, sz) -> List.of(
                    new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(playerId, worldId, 34, -12, playerNbt)
                )
            );

            assertNull(report.failureReason());
            assertTrue(nodeA.isDraining());
            assertNotNull(nodeB.getPeerHeartbeat("node-a"));
            assertTrue(nodeB.getPeerHeartbeat("node-a").heartbeat().isDraining());
            assertEquals("node-b", report.targetShardId());
            assertEquals(1, report.totalOwnedLeases());
            assertEquals(1, report.transferredLeases());
            assertEquals(0, report.failedLeases());
            assertEquals(1, report.playersHandoffEmitted());
            assertEquals(1L, nodeA.leaseTransfersCompleted());

            // Lease flipped atomically to node-b at epoch 2 on both nodes.
            final RegionShardFence.RegionLeaseRecord leaseOnA =
                nodeA.leaseTable().getActiveLease("minecraft:overworld", 2, -1);
            final RegionShardFence.RegionLeaseRecord leaseOnB =
                nodeB.leaseTable().getActiveLease("minecraft:overworld", 2, -1);
            assertNotNull(leaseOnA);
            assertNotNull(leaseOnB);
            assertEquals("node-b", leaseOnA.ownerShardId());
            assertEquals("node-b", leaseOnB.ownerShardId());
            assertEquals(2L, leaseOnA.leaseEpoch());
            assertEquals(2L, leaseOnB.leaseEpoch());
            assertTrue(nodeA.leaseTable().listLocalLeases().isEmpty());

            // Player state snapshot and 0x14 handoff arrived on node-b.
            assertArrayEquals(playerNbt, nodeB.consumePendingPlayerState(playerId));
            assertEquals(1, observedHandoffs.size());
            assertEquals(playerId, observedHandoffs.get(0).playerId());
            assertEquals("node-b", observedHandoffs.get(0).targetShardId());
        }
    }

    @Test
    void quiesceTimeoutAbortsReplaysBufferedMutationsFifoAndCleansUpTargetSubscription() {
        final AtomicLong clock = new AtomicLong(50_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final AtomicBoolean dropQuiesceFlush = new AtomicBoolean(true);

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b"),
            (target, bytes) -> {
                if ("node-b".equals(target) && nodeBRef.get() != null) {
                    try {
                        if (dropQuiesceFlush.get()
                            && GoldLeafShardPeerTransport.peekFrameType(bytes)
                                == GoldLeafShardPeerTransport.FRAME_LEASE_TRANSFER_CTRL) {
                            final var ctrl = GoldLeafShardPeerTransport.decodeLeaseTransferCtrl(bytes, "sec");
                            if (ctrl.phaseOp() == GoldLeafShardPeerTransport.TRANSFER_OP_QUIESCE_FLUSH_DONE) {
                                return; // Simulate packet loss / stalled target during QUIESCE
                            }
                        }
                    } catch (final IOException ignored) {
                    }
                    nodeBRef.get().onInboundFrame("node-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a"),
            (target, bytes) -> {
                if ("node-a".equals(target) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a", "sec"),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(16),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b", "sec"),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(16),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            nodeA.claimLocalSectionLease("minecraft:overworld", 0, 0);

            final UUID transferId =
                nodeA.startPreWarmLeaseTransfer("minecraft:overworld", 0, 0, "node-b", null);
            assertNotNull(transferId);
            assertTrue(nodeA.isSectionQuiesced("minecraft:overworld", 0, 0));
            assertTrue(nodeB.isSubscribedToRegion("minecraft:overworld", 0, 0));

            // Buffer 256 mutations in FIFO order; 257th must fail closed (S-004).
            final List<Integer> replayedOrder = new ArrayList<>();
            for (int i = 0; i < GoldLeafShardEngine.MAX_QUIESCE_BUFFERED_MUTATIONS; i++) {
                final int idx = i;
                assertTrue(nodeA.bufferMutationIfQuiesced(
                    "minecraft:overworld", 0, 0, () -> replayedOrder.add(idx)
                ));
            }
            assertThrows(
                IllegalStateException.class,
                () -> nodeA.bufferMutationIfQuiesced("minecraft:overworld", 0, 0, () -> {
                })
            );
            assertTrue(replayedOrder.isEmpty());

            // Advance clock past quiesce timeout (500 ms) and sweep.
            clock.addAndGet(600L);
            assertEquals(1, nodeA.sweepExpiredLeaseTransfers());

            // Section unquiesced, all 256 mutations replayed in FIFO order, lease preserved at epoch 1.
            assertFalse(nodeA.isSectionQuiesced("minecraft:overworld", 0, 0));
            assertEquals(GoldLeafShardEngine.MAX_QUIESCE_BUFFERED_MUTATIONS, replayedOrder.size());
            assertEquals(0, replayedOrder.get(0));
            assertEquals(255, replayedOrder.get(255));
            assertEquals(1L, nodeA.leaseTransfersAborted());
            assertEquals(
                "node-a",
                nodeA.leaseTable().getActiveLease("minecraft:overworld", 0, 0).ownerShardId()
            );
            assertEquals(
                1L,
                nodeA.leaseTable().getActiveLease("minecraft:overworld", 0, 0).leaseEpoch()
            );
            // Target cleaned up temporary transfer subscription (S-002).
            assertFalse(nodeB.isSubscribedToRegion("minecraft:overworld", 0, 0));
        }
    }

    @Test
    void drainFailsClosedWhenOnlyPeerIsAlsoDraining() {
        final AtomicLong clock = new AtomicLong(50_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a", Set.of("node-b"), (t, b) -> {
                if ("node-b".equals(t) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", b);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b", Set.of("node-a"), (t, b) -> {
                if ("node-a".equals(t) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", b);
                }
            }
        );

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a", ""),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(16),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b", ""),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(16),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            nodeA.claimLocalSectionLease("minecraft:overworld", 1, 1);
            nodeB.setDraining(true);

            final GoldLeafShardEngine.WarmRebootDrainReport report = nodeA.drainShardForWarmReboot(null, null);
            assertNotNull(report.failureReason());
            assertEquals(0, report.transferredLeases());
            assertEquals(1, report.failedLeases());
            assertEquals("node-a", nodeA.leaseTable().getActiveLease("minecraft:overworld", 1, 1).ownerShardId());
        }
    }

    @Test
    void staticTerritoryFailbackReturnsLeaseHomeWhenPrimaryRecovers() {
        final AtomicLong clock = new AtomicLong(60_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a", Set.of("node-b"), (t, b) -> {
                if ("node-b".equals(t) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", b);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b", Set.of("node-a"), (t, b) -> {
                if ("node-a".equals(t) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", b);
                }
            }
        );

        final GoldLeafConfig.Sharding cfgA = shardingConfig("node-a", "sec");
        final GoldLeafConfig.Sharding.Placement.StaticTerritory bHome =
            new GoldLeafConfig.Sharding.Placement.StaticTerritory();
        bHome.world = "minecraft:overworld";
        bHome.minRegionX = 1;
        bHome.maxRegionX = 2;
        bHome.minRegionZ = -1;
        bHome.maxRegionZ = 1;
        bHome.primaryShard = "node-b";
        cfgA.placement.staticTerritories = List.of(bHome);

        final GoldLeafConfig.Sharding cfgB = shardingConfig("node-b", "sec");
        cfgB.placement.staticTerritories = List.of(bHome);

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                cfgA,
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(16),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                cfgB,
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(16),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            // Simulate node-a holding node-b's static-territory section (2, 0) -> region (1, 0) after failover.
            nodeA.claimLocalSectionLease("minecraft:overworld", 2, 0);
            assertEquals(0, nodeA.evaluateStaticTerritoryFailback(null), "No fail-back before node-b heartbeats");

            // node-b recovers and broadcasts a healthy 0x1D heartbeat.
            nodeB.broadcastHeartbeat(0, 0, 0, 0L);
            assertEquals(1, nodeA.evaluateStaticTerritoryFailback(null), "Should fail back static territory to recovered node-b");
            assertEquals("node-b", nodeA.leaseTable().getActiveLease("minecraft:overworld", 2, 0).ownerShardId());
            assertEquals("node-b", nodeB.leaseTable().getActiveLease("minecraft:overworld", 2, 0).ownerShardId());
            assertEquals(2L, nodeB.leaseTable().getActiveLease("minecraft:overworld", 2, 0).leaseEpoch());
        }
    }

    @Test
    void periodicFailoverCheckpointOverwritesAndRestoresWithoutPendingHandoff() {
        final AtomicLong clock = new AtomicLong(70_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a", Set.of("node-b"), (t, b) -> {
                if ("node-b".equals(t) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", b);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b", Set.of("node-a"), (t, b) -> {
                if ("node-a".equals(t) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", b);
                }
            }
        );

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a", "sec"),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(16),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b", "sec"),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(16),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            final UUID playerId = UUID.randomUUID();
            final byte[] checkpoint1 = "pos-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            final byte[] checkpoint2 = "pos-v2-latest".getBytes(java.nio.charset.StandardCharsets.UTF_8);

            // Simulate two periodic 0x15 checkpoints before node-a crashes (no 0x14 handoff sent).
            nodeA.onPlayerStateSnapshotReady(null, playerId, "node-b", checkpoint1);
            clock.addAndGet(3_000L);
            nodeA.onPlayerStateSnapshotReady(null, playerId, "node-b", checkpoint2);

            assertNull(nodeB.consumePendingPlayerHandoff(playerId), "No 0x14 handoff expected on hard crash");
            final byte[] restored = nodeB.consumePendingPlayerState(playerId);
            assertNotNull(restored, "Latest 0x15 failover checkpoint must be available on backup shard");
            assertArrayEquals(checkpoint2, restored, "Backup shard must retain latest checkpoint payload");
        }
    }

    @Test
    void loadRebalancingEnforcesHoldCooldownCombatGuardsAndExecutesCutover() {
        final AtomicLong clock = new AtomicLong(90_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a", Set.of("node-b"), (t, b) -> {
                if ("node-b".equals(t) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", b);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b", Set.of("node-a"), (t, b) -> {
                if ("node-a".equals(t) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", b);
                }
            }
        );

        final GoldLeafConfig.Sharding cfgA = shardingConfig("node-a", "sec");
        cfgA.leaseTtlMs = 60_000L;
        cfgA.placement.rebalanceEnabled = true;
        cfgA.placement.rebalanceMsptDelta = 12.0D;
        cfgA.placement.rebalanceHoldSec = 10;
        cfgA.placement.rebalanceCooldownSec = 60;
        cfgA.placement.seamPerimeterWeight = 1.5D;
        cfgA.placement.localeMigrationCombatFreezeMs = 10_000L;

        final GoldLeafConfig.Sharding cfgB = shardingConfig("node-b", "sec");
        cfgB.leaseTtlMs = 60_000L;
        cfgB.placement.rebalanceEnabled = true;

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                cfgA,
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(16),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                cfgB,
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(16),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);

            // node-a owns (0, 0) and (1, 0); node-b is idle with 0 leases and 4.0ms MSPT.
            nodeA.claimLocalSectionLease("minecraft:overworld", 0, 0);
            nodeA.claimLocalSectionLease("minecraft:overworld", 1, 0);
            nodeB.broadcastHeartbeat(4_000, 5_000, 0, 10_000L);

            // First evaluation starts the 10s hold window -> must NOT migrate yet.
            assertNull(nodeA.evaluateLoadRebalancing(30.0D, 10, null), "Must wait for rebalance-hold-sec");

            // Advance 5s (< 10s hold) -> still blocked.
            clock.addAndGet(5_000L);
            nodeB.broadcastHeartbeat(4_000, 5_000, 0, 10_000L);
            assertNull(nodeA.evaluateLoadRebalancing(30.0D, 10, null), "Still within hold window");

            // Record 0x12 combat on both sections right before hold completes -> combat freeze defers migration.
            nodeA.recordSectionCombatActivity("minecraft:overworld", 0, 0);
            nodeA.recordSectionCombatActivity("minecraft:overworld", 1, 0);
            clock.addAndGet(6_000L);
            nodeB.broadcastHeartbeat(4_000, 5_000, 0, 10_000L);
            assertNull(nodeA.evaluateLoadRebalancing(30.0D, 10, null), "0x12 combat freeze must defer rebalancing");

            // Advance past 10s combat freeze -> 0x20 Pre-Warm Atomic Cutover executes cleanly!
            clock.addAndGet(11_000L);
            nodeB.broadcastHeartbeat(4_000, 5_000, 0, 10_000L);
            final UUID transferId = nodeA.evaluateLoadRebalancing(30.0D, 10, null);
            assertNotNull(transferId, "Sustained imbalance after hold & combat freeze must initiate 0x20 cutover");
            assertEquals(1L, nodeA.loadRebalancesInitiated());
            assertEquals(1, nodeB.leaseTable().listLocalLeases().size(), "node-b must now own 1 rebalanced section");
            assertEquals(2L, nodeB.leaseTable().listLocalLeases().get(0).leaseEpoch(), "Epoch must bump to 2");

            // Immediately re-evaluating resets hold window -> must not oscillate.
            assertNull(nodeA.evaluateLoadRebalancing(30.0D, 10, null), "Immediate re-eval must wait for fresh hold window");
        }
    }
}
