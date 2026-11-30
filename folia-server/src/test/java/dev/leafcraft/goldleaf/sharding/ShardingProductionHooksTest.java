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
}
