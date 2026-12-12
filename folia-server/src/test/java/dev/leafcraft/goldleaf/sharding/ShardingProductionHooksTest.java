package dev.leafcraft.goldleaf.sharding;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.FileSystemColdRegionBlobStore;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.ShardedColdStorageCoordinator;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link ShardingProductionHooks} verifying all 7 production sharding hook paths:
 * {@code 0x10} chunk-grouped halo dispatch, {@code 0x11} scheduled ticks, {@code 0x12} combat
 * arbitration, {@code 0x17} async block execution + reconcile, {@code 0x19}/{@code 0x1A} peer
 * {@code .lca} delta hydration, {@code 0x15} ARQ retry timer, and {@code 0x18} subscription
 * heartbeat renewal ({@code goldleaf-ADR-001} Stage 4, {@code goldleaf-ADR-034}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 */
class ShardingProductionHooksTest {

    private static GoldLeafConfig.Sharding shardingConfig(final String nodeId) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.leaseTtlMs = 30_000L;
        cfg.forwardCrossSeamTicks = true;
        cfg.arbitrateCrossSeamCombat = true;
        return cfg;
    }

    private static byte peekTypeUnchecked(final byte[] bytes) {
        try {
            return GoldLeafShardPeerTransport.peekFrameType(bytes);
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static CompoundTag minimalChunkTag(final int chunkX, final int chunkZ, final int marker) {
        final CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", 4189);
        tag.putInt("xPos", chunkX);
        tag.putInt("zPos", chunkZ);
        tag.putInt("yPos", -4);
        tag.putString("Status", "minecraft:full");
        tag.putInt("GoldLeafMarker", marker);
        return tag;
    }

    @Test
    void hooksDispatchHaloTicksCombatAndAsyncBlockReconcile() throws Exception {
        final AtomicLong clock = new AtomicLong(10_000L);
        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b"),
            (target, bytes) -> {
                if ("node-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("node-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a"),
            (target, bytes) -> {
                if ("node-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("node-b", bytes);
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
            refA.set(nodeA);
            refB.set(nodeB);

            final List<String> haloChunksA = new CopyOnWriteArrayList<>();
            final List<Integer> haloStatesA = new CopyOnWriteArrayList<>();
            final List<GoldLeafShardPeerTransport.SeamScheduledTick> seamTicksB = new CopyOnWriteArrayList<>();
            final List<GoldLeafShardPeerTransport.CombatArbitration> combatIntentsB = new CopyOnWriteArrayList<>();

            try (
                ShardingProductionHooks hooksA = ShardingProductionHooks.attachForTesting(
                    nodeA,
                    null,
                    (worldId, cat) -> null,
                    (worldId, cx, cz, sectionYs, packedCells, count) -> {
                        haloChunksA.add(cx + "," + cz + ":" + count);
                        for (int i = 0; i < count; i++) {
                            haloStatesA.add(DirtyVoxelHaloSink.unpackRuntimeStateId(packedCells[i]));
                        }
                    },
                    null,
                    null,
                    null,
                    0L,
                    0L,
                    50L,
                    200L
                );
                ShardingProductionHooks hooksB = ShardingProductionHooks.attachForTesting(
                    nodeB,
                    null,
                    (worldId, cat) -> null,
                    null,
                    (fromShardId, intent) -> {
                        // Simulate async region-thread execution emitting reconcile 0x10 back to node-a
                        final int stateId = intent.isPlace() ? 42 : 0;
                        nodeB.emitAuthoritativeBlockReconcile(intent, fromShardId, stateId);
                    },
                    seamTicksB::add,
                    combatIntentsB::add,
                    0L,
                    0L,
                    50L,
                    200L
                )
            ) {
                // node-b owns section (1, 0) -> chunks 16..31, blocks 256..511
                assertNotNull(nodeB.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 1, 0));

                // 1. 0x17 async block action -> node-b executes and reconciles 0x10 back to node-a
                final UUID playerId = UUID.randomUUID();
                assertTrue(nodeA.onOptimisticBlockAction(null, playerId, new BlockPos(260, 64, 5), 1, true, "minecraft:stone"));
                assertEquals(1L, hooksB.blockActionsDispatched());
                assertEquals(1L, hooksA.haloChunkBatchesDispatched());
                assertEquals(List.of("16,0:1"), haloChunksA);
                assertEquals(List.of(42), haloStatesA);

                // 2. 0x10 multi-chunk halo batch is grouped per chunk
                final long ck0 = CoordinateUtils.getChunkKey(16, 0);
                final long ck1 = CoordinateUtils.getChunkKey(17, 0);
                nodeB.flushRegionHalo(
                    null,
                    1L,
                    new long[]{ck0, ck1, ck0},
                    new int[]{4, 4, 5},
                    new int[]{
                        DirtyVoxelHaloSink.packDirtyVoxel(1, 10),
                        DirtyVoxelHaloSink.packDirtyVoxel(2, 20),
                        DirtyVoxelHaloSink.packDirtyVoxel(3, 30)
                    },
                    3
                );
                assertEquals(3L, hooksA.haloChunkBatchesDispatched());
                assertTrue(haloChunksA.contains("16,0:2"));
                assertTrue(haloChunksA.contains("17,0:1"));

                // 3. 0x11 cross-seam scheduled tick arrives at node-b handler
                assertTrue(nodeA.onCrossSeamScheduledTick(null, true, new BlockPos(264, 70, 8), 500L, 0, "minecraft:redstone_wire"));
                assertEquals(1L, hooksB.seamTicksDispatched());
                assertEquals(1, seamTicksB.size());
                assertEquals("minecraft:redstone_wire", seamTicksB.get(0).tickTypeId());

                // 4. 0x12 combat arbitration intent arrives at node-b handler
                nodeA.onProxyPlayerSwitchRequest(null, playerId, "node-b", 16, 0);
                assertFalse(nodeA.allowDamage(null, playerId, null, 6.0F, "player_attack"));
                assertEquals(1L, hooksB.combatIntentsDispatched());
                assertEquals(1, combatIntentsB.size());
                assertEquals(playerId, combatIntentsB.get(0).victimId());
            }
        }
    }

    @Test
    void maintenanceTimerDrivesArqRetryAndSubscriptionRenewal() throws Exception {
        final AtomicLong clock = new AtomicLong(100_000L);
        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();
        final AtomicBoolean dropFirstPlayerState = new AtomicBoolean(true);
        final CountDownLatch ackLatch = new CountDownLatch(1);

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b"),
            (target, bytes) -> {
                if ("node-b".equals(target) && refB.get() != null) {
                    if (peekTypeUnchecked(bytes) == GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_SNAPSHOT
                        && dropFirstPlayerState.compareAndSet(true, false)) {
                        return; // Simulate initial UDP packet drop
                    }
                    refB.get().onInboundFrame("node-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a"),
            (target, bytes) -> {
                if ("node-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("node-b", bytes);
                    if (peekTypeUnchecked(bytes) == GoldLeafShardPeerTransport.FRAME_PLAYER_STATE_ACK) {
                        ackLatch.countDown();
                    }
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
            ShardingProductionHooks hooksA = ShardingProductionHooks.attachForTesting(
                nodeA,
                null,
                (w, c) -> null,
                null,
                null,
                null,
                null,
                25L,
                40L,
                50L,
                200L
            )
        ) {
            refA.set(nodeA);
            refB.set(nodeB);

            // 1. Subscribe node-a -> node-b with short 60ms TTL; renewal timer must keep it alive
            assertTrue(nodeA.subscribeToRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "node-b", 60L));
            final long initialSubs = nodeB.regionSubscriptionsReceived();

            // 2. Emit 0x15 player state whose first UDP transmission is dropped; ARQ timer must recover it
            final UUID playerId = UUID.randomUUID();
            final byte[] payload = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
            nodeA.onPlayerStateSnapshotReady(null, playerId, "node-b", payload);
            assertTrue(ackLatch.await(2, TimeUnit.SECONDS), "ARQ retry timer must recover dropped 0x15 snapshot");
            assertArrayEquals(payload, nodeB.consumePendingPlayerState(playerId));
            assertEquals(1L, nodeA.playerStateAcksReceived());

            // Wait for at least one subscription renewal tick
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (nodeB.regionSubscriptionsReceived() <= initialSubs && System.nanoTime() < deadline) {
                Thread.sleep(15L);
            }
            assertTrue(nodeB.regionSubscriptionsReceived() > initialSubs,
                "Maintenance timer must renew active 0x18 region subscriptions before TTL expiry");
            assertTrue(hooksA.arqRetryTicks() >= 1L);
            assertTrue(hooksA.subscriptionRenewTicks() >= 1L);
        }
    }

    @Test
    void peerFirstHydrationTransfersLcaChunksVia0x19And0x1A(@TempDir final Path tempDir) throws Exception {
        final AtomicLong clock = new AtomicLong(200_000L);
        final AtomicLong nanoClock = new AtomicLong(1_000_000_000L);
        final AtomicReference<GoldLeafShardEngine> refOwner = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refRequester = new AtomicReference<>();

        final Path ownerRegionDir = tempDir.resolve("owner/region");
        final Path requesterRegionDir = tempDir.resolve("requester/region");
        final Path coldDir = tempDir.resolve("cold");
        Files.createDirectories(ownerRegionDir);
        Files.createDirectories(requesterRegionDir);

        final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
        storageCfg.format = "lca";

        final GoldLeafShardPeerTransport transportOwner = GoldLeafShardPeerTransport.createLoopback(
            "shard-owner",
            Set.of("shard-req"),
            (target, bytes) -> {
                if ("shard-req".equals(target) && refRequester.get() != null) {
                    refRequester.get().onInboundFrame("shard-owner", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportRequester = GoldLeafShardPeerTransport.createLoopback(
            "shard-req",
            Set.of("shard-owner"),
            (target, bytes) -> {
                if ("shard-owner".equals(target) && refOwner.get() != null) {
                    refOwner.get().onInboundFrame("shard-req", bytes);
                }
            }
        );

        final GoldLeafShardLeaseTable ownerLease = new GoldLeafShardLeaseTable("shard-owner", clock::get);
        final GoldLeafShardLeaseTable reqLease = new GoldLeafShardLeaseTable("shard-req", clock::get);

        try (
            LcaRegionStorageProvider ownerProvider = LcaRegionStorageProvider.open(
                ownerRegionDir, storageCfg, LcaResidencyManager.DEFAULT_WORLD_ID
            );
            LcaRegionStorageProvider requesterProvider = LcaRegionStorageProvider.open(
                requesterRegionDir, storageCfg, LcaResidencyManager.DEFAULT_WORLD_ID
            );
            GoldLeafShardEngine ownerEngine = new GoldLeafShardEngine(
                shardingConfig("shard-owner"), ownerLease, transportOwner, new LcaResidencyManager(64), clock::get
            );
            GoldLeafShardEngine reqEngine = new GoldLeafShardEngine(
                shardingConfig("shard-req"), reqLease, transportRequester, new LcaResidencyManager(64), clock::get
            );
            ShardedColdStorageCoordinator reqCold = new ShardedColdStorageCoordinator(
                new FileSystemColdRegionBlobStore(coldDir),
                reqLease,
                0L,
                0,
                false,
                0,
                1,
                true,
                reqEngine,
                nanoClock::get
            );
            ShardingProductionHooks ownerHooks = ShardingProductionHooks.attachForTesting(
                ownerEngine, null, (w, c) -> ownerProvider, null, null, null, null, 0L, 0L, 40L, 250L
            );
            ShardingProductionHooks reqHooks = ShardingProductionHooks.attachForTesting(
                reqEngine, reqCold, (w, c) -> requesterProvider, null, null, null, null, 0L, 0L, 40L, 250L
            )
        ) {
            refOwner.set(ownerEngine);
            refRequester.set(reqEngine);

            // Owner holds region (0, 0) with 2 chunks written to its local .lca file
            assertNotNull(ownerEngine.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0));
            ownerProvider.write(0, 0, minimalChunkTag(0, 0, 111));
            ownerProvider.write(1, 0, minimalChunkTag(1, 0, 222));
            ownerProvider.flush();

            // Requester does NOT have r.0.0.lca locally -> hydrateIfMissingLocally must pull via 0x19/0x1A from owner
            final Path reqLocalLca = requesterRegionDir.resolve("r.0.0.lca");
            assertFalse(Files.exists(reqLocalLca));
            final boolean hydrated = reqCold.hydrateIfMissingLocally(
                LcaResidencyManager.DEFAULT_WORLD_ID,
                "region",
                0,
                0,
                reqLocalLca,
                requesterProvider
            );
            assertTrue(hydrated, "Peer-first 0x19/0x1A hydrator must hydrate missing .lca from owning peer");
            assertTrue(Files.isRegularFile(reqLocalLca));
            assertEquals(1L, reqCold.peerHydrations());
            assertEquals(0L, reqCold.coldHydrations());
            assertTrue(ownerEngine.lcaChunkDeltasSent() >= 2L);
            assertTrue(reqEngine.lcaChunkDeltasReceived() >= 2L);

            final CompoundTag read0 = requesterProvider.read(0, 0);
            final CompoundTag read1 = requesterProvider.read(1, 0);
            assertNotNull(read0);
            assertNotNull(read1);
            assertEquals(111, read0.getIntOr("GoldLeafMarker", -1));
            assertEquals(222, read1.getIntOr("GoldLeafMarker", -1));
        }
    }

    @Test
    void heartbeatTickPropagatesLiveMsptNvmeAndTriggersLoadRebalanceWithPlayerSnapshots() throws Exception {
        final AtomicLong clock = new AtomicLong(500_000L);
        final AtomicReference<GoldLeafShardEngine> refHot = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refCool = new AtomicReference<>();

        final GoldLeafConfig.Sharding hotCfg = shardingConfig("shard-hot");
        hotCfg.placement.rebalanceEnabled = true;
        hotCfg.placement.rebalanceMsptDelta = 15.0D;
        hotCfg.placement.rebalanceHoldSec = 2;
        hotCfg.placement.rebalanceCooldownSec = 1;
        hotCfg.placement.heartbeatIntervalMs = 2_000L;
        hotCfg.placement.heartbeatMissThreshold = 5;
        hotCfg.crowdOffload.enabled = true;
        hotCfg.crowdOffload.playerThreshold = 20;
        hotCfg.crowdOffload.msptThreshold = 30.0D;
        hotCfg.crowdOffload.holdSec = 1;
        hotCfg.crowdOffload.cooldownSec = 1;

        final GoldLeafConfig.Sharding coolCfg = shardingConfig("shard-cool");
        coolCfg.placement.rebalanceEnabled = true;
        coolCfg.placement.heartbeatIntervalMs = 2_000L;
        coolCfg.placement.heartbeatMissThreshold = 5;

        final GoldLeafShardPeerTransport transportHot = GoldLeafShardPeerTransport.createLoopback(
            "shard-hot",
            Set.of("shard-cool"),
            (target, bytes) -> {
                if ("shard-cool".equals(target) && refCool.get() != null) {
                    refCool.get().onInboundFrame("shard-hot", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportCool = GoldLeafShardPeerTransport.createLoopback(
            "shard-cool",
            Set.of("shard-hot"),
            (target, bytes) -> {
                if ("shard-hot".equals(target) && refHot.get() != null) {
                    refHot.get().onInboundFrame("shard-cool", bytes);
                }
            }
        );

        final GoldLeafShardLeaseTable.SectionKey hotSection =
            new GoldLeafShardLeaseTable.SectionKey(LcaResidencyManager.DEFAULT_WORLD_ID, 2, 0);
        final GoldLeafShardLeaseTable.SectionKey hotSection2 =
            new GoldLeafShardLeaseTable.SectionKey(LcaResidencyManager.DEFAULT_WORLD_ID, 3, 0);
        final UUID residentPlayerId = UUID.randomUUID();
        final AtomicBoolean playersCaptured = new AtomicBoolean(false);

        try (
            GoldLeafShardEngine hotEngine = new GoldLeafShardEngine(
                hotCfg,
                new GoldLeafShardLeaseTable("shard-hot", clock::get),
                transportHot,
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine coolEngine = new GoldLeafShardEngine(
                coolCfg,
                new GoldLeafShardLeaseTable("shard-cool", clock::get),
                transportCool,
                new LcaResidencyManager(64),
                clock::get
            );
            ShardingProductionHooks hotHooks = ShardingProductionHooks.attachForTestingWithTelemetry(
                hotEngine,
                null,
                (w, c) -> null,
                () -> new ShardingProductionHooks.NodeTelemetrySnapshot(
                    42_500,
                    48_250,
                    25,
                    120_000L,
                    List.of(hotSection, hotSection2),
                    java.util.Map.of(hotSection, 25, hotSection2, 2),
                    java.util.Map.of(hotSection, 42.5D, hotSection2, 12.0D)
                ),
                (worldId, sx, sz) -> {
                    playersCaptured.set(true);
                    return List.of(new GoldLeafShardEngine.ResidentPlayerDrainSnapshot(
                        residentPlayerId,
                        worldId,
                        sx << 4,
                        sz << 4,
                        new byte[] {1, 2, 3, 4}
                    ));
                }
            )
        ) {
            refHot.set(hotEngine);
            refCool.set(coolEngine);

            assertNotNull(hotEngine.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 2, 0));
            assertNotNull(hotEngine.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 3, 0));
            assertNotNull(coolEngine.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, 1, 0));

            // Cool peer broadcasts low MSPT (8.0 ms) and plentiful NVMe
            coolEngine.broadcastHeartbeat(8_000, 10_000, 2, 200_000L);

            // Tick 1: starts rebalance hold timer and broadcasts live 42.5ms / 48.25ms / 25p / 120 GiB heartbeat
            hotHooks.runHeartbeatTickNow();
            final var observedOnCool = coolEngine.getPeerHeartbeat("shard-hot");
            assertNotNull(observedOnCool, "Cool shard must receive live 0x1D heartbeat from hot shard");
            assertEquals(42_500, observedOnCool.heartbeat().msptMeanMicros());
            assertEquals(48_250, observedOnCool.heartbeat().msptP95Micros());
            assertEquals(25, observedOnCool.heartbeat().activePlayers());
            assertEquals(120_000L, observedOnCool.heartbeat().nvmeFreeMb());

            // Local candidate in collectHealthyPlacementCandidates must reflect live MSPT & players
            final var localCandidate = hotEngine.collectHealthyPlacementCandidates().stream()
                .filter(c -> "shard-hot".equals(c.shardId()))
                .findFirst()
                .orElseThrow();
            assertEquals(25, localCandidate.activePlayers());
            assertEquals(42.5D, localCandidate.msptMean(), 0.01D);

            // Advance past hold window (2s) and refresh cool heartbeat -> triggers 0x20 rebalance + crowd offload
            clock.addAndGet(3_000L);
            coolEngine.broadcastHeartbeat(8_000, 10_000, 2, 200_000L);
            hotHooks.runHeartbeatTickNow();

            assertTrue(
                hotEngine.loadRebalancesInitiated() >= 1L,
                "Live MSPT telemetry must initiate automatic load rebalancing once hold window elapses"
            );
            assertNotNull(
                hotEngine.crowdOffloadCoordinator().getActiveRoster(
                    LcaResidencyManager.DEFAULT_WORLD_ID, 2, 0, clock.get()
                ),
                "Live section MSPT + player count must activate crowd offload 0x1E roster"
            );

            assertTrue(
                playersCaptured.get(),
                "Automated load rebalance must invoke live ResidentPlayersProvider during 0x20 cutover"
            );
            assertEquals(
                1L,
                hotEngine.leaseTransfersCompleted(),
                "Loopback 0x20 cutover must complete end-to-end and transfer one section lease to cool shard"
            );
        }
    }

    @Test
    void activeCrowdOffloadMemberSuppressesHandoffReboundWhilePreservingRemoteFence() throws Exception {
        final AtomicLong clock = new AtomicLong(600_000L);
        final AtomicReference<GoldLeafShardEngine> refPrimary = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refOffload = new AtomicReference<>();

        final GoldLeafConfig.Sharding primaryCfg = shardingConfig("shard-a");
        primaryCfg.crowdOffload.enabled = true;
        primaryCfg.crowdOffload.playerThreshold = 10;
        primaryCfg.crowdOffload.msptThreshold = 30.0D;
        primaryCfg.crowdOffload.holdSec = 1;
        primaryCfg.crowdOffload.cooldownSec = 1;
        primaryCfg.placement.heartbeatIntervalMs = 2_000L;
        primaryCfg.placement.heartbeatMissThreshold = 5;

        final GoldLeafConfig.Sharding offloadCfg = shardingConfig("shard-c");
        offloadCfg.crowdOffload.enabled = true;
        offloadCfg.handoffHysteresisBlocks = 4;
        offloadCfg.placement.heartbeatIntervalMs = 2_000L;
        offloadCfg.placement.heartbeatMissThreshold = 5;

        final GoldLeafShardPeerTransport transportPrimary = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-c"),
            (target, bytes) -> {
                if ("shard-c".equals(target) && refOffload.get() != null) {
                    refOffload.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportOffload = GoldLeafShardPeerTransport.createLoopback(
            "shard-c",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refPrimary.get() != null) {
                    refPrimary.get().onInboundFrame("shard-c", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine primary = new GoldLeafShardEngine(
                primaryCfg,
                new GoldLeafShardLeaseTable("shard-a", clock::get),
                transportPrimary,
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine offload = new GoldLeafShardEngine(
                offloadCfg,
                new GoldLeafShardLeaseTable("shard-c", clock::get),
                transportOffload,
                new LcaResidencyManager(64),
                clock::get
            )
        ) {
            refPrimary.set(primary);
            refOffload.set(offload);

            assertNotNull(primary.claimLocalSectionLease(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1));
            offload.broadcastHeartbeat(6_000, 8_000, 1, 100_000L);

            // Before 0x1E activation, shard-c treats (-1, -1) as a remote-leased section that triggers handoff back to shard-a
            assertEquals(
                "shard-a",
                offload.leaseTable().resolveRemoteShardIdForWorld(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1)
            );
            assertTrue(
                offload.leaseTable().shouldTriggerHandoffForWorld(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1, -128.0D, -128.0D, 4),
                "Non-offload remote section must trigger normal border handoff"
            );

            // Primary activates 0x1E crowd offload to shard-c
            primary.evaluateCrowdOffloadForSection(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1, 30, 40.0D);
            clock.addAndGet(1_500L);
            offload.broadcastHeartbeat(6_000, 8_000, 1, 100_000L);
            assertNotNull(primary.evaluateCrowdOffloadForSection(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1, 30, 40.0D));

            // After 0x1E activation, shard-c still fences writes (resolveRemoteShardId != null),
            // but MUST NOT bounce offloaded guests back to overloaded shard-a
            assertEquals(
                "shard-a",
                offload.leaseTable().resolveRemoteShardIdForWorld(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1),
                "Offload shard must keep remote-lease write fencing active (F-001)"
            );
            assertFalse(
                offload.leaseTable().shouldTriggerHandoffForWorld(LcaResidencyManager.DEFAULT_WORLD_ID, -1, -1, -128.0D, -128.0D, 4),
                "Active 0x1E crowd-offload shard must not bounce offloaded guests back to overloaded primary"
            );
        }
    }
}
