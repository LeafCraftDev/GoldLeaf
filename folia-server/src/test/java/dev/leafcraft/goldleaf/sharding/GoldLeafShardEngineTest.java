package dev.leafcraft.goldleaf.sharding;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import dev.leafcraft.goldleaf.scheduler.TieredChunkReadRouter;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import io.papermc.paper.threadedregions.spi.RegionShardArbitrator;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafShardEngineTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void cleanupSpis() {
        ShardingBootstrapRegistrar.shutdown();
        RegionShardFence.resetDefault();
        RegionMigrationHook.resetDefault();
        DirtyVoxelHaloSink.resetDefault();
        RegionShardArbitrator.resetDefault();
    }

    private static RawChunkFrameSnapshot dummyFrame(final int dataVersion) {
        final byte[] raw = new byte[128];
        raw[0] = 0x22;
        raw[127] = 0x5A;
        return new RawChunkFrameSnapshot(raw, dataVersion, -4, 24, 128, new int[]{0, 1, 7});
    }

    private static GoldLeafConfig.Sharding shardingConfig(final String nodeId) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.leaseTtlMs = 10_000L;
        cfg.handoffCooldownMs = 1_500L;
        return cfg;
    }

    @Test
    void twoNodeNativeMeshFencesLeasesStreamsHaloForwardsTicksAndArbitratesHandoff() {
        final AtomicLong clock = new AtomicLong(1_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();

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

        final LcaResidencyManager residencyA = new LcaResidencyManager(64);
        final LcaResidencyManager residencyB = new LcaResidencyManager(64);

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a"),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                residencyA,
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b"),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                residencyB,
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);

            final List<GoldLeafShardPeerTransport.HaloVoxelBatch> receivedHalo = new ArrayList<>();
            final List<GoldLeafShardPeerTransport.SeamScheduledTick> receivedTicks = new ArrayList<>();
            final List<GoldLeafShardPeerTransport.CombatArbitration> receivedCombat = new ArrayList<>();
            final List<GoldLeafShardPeerTransport.PlayerHandoff> receivedHandoffs = new ArrayList<>();
            nodeB.setHaloBatchListener(receivedHalo::add);
            nodeB.setSeamTickListener(receivedTicks::add);
            nodeB.setCombatListener(receivedCombat::add);
            nodeB.setHandoffListener(receivedHandoffs::add);

            // 1. Lease acquisition on node-b broadcasts 0x13 to node-a, fencing section (1, 0)
            final var leaseB = nodeB.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 1, 0);
            assertNotNull(leaseB);
            assertTrue(nodeA.leaseTable().isRemoteLeasedSection(null, 1, 0));
            assertEquals("node-b", nodeA.leaseTable().resolveRemoteShardId(null, 1, 0));
            assertTrue(nodeA.leaseTable().isMergeFenced(null, 0, 0, 1, 0));
            assertFalse(nodeA.leaseTable().isMergeFenced(null, 0, 0, -1, 0));

            // Stale epoch announcement must be rejected (S-004)
            assertFalse(nodeA.leaseTable().applyRemoteLease(
                new RegionShardFence.RegionLeaseRecord(
                    LcaResidencyManager.DEFAULT_WORLD_ID, 1, 0, "rogue-node", 0L, 0L
                )
            ));
            assertEquals("node-b", nodeA.leaseTable().resolveRemoteShardId(null, 1, 0));

            // 2. DirtyVoxelHaloSink flush streams 0x10 batch strictly to active region subscribers
            assertTrue(nodeB.subscribeToRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "node-a", 10_000L));
            nodeA.flushRegionHalo(
                null,
                77L,
                new long[]{CoordinateUtils.getChunkKey(15, 0)},
                new int[]{4},
                new int[]{DirtyVoxelHaloSink.packDirtyVoxel(123, 99)},
                1
            );
            assertEquals(1, receivedHalo.size());
            assertEquals(77L, receivedHalo.get(0).regionId());
            assertEquals(1, receivedHalo.get(0).count());

            // 3. Layer 1 LevelTicks.schedule forwards cross-seam tick targeting section (1, 0)
            RegionShardFence.register(nodeA.leaseTable());
            RegionShardArbitrator.register(nodeA);
            final LevelTicks<String> levelTicks = new LevelTicks<>(chunkKey -> true, null, true);
            // Block X=256 -> chunk X=16 -> section X=1 (remotely leased to node-b)
            levelTicks.schedule(new ScheduledTick<>("minecraft:redstone_wire", new BlockPos(256, 64, 0), 100L, TickPriority.NORMAL, 1L));
            assertEquals(1, receivedTicks.size());
            assertEquals(256, receivedTicks.get(0).x());
            assertEquals(64, receivedTicks.get(0).y());
            assertEquals(100L, receivedTicks.get(0).triggerTick());

            // 4. Single-owner container lock denies remote-leased section and allows local section
            final UUID playerId = UUID.randomUUID();
            assertFalse(nodeA.allowContainerOpen(null, playerId, new BlockPos(260, 64, 0)));
            assertTrue(nodeA.allowContainerOpen(null, playerId, new BlockPos(16, 64, 0)));

            // 5. Player handoff emits 0x14 once per cooldown, locking containers & deferring local damage
            nodeA.onProxyPlayerSwitchRequest(null, playerId, "node-b", 16, 0);
            nodeA.onProxyPlayerSwitchRequest(null, playerId, "node-b", 16, 0); // deduplicated during cooldown
            assertEquals(1, receivedHandoffs.size());
            assertEquals(playerId, receivedHandoffs.get(0).playerId());
            assertTrue(nodeA.isPlayerInHandoff(playerId));
            assertFalse(nodeA.allowContainerOpen(null, playerId, new BlockPos(16, 64, 0)));
            assertFalse(nodeA.allowDamage(null, playerId, UUID.randomUUID(), 6.0f, "player"));
            assertEquals(1, receivedCombat.size());
            assertEquals(6.0f, receivedCombat.get(0).damage());

            // After handoff cooldown expires, local container open & damage resume
            clock.addAndGet(2_000L);
            assertFalse(nodeA.isPlayerInHandoff(playerId));
            assertTrue(nodeA.allowContainerOpen(null, playerId, new BlockPos(16, 64, 0)));
            assertTrue(nodeA.allowDamage(null, playerId, null, 4.0f, "fall"));

            // 6. Malformed LSHD frame fails closed (S-004)
            nodeA.onInboundFrame("node-b", new byte[]{0x00, 0x01, 0x02});
            assertEquals(1L, nodeA.malformedFramesRejected());
        }
    }

    @Test
    void multiWorldTier4RpcServesNetherSnapshotAcrossNativeShardEngines() throws Exception {
        final String netherWorld = "minecraft:the_nether";
        final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "goldleaf-shard-test-io");
            t.setDaemon(true);
            return t;
        });

        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b"),
            (target, bytes) -> ioExecutor.execute(() -> nodeBRef.get().onInboundFrame("node-a", bytes))
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a"),
            (target, bytes) -> ioExecutor.execute(() -> nodeARef.get().onInboundFrame("node-b", bytes))
        );

        final LcaResidencyManager residencyA = new LcaResidencyManager(64);
        final LcaResidencyManager residencyB = new LcaResidencyManager(64);
        final RawChunkFrameSnapshot netherChunk = dummyFrame(4321);
        // Chunk (16, 0) -> section (1, 0) in minecraft:the_nether on node-b
        residencyB.installBaseFrame(netherWorld, 16, 0, netherChunk);

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a"),
                new GoldLeafShardLeaseTable("node-a"),
                transportA,
                residencyA,
                System::currentTimeMillis
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b"),
                new GoldLeafShardLeaseTable("node-b"),
                transportB,
                residencyB,
                System::currentTimeMillis
            );
            LshdRemoteShardRpcClient rpcClientA = new LshdRemoteShardRpcClient(nodeA, nodeA::sendPeerFrame, 1_000L, 16)
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            nodeA.attachRpcClient(rpcClientA);

            // Claim section (1, 0) in minecraft:the_nether on node-b (synced asynchronously via ioExecutor)
            final var lease = nodeB.claimLocalSectionLease(netherWorld, 1, 0);
            assertNotNull(lease);
            nodeA.leaseTable().applyRemoteLease(lease);

            final TieredChunkReadRouter routerA = new TieredChunkReadRouter(
                residencyA.cacheForWorld(LcaResidencyManager.DEFAULT_WORLD_ID),
                residencyA::cacheForWorld,
                null,
                null,
                rpcClientA
            );

            final TieredChunkReadRouter.RoutedReadResult<Integer> res = routerA.probeChunk(
                netherWorld,
                CoordinateUtils.getChunkKey(16, 0),
                16,
                0,
                s -> 0,
                snap -> -1,
                RawChunkFrameSnapshot::dataVersion,
                () -> -2,
                ioExecutor,
                null,
                null,
                false
            ).get(2, TimeUnit.SECONDS);

            assertEquals(TieredChunkReadRouter.ReadTier.TIER_4_REMOTE_SHARD, res.tier());
            assertEquals(4321, res.value());
            assertEquals(1L, nodeB.tier4ProbesServed());
        } finally {
            ioExecutor.shutdownNow();
        }
    }

    @Test
    void liveUdpPeerTransportExchangesLeaseSyncAndClosesCleanly() throws Exception {
        final CountDownLatch receivedLatch = new CountDownLatch(1);
        final AtomicReference<GoldLeafShardPeerTransport.LeaseSync> decodedRef = new AtomicReference<>();

        try (
            GoldLeafShardPeerTransport serverTransport = GoldLeafShardPeerTransport.openUdp(
                "udp-node-b",
                "127.0.0.1",
                0,
                Map.of(),
                (from, bytes) -> {
                    try {
                        decodedRef.set(GoldLeafShardPeerTransport.decodeLeaseSync(bytes));
                        receivedLatch.countDown();
                    } catch (final Exception ignored) {
                    }
                }
            )
        ) {
            final int portB = serverTransport.boundPort();
            assertTrue(portB > 0);
            try (
                GoldLeafShardPeerTransport clientTransport = GoldLeafShardPeerTransport.openUdp(
                    "udp-node-a",
                    "127.0.0.1",
                    0,
                    Map.of("udp-node-b", "127.0.0.1:" + portB),
                    (from, bytes) -> {
                    }
                )
            ) {
                final var lease = new RegionShardFence.RegionLeaseRecord(
                    "minecraft:overworld", 2, -3, "udp-node-a", 7L, 0L
                );
                assertTrue(clientTransport.sendFrame("udp-node-b", GoldLeafShardPeerTransport.encodeLeaseSync(lease)));
                assertTrue(receivedLatch.await(2, TimeUnit.SECONDS), "UDP peer should receive 0x13 lease sync");
                assertNotNull(decodedRef.get());
                assertEquals(lease, decodedRef.get().lease());
            }
        }
    }

    @Test
    void shardingBootstrapRegistrarWiresAndResetsLayer1SpisCleanly() {
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "boot-node-0";
        cfg.sharding.bindPort = 0;

        ShardingBootstrapRegistrar.register(cfg);
        final GoldLeafShardEngine active = ShardingBootstrapRegistrar.getActiveEngine();
        assertNotNull(active);
        assertSame(active.leaseTable(), RegionShardFence.get());
        assertSame(active, RegionMigrationHook.get());
        assertSame(active, DirtyVoxelHaloSink.get());
        assertSame(active, RegionShardArbitrator.get());

        ShardingBootstrapRegistrar.shutdown();
        assertNull(ShardingBootstrapRegistrar.getActiveEngine());
        assertNull(RegionShardFence.get());
        assertNull(RegionMigrationHook.get());
        assertNull(DirtyVoxelHaloSink.get());
        assertNull(RegionShardArbitrator.get());
    }

    @Test
    void inboundPlayerHandoffBufferedForLocalShardWithTtlAndSingleConsume() {
        final AtomicLong clock = new AtomicLong(10_000L);
        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a", clock::get);
        final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
            }
        );
        try (
            GoldLeafShardEngine engine = new GoldLeafShardEngine(
                shardingConfig("shard-a"),
                leaseTable,
                transport,
                new LcaResidencyManager(64),
                clock::get
            )
        ) {
            final UUID playerId = UUID.randomUUID();
            final UUID otherPlayerId = UUID.randomUUID();

            // Handoff addressed to another shard must be ignored by shard-a
            engine.onInboundFrame(
                "shard-b",
                GoldLeafShardPeerTransport.encodePlayerHandoff(
                    new GoldLeafShardPeerTransport.PlayerHandoff("minecraft:overworld", otherPlayerId, "shard-b", "shard-c", 5, 6)
                )
            );
            assertNull(engine.consumePendingPlayerHandoff(otherPlayerId));

            // Handoff addressed to shard-a is stored and consumed once
            engine.onInboundFrame(
                "shard-b",
                GoldLeafShardPeerTransport.encodePlayerHandoff(
                    new GoldLeafShardPeerTransport.PlayerHandoff("minecraft:overworld", playerId, "shard-b", "shard-a", 33, -4)
                )
            );
            assertTrue(engine.hasPendingCrossShardHandoff(playerId), "Unexpired 0x14 handoff must be visible non-destructively");
            assertFalse(engine.hasPendingCrossShardHandoff(otherPlayerId));
            final var consumed = engine.consumePendingPlayerHandoff(playerId);
            assertNotNull(consumed);
            assertEquals("minecraft:overworld", consumed.worldId());
            assertEquals(33, consumed.targetChunkX());
            assertEquals(-4, consumed.targetChunkZ());
            assertFalse(engine.hasPendingCrossShardHandoff(playerId), "Consumed handoff must no longer report pending");
            assertNull(engine.consumePendingPlayerHandoff(playerId), "Pending handoff must be consumed atomically");

            // Expired handoff must return null and report false non-destructively
            engine.onInboundFrame(
                "shard-b",
                GoldLeafShardPeerTransport.encodePlayerHandoff(
                    new GoldLeafShardPeerTransport.PlayerHandoff("minecraft:overworld", playerId, "shard-b", "shard-a", 12, 8)
                )
            );
            assertTrue(engine.hasPendingCrossShardHandoff(playerId));
            clock.addAndGet(30_000L);
            assertFalse(engine.hasPendingCrossShardHandoff(playerId), "Expired handoff must report false non-destructively");
            assertNull(engine.consumePendingPlayerHandoff(playerId), "Expired pending handoff must not be returned");
        }
    }

    @Test
    void subscriberScopedPackedUpdatesRouteStrictlyToActiveSubscribersAndExpire() {
        final AtomicLong clock = new AtomicLong(5_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final List<String> sentTargets = new ArrayList<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b", "node-c", "quicksilver"),
            (target, bytes) -> {
                sentTargets.add(target);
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
                shardingConfig("node-a"),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b"),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(64),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);

            final List<GoldLeafShardPeerTransport.HaloVoxelBatch> receivedB = new ArrayList<>();
            nodeB.setHaloBatchListener(receivedB::add);

            final long[] chunkKeys = new long[]{CoordinateUtils.getChunkKey(15, 0)};
            final int[] sectionYs = new int[]{4};
            final int[] packedCells = new int[]{DirtyVoxelHaloSink.packDirtyVoxel(12, 42)};

            // Without any 0x18 subscriber, zero 0x10 frames are sent (including zero to quicksilver)
            nodeA.flushRegionHalo(null, 1L, chunkKeys, sectionYs, packedCells, 1);
            assertTrue(sentTargets.isEmpty(), "No 0x10 frames should be sent when there are no subscribers");
            assertEquals(1L, nodeA.haloBatchesDroppedNoSubscribers());

            // node-b subscribes to region (0, 0) with 5_000 ms TTL
            assertTrue(nodeB.subscribeToRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "node-a", 5_000L));
            assertEquals(Set.of("node-b"), nodeA.activeSubscribersForRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0));

            nodeA.flushRegionHalo(null, 2L, chunkKeys, sectionYs, packedCells, 1);
            assertEquals(List.of("node-b"), sentTargets, "Only subscribed node-b should receive 0x10 (never node-c or quicksilver)");
            assertEquals(1, receivedB.size());

            // Advance clock past TTL -> subscription expires cleanly (S-002)
            sentTargets.clear();
            clock.addAndGet(5_500L);
            nodeA.flushRegionHalo(null, 3L, chunkKeys, sectionYs, packedCells, 1);
            assertTrue(sentTargets.isEmpty(), "Expired subscription must stop receiving 0x10 updates");
            assertEquals(1, receivedB.size());

            // Re-subscribe then explicitly unsubscribe -> stops immediately
            assertTrue(nodeB.subscribeToRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "node-a", 10_000L));
            assertTrue(nodeB.unsubscribeFromRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0));
            assertTrue(nodeA.activeSubscribersForRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0).isEmpty());
            nodeA.flushRegionHalo(null, 4L, chunkKeys, sectionYs, packedCells, 1);
            assertTrue(sentTargets.isEmpty(), "Unsubscribed peer must not receive 0x10 updates");
        }
    }

    @Test
    void optimisticBlockActionForwardsIntentAndReconcilesAcceptAndRejectViaPackedUpdates() {
        final AtomicLong clock = new AtomicLong(20_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeCRef = new AtomicReference<>();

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
            Set.of("node-a", "node-c"),
            (target, bytes) -> {
                if ("node-a".equals(target) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", bytes);
                } else if ("node-c".equals(target) && nodeCRef.get() != null) {
                    nodeCRef.get().onInboundFrame("node-b", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportC = GoldLeafShardPeerTransport.createLoopback(
            "node-c",
            Set.of("node-b"),
            (target, bytes) -> {
                if ("node-b".equals(target) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-c", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                shardingConfig("node-a"),
                new GoldLeafShardLeaseTable("node-a", clock::get),
                transportA,
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                shardingConfig("node-b"),
                new GoldLeafShardLeaseTable("node-b", clock::get),
                transportB,
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine nodeC = new GoldLeafShardEngine(
                shardingConfig("node-c"),
                new GoldLeafShardLeaseTable("node-c", clock::get),
                transportC,
                new LcaResidencyManager(64),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            nodeCRef.set(nodeC);

            final List<GoldLeafShardPeerTransport.HaloVoxelBatch> reconcileA = new ArrayList<>();
            final List<GoldLeafShardPeerTransport.HaloVoxelBatch> reconcileC = new ArrayList<>();
            nodeA.setHaloBatchListener(reconcileA::add);
            nodeC.setHaloBatchListener(reconcileC::add);

            // node-b owns section (1, 0) (chunk X=16..31, block X=256..511 -> region (0, 0))
            assertNotNull(nodeB.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 1, 0));
            assertTrue(nodeC.subscribeToRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "node-b", 30_000L));

            // Authoritative executor on node-b: allow break at x=260 (-> state 0 air), reject at x=261 (-> rollback state 77)
            nodeB.setBlockActionExecutor(intent -> intent.x() == 260 ? 0 : 77);

            final UUID playerId = UUID.randomUUID();
            // Local-owned section (0, 0) returns false (no 0x17 sent)
            assertFalse(nodeA.onOptimisticBlockAction(null, playerId, new BlockPos(16, 64, 5), 1, false, "minecraft:stone"));
            assertEquals(0L, nodeA.blockActionIntentsForwarded());

            // 1. Accept path: optimistic break on node-a forwards 0x17 -> node-b emits 0x10 (state 0) to node-a & node-c
            assertTrue(nodeA.onOptimisticBlockAction(null, playerId, new BlockPos(260, 64, 5), 1, false, "minecraft:stone"));
            assertEquals(1L, nodeA.blockActionIntentsForwarded());
            assertEquals(1L, nodeB.blockActionIntentsExecuted());
            assertEquals(1, reconcileA.size());
            assertEquals(1, reconcileC.size());
            assertEquals(0, DirtyVoxelHaloSink.unpackRuntimeStateId(reconcileA.get(0).packedCells()[0]));
            assertEquals(0, DirtyVoxelHaloSink.unpackRuntimeStateId(reconcileC.get(0).packedCells()[0]));

            // 2. Reject/rollback path: protected block at x=261 -> node-b emits 0x10 rollback (state 77) to node-a & node-c
            assertTrue(nodeA.onOptimisticBlockAction(null, playerId, new BlockPos(261, 64, 5), 1, false, "minecraft:bedrock"));
            assertEquals(2L, nodeA.blockActionIntentsForwarded());
            assertEquals(2L, nodeB.blockActionIntentsExecuted());
            assertEquals(2, reconcileA.size());
            assertEquals(2, reconcileC.size());
            assertEquals(77, DirtyVoxelHaloSink.unpackRuntimeStateId(reconcileA.get(1).packedCells()[0]));
            assertEquals(77, DirtyVoxelHaloSink.unpackRuntimeStateId(reconcileC.get(1).packedCells()[0]));
        }
    }
}
