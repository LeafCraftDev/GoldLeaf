package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and loopback-mesh tests for upfront cross-shard player teleport interception
 * ({@code GLF-7}, {@code goldleaf-ADR-034}, {@code goldleaf-ADR-036}).
 */
class CrossShardTeleportHandoffTest {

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
    }

    private static GoldLeafConfig.Sharding shardingConfig(final String nodeId) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.leaseTtlMs = 10_000L;
        cfg.handoffCooldownMs = 1_500L;
        cfg.storage.inlinePlayerStateHandoff = true;
        return cfg;
    }

    @Test
    void bakeDestinationIntoSnapshotOverwritesTransformWorldAndFlagsWhilePreservingInventory() throws IOException {
        final CompoundTag base = new CompoundTag();
        base.putFloat("Health", 18.5F);
        base.putInt("XpLevel", 42);
        final ListTag oldPos = new ListTag();
        oldPos.add(DoubleTag.valueOf(1.0D));
        oldPos.add(DoubleTag.valueOf(64.0D));
        oldPos.add(DoubleTag.valueOf(2.0D));
        base.put("Pos", oldPos);

        final UUID worldUuid = UUID.fromString("11111111-2222-3333-4444-555555555555");
        GoldLeafCrossShardTeleportHelper.bakeDestinationIntoSnapshot(
            base,
            1024.5D,
            88.25D,
            -512.75D,
            135.5F,
            -12.25F,
            0.25D,
            0.0D,
            -0.5D,
            "minecraft:the_nether",
            worldUuid,
            "world_nether",
            0x4000_1234,
            true,
            false,
            true,
            true
        );

        final byte[] wire = PlayerStateDictionaryCodec.encode(base);
        final CompoundTag decoded = PlayerStateDictionaryCodec.decode(wire);

        assertEquals(18.5F, decoded.getFloatOr("Health", 0.0F), 1e-6F);
        assertEquals(42, decoded.getIntOr("XpLevel", 0));

        final ListTag pos = decoded.getListOrEmpty("Pos");
        assertEquals(3, pos.size());
        assertEquals(1024.5D, pos.getDoubleOr(0, 0.0D), 1e-9D);
        assertEquals(88.25D, pos.getDoubleOr(1, 0.0D), 1e-9D);
        assertEquals(-512.75D, pos.getDoubleOr(2, 0.0D), 1e-9D);

        final ListTag rot = decoded.getListOrEmpty("Rotation");
        assertEquals(2, rot.size());
        assertEquals(135.5F, rot.getFloatOr(0, 0.0F), 1e-6F);
        assertEquals(-12.25F, rot.getFloatOr(1, 0.0F), 1e-6F);

        final ListTag motion = decoded.getListOrEmpty("Motion");
        assertEquals(3, motion.size());
        assertEquals(0.25D, motion.getDoubleOr(0, 0.0D), 1e-9D);
        assertEquals(0.0D, motion.getDoubleOr(1, 0.0D), 1e-9D);
        assertEquals(-0.5D, motion.getDoubleOr(2, 0.0D), 1e-9D);

        assertEquals("minecraft:the_nether", decoded.getStringOr("Dimension", ""));
        assertEquals(worldUuid.getMostSignificantBits(), decoded.getLongOr("WorldUUIDMost", 0L));
        assertEquals(worldUuid.getLeastSignificantBits(), decoded.getLongOr("WorldUUIDLeast", 0L));
        assertEquals("world_nether", decoded.getStringOr("world", ""));
        assertEquals(0x4000_1234, decoded.getIntOr(GoldLeafCrossShardTeleportHelper.NBT_CLIENT_ENTITY_ID, -1));
        assertTrue(decoded.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_EXPLICIT_TELEPORT, false));
        assertTrue(decoded.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_SPRINTING, false));
        assertFalse(decoded.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_SHIFT_KEY_DOWN, false));
        assertTrue(decoded.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_SWIMMING, false));
        assertTrue(decoded.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_FALL_FLYING, false));
    }

    @Test
    void bakeDestinationIntoSnapshotSanitizesNonFiniteAnglesAndVelocity() {
        final CompoundTag tag = new CompoundTag();
        GoldLeafCrossShardTeleportHelper.bakeDestinationIntoSnapshot(
            tag,
            10.0D,
            70.0D,
            20.0D,
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Double.NaN,
            Double.NEGATIVE_INFINITY,
            0.5D,
            "minecraft:overworld",
            null,
            null,
            -1,
            false,
            true,
            false,
            false
        );

        final ListTag rot = tag.getListOrEmpty("Rotation");
        assertEquals(0.0F, rot.getFloatOr(0, 99.0F), 1e-6F);
        assertEquals(0.0F, rot.getFloatOr(1, 99.0F), 1e-6F);
        final ListTag motion = tag.getListOrEmpty("Motion");
        assertEquals(0.0D, motion.getDoubleOr(0, 99.0D), 1e-9D);
        assertEquals(0.0D, motion.getDoubleOr(1, 99.0D), 1e-9D);
        assertEquals(0.5D, motion.getDoubleOr(2, 99.0D), 1e-9D);
        assertFalse(tag.contains(GoldLeafCrossShardTeleportHelper.NBT_CLIENT_ENTITY_ID));
        assertTrue(tag.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_SHIFT_KEY_DOWN, false));
        assertTrue(tag.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_EXPLICIT_TELEPORT, false));
    }

    @Test
    void upfrontHandoffBypassesBorderDeadbandTransfersSnapshotAndSuppressesDisconnectSave() throws IOException {
        final AtomicLong clock = new AtomicLong(10_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final List<byte[]> proxyFrames = new ArrayList<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b", "quicksilver"),
            (target, bytes) -> {
                if ("node-b".equals(target) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", bytes);
                } else if ("quicksilver".equals(target)) {
                    proxyFrames.add(bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a", "quicksilver"),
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

            // Install remote lease for section (1, 0) -> node-b on node-a (blocks x=[256..511], z=[0..255]).
            nodeA.leaseTable().tryAcquireLease("minecraft:overworld", 1, 0, "node-b", 0L, 60_000L);
            // Block x=260, z=12 is only 4 blocks into section (1, 0), strictly inside the 32-block deadband.
            assertFalse(
                nodeA.leaseTable().shouldTriggerHandoff(null, 1, 0, 260.0D, 12.0D, 4),
                "Destination (260, 12) must be inside the 32-block seam deadband so doTick would NOT trigger"
            );

            final UUID playerId = UUID.randomUUID();
            final List<String> order = new ArrayList<>();
            final AtomicInteger acceptedCount = new AtomicInteger();

            final GoldLeafCrossShardTeleportHelper.InterceptOutcome outcome =
                GoldLeafCrossShardTeleportHelper.executeUpfrontHandoff(
                    null,
                    playerId,
                    "node-b",
                    16,
                    0,
                    nodeA,
                    () -> order.add("close-container"),
                    () -> {
                        order.add("capture-snapshot");
                        final CompoundTag tag = new CompoundTag();
                        tag.putInt("XpTotal", 777);
                        GoldLeafCrossShardTeleportHelper.bakeDestinationIntoSnapshot(
                            tag,
                            260.5D,
                            80.0D,
                            12.5D,
                            90.0F,
                            5.0F,
                            0.0D,
                            0.0D,
                            0.0D,
                            "minecraft:overworld",
                            null,
                            "world",
                            0x4000_0099,
                            false,
                            false,
                            false,
                            false
                        );
                        return tag;
                    },
                    () -> {
                        order.add("callback");
                        acceptedCount.incrementAndGet();
                    }
                );

            assertEquals(GoldLeafCrossShardTeleportHelper.InterceptOutcome.HANDED_OFF, outcome);
            assertEquals(List.of("close-container", "capture-snapshot", "callback"), order);
            assertEquals(1, acceptedCount.get());
            assertTrue(nodeA.isPlayerHandoffInFlight(playerId));
            assertTrue(nodeA.shouldSuppressDisconnectSave(playerId));

            // 0x15 arrived on node-b and carries exact baked destination + explicit teleport flag.
            final byte[] inboundState = nodeB.consumePendingPlayerState(playerId);
            assertNotNull(inboundState, "Target shard must receive 0x15 player-state snapshot");
            final CompoundTag decoded = PlayerStateDictionaryCodec.decode(inboundState);
            assertEquals(777, decoded.getIntOr("XpTotal", 0));
            assertEquals(260.5D, decoded.getListOrEmpty("Pos").getDoubleOr(0, 0.0D), 1e-9D);
            assertEquals(80.0D, decoded.getListOrEmpty("Pos").getDoubleOr(1, 0.0D), 1e-9D);
            assertEquals(12.5D, decoded.getListOrEmpty("Pos").getDoubleOr(2, 0.0D), 1e-9D);
            assertTrue(decoded.getBooleanOr(GoldLeafCrossShardTeleportHelper.NBT_EXPLICIT_TELEPORT, false));

            // 0x16 ACK from node-b released 0x14 handoff frame to Quicksilver & node-b.
            final RegionMigrationHook.PendingPlayerHandoff pendingHandoff = nodeB.consumePendingPlayerHandoff(playerId);
            assertNotNull(pendingHandoff, "Target shard must receive 0x14 pending handoff");
            assertEquals(16, pendingHandoff.targetChunkX());
            assertEquals(0, pendingHandoff.targetChunkZ());
            assertTrue(
                proxyFrames.stream().anyMatch(
                    frame -> frame.length >= 6 && frame[5] == GoldLeafShardPeerTransport.FRAME_PLAYER_HANDOFF
                ),
                "Quicksilver proxy must receive 0x14 handoff frame"
            );

            // Second teleport while handoff is in flight fails closed with REJECTED_IN_FLIGHT.
            final AtomicBoolean secondClosed = new AtomicBoolean(false);
            final AtomicBoolean secondCaptured = new AtomicBoolean(false);
            final AtomicBoolean secondCallback = new AtomicBoolean(false);
            final GoldLeafCrossShardTeleportHelper.InterceptOutcome duplicateOutcome =
                GoldLeafCrossShardTeleportHelper.executeUpfrontHandoff(
                    null,
                    playerId,
                    "node-b",
                    16,
                    0,
                    nodeA,
                    () -> secondClosed.set(true),
                    () -> {
                        secondCaptured.set(true);
                        return new CompoundTag();
                    },
                    () -> secondCallback.set(true)
                );
            assertEquals(GoldLeafCrossShardTeleportHelper.InterceptOutcome.REJECTED_IN_FLIGHT, duplicateOutcome);
            assertFalse(secondClosed.get());
            assertFalse(secondCaptured.get());
            assertFalse(secondCallback.get());
        }
    }

    @Test
    void upfrontHandoffProceedsWith0x14WhenSnapshotCaptureThrows() {
        final AtomicBoolean handoffCalled = new AtomicBoolean(false);
        final AtomicBoolean callbackCalled = new AtomicBoolean(false);
        final RegionMigrationHook hook = new RegionMigrationHook() {
            @Override
            public boolean wantsInlinePlayerStateSnapshot(final UUID playerId) {
                return true;
            }

            @Override
            public void onProxyPlayerSwitchRequest(
                final net.minecraft.server.level.ServerLevel world,
                final UUID playerId,
                final String targetShardId,
                final int targetChunkX,
                final int targetChunkZ
            ) {
                handoffCalled.set(true);
            }
        };

        final GoldLeafCrossShardTeleportHelper.InterceptOutcome outcome =
            GoldLeafCrossShardTeleportHelper.executeUpfrontHandoff(
                null,
                UUID.randomUUID(),
                "node-b",
                32,
                -4,
                hook,
                () -> {
                },
                () -> {
                    throw new IllegalStateException("simulated snapshot failure");
                },
                () -> callbackCalled.set(true)
            );

        assertEquals(GoldLeafCrossShardTeleportHelper.InterceptOutcome.HANDED_OFF, outcome);
        assertTrue(handoffCalled.get());
        assertTrue(callbackCalled.get());
    }

    @Test
    void evaluateEligibilityRejectsReplicasMountedSilentHaloAndNonRemoteDestinations() {
        final AtomicLong clock = new AtomicLong(1_000L);
        final GoldLeafShardLeaseTable table = new GoldLeafShardLeaseTable("node-a", clock::get);
        table.tryAcquireLease("minecraft:overworld", 3, -2, "node-b", 0L, 60_000L);

        assertNull(GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(null, null, null, null, 48, -32, 4, false, false, false, false));
        assertNull(GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(table, null, null, null, 48, -32, 4, true, false, false, false));
        assertNull(GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(table, null, null, null, 48, -32, 4, false, true, false, false));
        assertNull(GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(table, null, null, null, 48, -32, 4, false, false, true, false));
        assertNull(GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(table, null, null, null, 48, -32, 4, false, false, false, true));
        // Unleased section (0, 0) without pre-route hook returns null.
        assertNull(GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(table, null, null, null, 0, 0, 4, false, false, false, false));
        // Remote-leased section (3, -2) returns "node-b".
        assertEquals(
            "node-b",
            GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(table, null, null, null, 48, -32, 4, false, false, false, false)
        );
    }

    @Test
    void bakeDestinationRecursivelyUpdatesRootVehicleAndNestedPassengers() throws IOException {
        final CompoundTag snapshot = new CompoundTag();
        final CompoundTag rootVehicle = new CompoundTag();
        rootVehicle.putString("Attach", "boat-uuid-placeholder");
        final CompoundTag boat = new CompoundTag();
        boat.putString("id", "minecraft:oak_boat");
        final ListTag oldBoatPos = new ListTag();
        oldBoatPos.add(DoubleTag.valueOf(0.0D));
        oldBoatPos.add(DoubleTag.valueOf(64.0D));
        oldBoatPos.add(DoubleTag.valueOf(0.0D));
        boat.put("Pos", oldBoatPos);

        final CompoundTag villager = new CompoundTag();
        villager.putString("id", "minecraft:villager");
        villager.putInt("ProfessionLevel", 3);
        final ListTag oldVillagerPos = new ListTag();
        oldVillagerPos.add(DoubleTag.valueOf(0.0D));
        oldVillagerPos.add(DoubleTag.valueOf(64.0D));
        oldVillagerPos.add(DoubleTag.valueOf(0.0D));
        villager.put("Pos", oldVillagerPos);

        final ListTag passengers = new ListTag();
        passengers.add(villager);
        boat.put("Passengers", passengers);
        rootVehicle.put("Entity", boat);
        snapshot.put("RootVehicle", rootVehicle);

        GoldLeafCrossShardTeleportHelper.bakeDestinationIntoSnapshot(
            snapshot,
            258.25D,
            72.0D,
            14.75D,
            45.0F,
            0.0F,
            0.1D,
            0.0D,
            -0.2D,
            "minecraft:overworld",
            null,
            "world",
            0x4000_0222,
            false,
            false,
            false,
            false
        );

        final CompoundTag decoded = PlayerStateDictionaryCodec.decode(PlayerStateDictionaryCodec.encode(snapshot));
        final CompoundTag decodedBoat = decoded.getCompound("RootVehicle").orElseThrow().getCompound("Entity").orElseThrow();
        assertEquals("minecraft:oak_boat", decodedBoat.getStringOr("id", ""));
        assertEquals(258.25D, decodedBoat.getListOrEmpty("Pos").getDoubleOr(0, 0.0D), 1e-9D);
        assertEquals(72.0D, decodedBoat.getListOrEmpty("Pos").getDoubleOr(1, 0.0D), 1e-9D);
        assertEquals(14.75D, decodedBoat.getListOrEmpty("Pos").getDoubleOr(2, 0.0D), 1e-9D);
        assertEquals(0.1D, decodedBoat.getListOrEmpty("Motion").getDoubleOr(0, 0.0D), 1e-9D);
        assertEquals(-0.2D, decodedBoat.getListOrEmpty("Motion").getDoubleOr(2, 0.0D), 1e-9D);

        final CompoundTag decodedVillager = decodedBoat.getList("Passengers").orElseThrow().getCompound(0).orElseThrow();
        assertEquals(3, decodedVillager.getIntOr("ProfessionLevel", 0));
        assertEquals(258.25D, decodedVillager.getListOrEmpty("Pos").getDoubleOr(0, 0.0D), 1e-9D);
        assertEquals(72.0D, decodedVillager.getListOrEmpty("Pos").getDoubleOr(1, 0.0D), 1e-9D);
        assertEquals(14.75D, decodedVillager.getListOrEmpty("Pos").getDoubleOr(2, 0.0D), 1e-9D);
    }

    @Test
    void preRouteUnleasedDistantRegionHonorsStaticTerritoriesEhrwAndNeverTargetsNonShardPeers() throws IOException {
        final AtomicLong clock = new AtomicLong(20_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final List<byte[]> proxyFrames = new ArrayList<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "node-a",
            Set.of("node-b", "quicksilver"),
            (target, bytes) -> {
                if ("node-b".equals(target) && nodeBRef.get() != null) {
                    nodeBRef.get().onInboundFrame("node-a", bytes);
                } else if ("quicksilver".equals(target)) {
                    proxyFrames.add(bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "node-b",
            Set.of("node-a", "quicksilver"),
            (target, bytes) -> {
                if ("node-a".equals(target) && nodeARef.get() != null) {
                    nodeARef.get().onInboundFrame("node-b", bytes);
                }
            }
        );

        final GoldLeafConfig.Sharding cfgA = shardingConfig("node-a");
        cfgA.placement.policy = "SPATIAL_DECLUSTERED_RAID1";
        final GoldLeafConfig.Sharding.Placement.StaticTerritory staticRegion =
            new GoldLeafConfig.Sharding.Placement.StaticTerritory();
        staticRegion.world = "minecraft:overworld";
        staticRegion.minRegionX = 10;
        staticRegion.maxRegionX = 12;
        staticRegion.minRegionZ = 0;
        staticRegion.maxRegionZ = 2;
        staticRegion.primaryShard = "node-b";
        cfgA.placement.staticTerritories = List.of(staticRegion);

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                cfgA,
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
            final UUID playerId = UUID.randomUUID();

            // Before any 0x1D heartbeat, E-HRW outside static territory must NOT target unconfirmed "quicksilver" peer.
            for (int rx = 20; rx < 40; rx++) {
                final String target = nodeA.resolvePreRoutedRemoteShard(null, playerId, rx << 5, 0);
                assertFalse("quicksilver".equals(target), "Pre-routing must never target proxy peer 'quicksilver'");
                assertNull(target, "Unconfirmed peers must not be selected by E-HRW pre-routing");
            }

            // Static territory (regionX=10 -> chunkX=320) routes to node-b even with zero active 0x13 leases.
            assertEquals(
                "node-b",
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeA.leaseTable(), nodeA, null, playerId, 320, 10, 4, false, false, false, false
                )
            );

            // Once section (20, 0) [chunk 320, 0] is already leased locally on node-a, pre-routing returns null.
            nodeA.leaseTable().tryAcquireLease("minecraft:overworld", 20, 0, "node-a", 0L, 60_000L);
            assertNull(nodeA.resolvePreRoutedRemoteShard(null, playerId, 320, 0));

            // Deliver a genuine 0x1D shard heartbeat from node-b so E-HRW knows node-b is a confirmed live shard.
            nodeB.broadcastHeartbeat(1_000, 1_500, 0, 50_000L);

            // Find an unleased distant region outside static territories where E-HRW selects node-b, and never "quicksilver".
            int ehrwRemoteChunkX = -1;
            for (int rx = 20; rx < 80; rx++) {
                final String selected = nodeA.resolvePreRoutedRemoteShard(null, playerId, rx << 5, 0);
                assertFalse("quicksilver".equals(selected), "E-HRW must never route to proxy peer 'quicksilver'");
                if ("node-b".equals(selected)) {
                    ehrwRemoteChunkX = rx << 5;
                    break;
                }
            }
            assertTrue(ehrwRemoteChunkX >= 0, "E-HRW should assign at least one distant super-region to confirmed peer node-b");
            final int targetChunkX = ehrwRemoteChunkX;

            // Execute upfront handoff into that unleased distant region and verify 0x15 + 0x14 reach node-b & proxy.
            final GoldLeafCrossShardTeleportHelper.InterceptOutcome outcome =
                GoldLeafCrossShardTeleportHelper.executeUpfrontHandoff(
                    null,
                    playerId,
                    "node-b",
                    targetChunkX,
                    0,
                    nodeA,
                    () -> {
                    },
                    () -> {
                        final CompoundTag tag = new CompoundTag();
                        GoldLeafCrossShardTeleportHelper.bakeDestinationIntoSnapshot(
                            tag,
                            (targetChunkX << 4) + 8.0D,
                            95.0D,
                            8.0D,
                            0.0F,
                            0.0F,
                            0.0D,
                            0.0D,
                            0.0D,
                            "minecraft:overworld",
                            null,
                            "world",
                            0x4000_0333,
                            false,
                            false,
                            false,
                            false
                        );
                        return tag;
                    },
                    () -> {
                    }
                );
            assertEquals(GoldLeafCrossShardTeleportHelper.InterceptOutcome.HANDED_OFF, outcome);
            assertNotNull(nodeB.consumePendingPlayerState(playerId));
            final RegionMigrationHook.PendingPlayerHandoff handoff = nodeB.consumePendingPlayerHandoff(playerId);
            assertNotNull(handoff);
            assertEquals(ehrwRemoteChunkX, handoff.targetChunkX());
            assertTrue(
                proxyFrames.stream().anyMatch(
                    frame -> frame.length >= 6 && frame[5] == GoldLeafShardPeerTransport.FRAME_PLAYER_HANDOFF
                )
            );
        }
    }

    @Test
    void preRouteReturnsNullWhenPolicyIsNoneOrStaticUnmatched() {
        final AtomicLong clock = new AtomicLong(30_000L);
        final GoldLeafConfig.Sharding noneCfg = shardingConfig("node-a");
        noneCfg.placement.policy = "NONE";
        final GoldLeafConfig.Sharding staticCfg = shardingConfig("node-a");
        staticCfg.placement.policy = "STATIC";

        try (
            GoldLeafShardEngine noneEngine = new GoldLeafShardEngine(
                noneCfg,
                new GoldLeafShardLeaseTable("node-a", clock::get),
                GoldLeafShardPeerTransport.createLoopback("node-a", Set.of("node-b"), (t, b) -> {
                }),
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine staticEngine = new GoldLeafShardEngine(
                staticCfg,
                new GoldLeafShardLeaseTable("node-a", clock::get),
                GoldLeafShardPeerTransport.createLoopback("node-a", Set.of("node-b"), (t, b) -> {
                }),
                new LcaResidencyManager(64),
                clock::get
            )
        ) {
            final UUID playerId = UUID.randomUUID();
            assertNull(noneEngine.resolvePreRoutedRemoteShard(null, playerId, 1_000, 1_000));
            assertNull(staticEngine.resolvePreRoutedRemoteShard(null, playerId, 1_000, 1_000));
        }
    }

    @Test
    void crowdOffloadTeleportFansOutAcrossPrimaryAndOffloadsWithBurstAccountingAndAvoidsOffloadBounce()
        throws IOException {
        final AtomicLong clock = new AtomicLong(40_000L);
        final AtomicReference<GoldLeafShardEngine> nodeARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeBRef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeCRef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> nodeDRef = new AtomicReference<>();

        final java.util.function.BiConsumer<String, byte[]> dispatch = (target, bytes) -> {
            switch (target) {
                case "node-a" -> {
                    if (nodeARef.get() != null) {
                        nodeARef.get().onInboundFrame("peer", bytes);
                    }
                }
                case "node-b" -> {
                    if (nodeBRef.get() != null) {
                        nodeBRef.get().onInboundFrame("peer", bytes);
                    }
                }
                case "node-c" -> {
                    if (nodeCRef.get() != null) {
                        nodeCRef.get().onInboundFrame("peer", bytes);
                    }
                }
                case "node-d" -> {
                    if (nodeDRef.get() != null) {
                        nodeDRef.get().onInboundFrame("peer", bytes);
                    }
                }
                default -> {
                }
            }
        };

        final Set<String> allNodes = Set.of("node-a", "node-b", "node-c", "node-d");
        final GoldLeafConfig.Sharding cfgA = shardingConfig("node-a");
        cfgA.placement.softPlayerCap = 100;
        final GoldLeafConfig.Sharding cfgB = shardingConfig("node-b");
        cfgB.placement.softPlayerCap = 100;
        final GoldLeafConfig.Sharding cfgC = shardingConfig("node-c");
        cfgC.placement.softPlayerCap = 100;
        final GoldLeafConfig.Sharding cfgD = shardingConfig("node-d");
        cfgD.placement.softPlayerCap = 100;

        try (
            GoldLeafShardEngine nodeA = new GoldLeafShardEngine(
                cfgA,
                new GoldLeafShardLeaseTable("node-a", clock::get),
                GoldLeafShardPeerTransport.createLoopback("node-a", allNodes, dispatch),
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine nodeB = new GoldLeafShardEngine(
                cfgB,
                new GoldLeafShardLeaseTable("node-b", clock::get),
                GoldLeafShardPeerTransport.createLoopback("node-b", allNodes, dispatch),
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine nodeC = new GoldLeafShardEngine(
                cfgC,
                new GoldLeafShardLeaseTable("node-c", clock::get),
                GoldLeafShardPeerTransport.createLoopback("node-c", allNodes, dispatch),
                new LcaResidencyManager(64),
                clock::get
            );
            GoldLeafShardEngine nodeD = new GoldLeafShardEngine(
                cfgD,
                new GoldLeafShardLeaseTable("node-d", clock::get),
                GoldLeafShardPeerTransport.createLoopback("node-d", allNodes, dispatch),
                new LcaResidencyManager(64),
                clock::get
            )
        ) {
            nodeARef.set(nodeA);
            nodeBRef.set(nodeB);
            nodeCRef.set(nodeC);
            nodeDRef.set(nodeD);

            // Primary node-a owns spawn section (0, 0) at epoch 1; replicate lease to all peers.
            final var lease = nodeA.leaseTable().tryAcquireLease(
                "minecraft:overworld", 0, 0, "node-a", 0L, 120_000L
            );
            assertNotNull(lease);
            nodeB.leaseTable().applyRemoteLease(lease);
            nodeC.leaseTable().applyRemoteLease(lease);
            nodeD.leaseTable().applyRemoteLease(lease);

            // Publish active 0x1E crowd-offload roster [node-b, node-d] for spawn section (0, 0).
            final var roster = new GoldLeafShardPeerTransport.CrowdOffloadSync(
                "minecraft:overworld",
                0,
                0,
                "node-a",
                lease.leaseEpoch(),
                100,
                clock.get() + 120_000L,
                List.of("node-b", "node-d"),
                GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR,
                "",
                0,
                clock.get()
            );
            assertTrue(nodeA.crowdOffloadCoordinator().applyRoster(roster, lease.leaseEpoch(), clock.get()));
            nodeA.broadcastCrowdOffloadSync(roster);

            // Seed 0x1D heartbeats: primary node-a=30, offload node-b=28, offload node-d=28.
            nodeA.broadcastHeartbeat(10_000, 12_000, 30, 50_000L);
            nodeB.broadcastHeartbeat(10_000, 12_000, 28, 50_000L);
            nodeD.broadcastHeartbeat(10_000, 12_000, 28, 50_000L);

            // Case 3 (wilderness node-c -> /spawn): 6-player burst within one heartbeat window balances
            // smoothly across node-b, node-d, and primary node-a using pendingOutboundHandoffsSinceHeartbeat.
            final List<String> burstTargets = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                final UUID p = UUID.randomUUID();
                final String target = GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeC.leaseTable(), nodeC, null, p, 2, 2, 4, false, false, false, false
                );
                assertNotNull(target);
                burstTargets.add(target);
                nodeC.onProxyPlayerSwitchRequest(null, p, target, 2, 2);
            }
            assertEquals(List.of("node-b", "node-d", "node-b", "node-d", "node-a", "node-b"), burstTargets);

            // Fresh 0x1D heartbeat from node-b clears node-b's pending burst counter on node-c.
            clock.addAndGet(500L);
            nodeB.broadcastHeartbeat(10_000, 12_000, 10, 50_000L);
            assertEquals(
                "node-b",
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeC.leaseTable(), nodeC, null, UUID.randomUUID(), 2, 2, 4, false, false, false, false
                )
            );

            // Case 2 (primary node-a -> /spawn): spills onto least-loaded offload node-b (10 < 30).
            assertEquals(
                "node-b",
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeA.leaseTable(), nodeA, null, UUID.randomUUID(), 2, 2, 4, false, false, false, false
                )
            );

            // Case 1 (offload member node-b -> /spawn): stays local (null) instead of bouncing back to node-a,
            // even though node-b.leaseTable().isRemoteLeasedSection(null, 0, 0) is true!
            assertTrue(nodeB.leaseTable().isRemoteLeasedSection(null, 0, 0));
            assertNull(
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeB.leaseTable(), nodeB, null, UUID.randomUUID(), 2, 2, 4, false, false, false, false
                ),
                "Healthy unsaturated 0x1E offload shard must keep /spawn teleport local"
            );

            // When offload node-b becomes saturated (100 >= maxPlayersPerOffload), it spills to unsaturated node-d.
            clock.addAndGet(500L);
            nodeB.broadcastHeartbeat(10_000, 12_000, 100, 50_000L);
            assertEquals(
                "node-d",
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeB.leaseTable(), nodeB, null, UUID.randomUUID(), 2, 2, 4, false, false, false, false
                )
            );

            // Draining offload shard is skipped fail-closed (S-004).
            clock.addAndGet(500L);
            nodeD.setDraining(true);
            nodeD.broadcastHeartbeat(10_000, 12_000, 5, 50_000L);
            assertEquals(
                "node-a",
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeB.leaseTable(), nodeB, null, UUID.randomUUID(), 2, 2, 4, false, false, false, false
                ),
                "Saturated offload must skip draining peer node-d and spill to healthy primary node-a"
            );

            // Stale lease epoch invalidates 0x1E roster fail-closed (S-004): falls back to primary node-a.
            nodeC.leaseTable().applyRemoteLease(
                new io.papermc.paper.threadedregions.spi.RegionShardFence.RegionLeaseRecord(
                    "minecraft:overworld", 0, 0, "node-a", lease.leaseEpoch() + 1L, lease.expiresAtMillis()
                )
            );
            assertEquals(
                RegionMigrationHook.TeleportRouteOverride.NONE,
                nodeC.resolveCrowdOffloadTeleportTarget(null, UUID.randomUUID(), 2, 2)
            );
            assertEquals(
                "node-a",
                GoldLeafCrossShardTeleportHelper.resolveRemoteTargetShard(
                    nodeC.leaseTable(), nodeC, null, UUID.randomUUID(), 2, 2, 4, false, false, false, false
                )
            );
        }
    }

    @Test
    void teleportRouteOverrideValidatesContract() {
        assertEquals(RegionMigrationHook.TeleportRouteDecision.NONE, RegionMigrationHook.TeleportRouteOverride.NONE.decision());
        assertNull(RegionMigrationHook.TeleportRouteOverride.NONE.targetShardId());
        assertEquals(RegionMigrationHook.TeleportRouteDecision.KEEP_LOCAL, RegionMigrationHook.TeleportRouteOverride.KEEP_LOCAL.decision());
        assertNull(RegionMigrationHook.TeleportRouteOverride.KEEP_LOCAL.targetShardId());
        final var remote = RegionMigrationHook.TeleportRouteOverride.routeRemote("shard-b");
        assertEquals(RegionMigrationHook.TeleportRouteDecision.ROUTE_REMOTE, remote.decision());
        assertEquals("shard-b", remote.targetShardId());
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> RegionMigrationHook.TeleportRouteOverride.routeRemote("   ")
        );
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> new RegionMigrationHook.TeleportRouteOverride(RegionMigrationHook.TeleportRouteDecision.KEEP_LOCAL, "shard-b")
        );
    }
}
