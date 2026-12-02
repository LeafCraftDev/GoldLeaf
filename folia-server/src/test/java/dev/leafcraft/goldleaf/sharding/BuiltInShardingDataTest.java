package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.sharding.ShardStateService;
import io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for built-in GoldLeaf cross-shard data support: advancements/stats payload codec,
 * origin disconnect-save suppression TTL, and {@code 0x1B} scoreboard delta replication
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}).
 */
final class BuiltInShardingDataTest {

    @Test
    void advancementsStatsPayloadRoundTripsRawAndGzipAndRejectsCorrupt() throws Exception {
        final String smallAdv = "{\"minecraft:story/root\":{\"done\":true}}";
        final String smallStats = "{\"stats\":{\"minecraft:custom\":{\"minecraft:jump\":7}}}";
        final byte[] rawPayload = BuiltInShardingDataContributors.encodeAdvancementsStatsPayload(smallAdv, smallStats);
        assertEquals(0, rawPayload[0], "Small payload should use raw codec");
        final BuiltInShardingDataContributors.DecodedAdvancementsStats decodedSmall =
            BuiltInShardingDataContributors.decodeAdvancementsStatsPayload(rawPayload);
        assertEquals(smallAdv, decodedSmall.advancementsJson());
        assertEquals(smallStats, decodedSmall.statsJson());

        final StringBuilder largeAdvBuilder = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) {
                largeAdvBuilder.append(',');
            }
            largeAdvBuilder.append("\"minecraft:story/adv_").append(i).append("\":{\"criteria\":{\"c\":\"2026-11-29 22:00:00 +0000\"},\"done\":true}");
        }
        largeAdvBuilder.append('}');
        final String largeAdv = largeAdvBuilder.toString();
        final byte[] gzPayload = BuiltInShardingDataContributors.encodeAdvancementsStatsPayload(largeAdv, smallStats);
        assertEquals(1, gzPayload[0], "Large payload should use GZIP codec");
        assertTrue(gzPayload.length < largeAdv.length(), "GZIP payload should be smaller than raw JSON");
        final BuiltInShardingDataContributors.DecodedAdvancementsStats decodedLarge =
            BuiltInShardingDataContributors.decodeAdvancementsStatsPayload(gzPayload);
        assertEquals(largeAdv, decodedLarge.advancementsJson());
        assertEquals(smallStats, decodedLarge.statsJson());

        assertThrows(IOException.class, () -> BuiltInShardingDataContributors.decodeAdvancementsStatsPayload(new byte[] {0, 1, 2}));
        assertThrows(IOException.class, () -> BuiltInShardingDataContributors.decodeAdvancementsStatsPayload(new byte[] {99, 0, 0, 0, 0, 0, 0, 0, 0}));
    }

    @Test
    void disconnectSaveSuppressionActivatesOnHandoffAndExpiresAfterTtl() throws Exception {
        final AtomicLong clock = new AtomicLong(10_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-a";
        cfg.handoffCooldownMs = 1500L;

        final GoldLeafShardLeaseTable leases = new GoldLeafShardLeaseTable("shard-a");
        final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback("shard-a", Set.of("shard-b"), (t, b) -> {});
        try (GoldLeafShardEngine engine = new GoldLeafShardEngine(cfg, leases, transport, new LcaResidencyManager(64), clock::get)) {
            final UUID playerId = UUID.randomUUID();
            assertFalse(engine.shouldSuppressDisconnectSave(playerId));

            engine.onProxyPlayerSwitchRequest(null, playerId, "shard-b", 17, 0);
            assertTrue(engine.shouldSuppressDisconnectSave(playerId), "Disconnect save must be suppressed right after 0x14 handoff");

            clock.addAndGet(14_999L);
            assertTrue(engine.shouldSuppressDisconnectSave(playerId), "Suppression should remain active within 15s window");

            clock.addAndGet(2L);
            assertFalse(engine.shouldSuppressDisconnectSave(playerId), "Suppression should expire after 15s TTL");
        }
    }

    @Test
    void scoreboardSyncBridgeReplicatesDeltasOver0x1BAndCleansUpOnClose() throws Exception {
        final AtomicLong clock = new AtomicLong(50_000L);
        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";

        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();
        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (GoldLeafShardEngine engineA = new GoldLeafShardEngine(cfgA, new GoldLeafShardLeaseTable("shard-a"), transportA, new LcaResidencyManager(64), clock::get);
             GoldLeafShardEngine engineB = new GoldLeafShardEngine(cfgB, new GoldLeafShardLeaseTable("shard-b"), transportB, new LcaResidencyManager(64), clock::get)) {
            refA.set(engineA);
            refB.set(engineB);

            final GoldLeafShardStateService serviceA = new GoldLeafShardStateService(clock::get);
            final GoldLeafShardStateService serviceB = new GoldLeafShardStateService(clock::get);
            serviceA.attachEngine(engineA);
            serviceB.attachEngine(engineB);

            final List<ShardStateService.RegistrationHandle> builtIns = BuiltInShardingDataContributors.registerAll(serviceA);
            assertEquals(4, builtIns.size());
            assertTrue(serviceA.registeredContributorIds().contains(BuiltInShardingDataContributors.ADVANCEMENTS_STATS_ID));
            assertTrue(serviceA.registeredContributorIds().contains(BuiltInShardingDataContributors.VANILLA_COMPANIONS_ID));
            assertTrue(serviceA.registeredContributorIds().contains(BuiltInShardingDataContributors.HUD_SUBSCRIPTION_ID));
            assertTrue(serviceA.registeredContributorIds().contains(BuiltInShardingDataContributors.TRANSIENT_PLAYER_STATE_ID));

            final List<Runnable> dispatchedTasks = new CopyOnWriteArrayList<>();
            try (BuiltInScoreboardSyncBridge bridgeA = new BuiltInScoreboardSyncBridge(serviceA, () -> null, Runnable::run);
                 BuiltInScoreboardSyncBridge bridgeB = new BuiltInScoreboardSyncBridge(
                     serviceB,
                     () -> null,
                     task -> {
                         dispatchedTasks.add(task);
                         task.run();
                     }
                 )) {
                bridgeA.onTeamAdded("blue");
                bridgeA.onScoreChanged("Alice", "points", 42);

                assertEquals(2, dispatchedTasks.size(), "shard-b should receive both 0x1B scoreboard deltas");
                final ShardStateService.SharedStateEntry scoreEntry = serviceB.getSharedState(
                    BuiltInScoreboardSyncBridge.NAMESPACE,
                    "score:points:Alice"
                );
                assertNotNull(scoreEntry);
                assertEquals("shard-a", scoreEntry.originShardId());
                assertEquals(BuiltInScoreboardSyncBridge.OP_SCORE_SET, scoreEntry.payload()[0]);
            }

            final int removed = serviceA.unregisterAllForOwner(BuiltInShardingDataContributors.OWNER_ID);
            assertEquals(4, removed);
            assertTrue(serviceA.registeredContributorIds().isEmpty());
        }
    }

    @Test
    void borderHysteresisDeadbandHoldsNearSeamAndTriggersPastThreshold() {
        final GoldLeafShardLeaseTable leases = new GoldLeafShardLeaseTable("shard-a");
        leases.setHandoffHysteresisBlocks(32);
        // Remote section (1,0) covers x in [256, 512), z in [0, 256) at regionShift=4.
        leases.applyRemoteLease(new RegionShardFence.RegionLeaseRecord("minecraft:overworld", 1, 0, "shard-b", 1L, 0L));

        // 16 blocks past west seam (x=256) -> held
        assertFalse(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 272.0D, 64.0D, 4));
        // 16 blocks past north seam (z=0) -> held
        assertFalse(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 320.0D, 16.0D, 4));
        // 16 blocks from east seam (x=512) -> held
        assertFalse(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 500.0D, 64.0D, 4));
        // 16 blocks from south seam (z=256) -> held
        assertFalse(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 320.0D, 240.0D, 4));

        // >= 32 blocks past all cardinal seams -> triggers handoff
        assertTrue(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 288.0D, 32.0D, 4));
        assertTrue(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 384.0D, 128.0D, 4));

        // If east neighbor (2,0) is ALSO owned by shard-b, east edge x=512 is NOT a seam -> triggers even at x=510
        leases.applyRemoteLease(new RegionShardFence.RegionLeaseRecord("minecraft:overworld", 2, 0, "shard-b", 1L, 0L));
        assertTrue(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 510.0D, 64.0D, 4));

        // Disabling hysteresis (0) triggers immediately 1 block past seam
        leases.setHandoffHysteresisBlocks(0);
        assertTrue(leases.shouldTriggerHandoffForWorld("minecraft:overworld", 1, 0, 257.0D, 1.0D, 4));
    }

    @Test
    void oversizedPlayerStateSnapshotAutoCompressesAndTransfersOver0x15() throws Exception {
        // Build a large repetitive NBT tag (> 48 KiB raw) simulating shulker boxes / custom items.
        final CompoundTag largeTag = new CompoundTag();
        largeTag.putDouble("Health", 18.5D);
        for (int i = 0; i < 600; i++) {
            largeTag.putString("shulker_slot_" + i, "minecraft:diamond_pickaxe{Enchantments:[{id:efficiency,lvl:5}]}_" + i);
        }

        final byte[] encoded = PlayerStateDictionaryCodec.encode(largeTag);
        assertEquals(
            PlayerStateDictionaryCodec.CODEC_GZIP_FALLBACK,
            encoded[0],
            "Snapshots > 32 KiB should automatically fall back to CODEC_GZIP_FALLBACK (0x02)"
        );
        assertTrue(encoded.length < 16_384, "GZIP fallback should compress repetitive NBT heavily, got " + encoded.length);
        final CompoundTag decoded = PlayerStateDictionaryCodec.decode(encoded);
        assertEquals(18.5D, decoded.getDoubleOr("Health", 0.0D), 0.001D);
        assertEquals(largeTag.getStringOr("shulker_slot_599", ""), decoded.getStringOr("shulker_slot_599", ""));

        // Also verify payloads above the old 153,600 B cap (e.g., 200,000 B) transfer cleanly over 0x15/0x16.
        final AtomicLong clock = new AtomicLong(100_000L);
        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";

        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();
        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (GoldLeafShardEngine engineA = new GoldLeafShardEngine(cfgA, new GoldLeafShardLeaseTable("shard-a"), transportA, new LcaResidencyManager(64), clock::get);
             GoldLeafShardEngine engineB = new GoldLeafShardEngine(cfgB, new GoldLeafShardLeaseTable("shard-b"), transportB, new LcaResidencyManager(64), clock::get)) {
            refA.set(engineA);
            refB.set(engineB);

            final byte[] largePayload = new byte[200_000];
            for (int i = 0; i < largePayload.length; i++) {
                largePayload[i] = (byte) ((i * 31) ^ (i >>> 8));
            }
            final UUID playerId = UUID.randomUUID();
            engineA.onPlayerStateSnapshotReady(null, playerId, "shard-b", largePayload);
            final byte[] received = engineB.consumePendingPlayerState(playerId);
            assertNotNull(received, "200 KiB payload should reassemble cleanly under raised 512-fragment ceiling");
            assertEquals(largePayload.length, received.length);
            assertEquals(largePayload[199_999], received[199_999]);
        }
    }

    @Test
    void pendingCompanionDiscardExpiresSafelyOnAbortedHandoff() {
        BuiltInShardingDataContributors.clearPendingCompanionDiscards();
        final UUID playerId = UUID.randomUUID();
        // Record an already-expired pending discard (simulating an aborted handoff past the 15s TTL).
        BuiltInShardingDataContributors.recordPendingCompanionDiscard(playerId, List.of(), System.currentTimeMillis() - 20_000L);
        assertEquals(1, BuiltInShardingDataContributors.pendingCompanionDiscardCount());
        assertEquals(0, BuiltInShardingDataContributors.discardPendingCompanionsOnHandoffDisconnect(playerId));
        assertEquals(0, BuiltInShardingDataContributors.pendingCompanionDiscardCount());
    }

    @Test
    void hudSubscriptionRoundTripsAcrossHandoff() {
        final GoldLeafShardStateService service = new GoldLeafShardStateService(System::currentTimeMillis);
        BuiltInShardingDataContributors.registerAll(service);
        final UUID playerId = UUID.randomUUID();
        final dev.leafcraft.goldleaf.diagnostics.RegionHealthSnapshot snapshot =
            dev.leafcraft.goldleaf.diagnostics.RegionHealthSnapshot.global();
        try {
            snapshot.setHudEnabled(playerId, true);
            assertTrue(snapshot.isHudSubscribed(playerId));
            final CompoundTag snapshotTag = new CompoundTag();
            final int captured = service.capturePlayerContributions(playerId, "minecraft:overworld", "shard-b", snapshotTag);
            assertEquals(1, captured, "HUD subscription contributor should serialize into 0x15 snapshot");

            snapshot.setHudEnabled(playerId, false);
            assertFalse(snapshot.isHudSubscribed(playerId));

            final int applied = service.applyPlayerContributions(playerId, "minecraft:overworld", snapshotTag);
            assertEquals(1, applied);
            assertTrue(snapshot.isHudSubscribed(playerId), "HUD opt-in should be restored on arrival shard");
        } finally {
            snapshot.setHudEnabled(playerId, false);
            service.unregisterAllForOwner(BuiltInShardingDataContributors.OWNER_ID);
        }
    }
}
