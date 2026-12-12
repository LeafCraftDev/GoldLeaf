package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@code 0x1C} player kinematics codec and {@link CrossShardPlayerReplicaManager}
 * ({@code goldleaf-ADR-001} Stage 4, {@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}).
 */
public final class CrossShardPlayerReplicaTest {

    @Test
    void testKinematicBatchRoundTripAndCrcRejection() throws Exception {
        final UUID playerId = UUID.randomUUID();
        final byte flags = (byte) (GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND
            | GoldLeafShardPeerTransport.KINEMATIC_FLAG_SPRINTING);
        final var entry = new GoldLeafShardPeerTransport.PlayerKinematicEntry(
            playerId,
            "Alice",
            255.75D,
            64.0D,
            12.25D,
            90.5F,
            -12.25F,
            91.0F,
            flags
        );
        final var batch = new GoldLeafShardPeerTransport.PlayerKinematicBatch(
            "shard-a",
            "minecraft:overworld",
            List.of(entry)
        );
        final byte[] encoded = GoldLeafShardPeerTransport.encodePlayerKinematicBatch(batch);
        assertEquals(GoldLeafShardPeerTransport.FRAME_PLAYER_KINEMATICS, GoldLeafShardPeerTransport.peekFrameType(encoded));

        final var decoded = GoldLeafShardPeerTransport.decodePlayerKinematicBatch(encoded);
        assertEquals("shard-a", decoded.originShardId());
        assertEquals("minecraft:overworld", decoded.worldId());
        assertEquals(1, decoded.entries().size());
        final var out = decoded.entries().get(0);
        assertEquals(playerId, out.playerId());
        assertEquals("Alice", out.playerName());
        assertEquals(255.75D, out.x(), 1.0E-6D);
        assertEquals(64.0D, out.y(), 1.0E-6D);
        assertEquals(12.25D, out.z(), 1.0E-6D);
        assertEquals(90.5F, out.yRot(), 1.0E-4F);
        assertEquals(-12.25F, out.xRot(), 1.0E-4F);
        assertEquals(91.0F, out.yHeadRot(), 1.0E-4F);
        assertTrue(out.onGround());
        assertFalse(out.sneaking());
        assertTrue(out.sprinting());
        assertFalse(out.removed());

        // Flip a byte in the body and verify CRC-32C rejects the corrupted frame (S-004).
        final byte[] corrupted = encoded.clone();
        corrupted[corrupted.length - 1] ^= 0x5A;
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.decodePlayerKinematicBatch(corrupted));
    }

    @Test
    void testLoopbackReplicationViewDistanceStaleEvictionAndCombatForward() {
        final AtomicLong clock = new AtomicLong(10_000L);
        final AtomicReference<GoldLeafShardEngine> engineARef = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> engineBRef = new AtomicReference<>();

        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            java.util.Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && engineBRef.get() != null) {
                    engineBRef.get().onInboundFrame("shard-a", bytes);
                }
            }
        );

        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            java.util.Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && engineARef.get() != null) {
                    engineARef.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (GoldLeafShardEngine engineA = new GoldLeafShardEngine(
                cfgA, new GoldLeafShardLeaseTable("shard-a", clock::get), transportA, new LcaResidencyManager(64), clock::get);
            GoldLeafShardEngine engineB = new GoldLeafShardEngine(
                cfgB, new GoldLeafShardLeaseTable("shard-b", clock::get), transportB, new LcaResidencyManager(64), clock::get);
            CrossShardPlayerReplicaManager mgrA = new CrossShardPlayerReplicaManager(engineA, cfgA.visibility, clock::get, false);
            CrossShardPlayerReplicaManager mgrB = new CrossShardPlayerReplicaManager(engineB, cfgB.visibility, clock::get, false)) {
            engineARef.set(engineA);
            engineBRef.set(engineB);

            final UUID aliceId = UUID.randomUUID();
            final UUID bobId = UUID.randomUUID();

            // Record Alice on shard-a (x=250) and Bob on shard-b (x=265 -> 15 blocks apart across seam).
            mgrA.recordLocalSampleForTest(
                "minecraft:overworld",
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(
                    aliceId, "Alice", 250.0D, 64.0D, 10.0D, 0.0F, 0.0F, 0.0F,
                    GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND
                )
            );
            mgrB.recordLocalSampleForTest(
                "minecraft:overworld",
                new GoldLeafShardPeerTransport.PlayerKinematicEntry(
                    bobId, "Bob", 265.0D, 64.0D, 10.0D, 180.0F, 0.0F, 180.0F,
                    GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND
                )
            );

            mgrA.runMaintenanceTick();
            mgrB.runMaintenanceTick();

            final var bobOnA = mgrA.getRemoteSnapshot(bobId);
            final var aliceOnB = mgrB.getRemoteSnapshot(aliceId);
            assertNotNull(bobOnA);
            assertNotNull(aliceOnB);
            assertEquals("shard-b", bobOnA.originShardId());
            assertEquals("shard-a", aliceOnB.originShardId());
            assertTrue(mgrA.isWithinViewDistanceOfAnyLocalPlayer("minecraft:overworld", 265.0D, 10.0D));
            assertFalse(mgrA.isWithinViewDistanceOfAnyLocalPlayer("minecraft:overworld", 600.0D, 10.0D));

            // Forward replica combat damage from shard-a to shard-b via 0x12.
            final AtomicReference<GoldLeafShardPeerTransport.CombatArbitration> receivedCombat = new AtomicReference<>();
            engineB.setCombatListener(receivedCombat::set);
            assertTrue(mgrA.forwardReplicaDamageIntent(null, bobId, aliceId, "shard-b", 6.0F, "player"));
            assertNotNull(receivedCombat.get());
            assertEquals(bobId, receivedCombat.get().victimId());
            assertEquals(aliceId, receivedCombat.get().attackerId());
            assertEquals(6.0F, receivedCombat.get().damage(), 1.0E-4F);

            // Advance clock past REMOTE_STALE_TTL_MS and verify stale snapshot eviction (S-002).
            clock.addAndGet(CrossShardPlayerReplicaManager.REMOTE_STALE_TTL_MS + 100L);
            mgrA.runMaintenanceTick();
            assertNull(mgrA.getRemoteSnapshot(bobId));
            assertEquals(0, mgrA.remoteSnapshotCount());
        }
    }

    @Test
    void testJoiningAndLocalAuthorityGuardsBlockStaleReplicaAndAwaitPendingRemoval() {
        final AtomicLong clock = new AtomicLong(20_000L);
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = "shard-b";
        final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            java.util.Set.of("shard-c"),
            (target, bytes) -> {
            }
        );
        try (GoldLeafShardEngine engine = new GoldLeafShardEngine(
                cfg, new GoldLeafShardLeaseTable("shard-b", clock::get), transport, new LcaResidencyManager(64), clock::get);
            CrossShardPlayerReplicaManager mgr = new CrossShardPlayerReplicaManager(engine, cfg.visibility, clock::get, false)) {
            final UUID playerId = UUID.randomUUID();
            final var staleKinematic = new GoldLeafShardPeerTransport.PlayerKinematicEntry(
                playerId,
                "SeamBouncer",
                516.84D,
                72.0D,
                -8.5D,
                0.0F,
                0.0F,
                0.0F,
                GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND
            );
            final var batch = new GoldLeafShardPeerTransport.PlayerKinematicBatch(
                "shard-c",
                "minecraft:overworld",
                List.of(staleKinematic)
            );

            // 1. While joining guard is active, stale 0x1C kinematics must be rejected.
            mgr.markJoiningPlayerGuard(playerId);
            assertTrue(mgr.hasJoiningPlayerGuard(playerId));
            mgr.onInboundKinematicBatch(batch);
            assertNull(mgr.getRemoteSnapshot(playerId), "Joining guard must suppress stale remote snapshots");

            // 2. After guard release, active local authority (online or mid-teleportAsync) still suppresses replicas.
            mgr.releaseJoiningPlayerGuard(playerId);
            assertFalse(mgr.hasJoiningPlayerGuard(playerId));
            mgr.setLocalAuthorityCheckForTest(id -> playerId.equals(id));
            mgr.onInboundKinematicBatch(batch);
            assertNull(mgr.getRemoteSnapshot(playerId), "Active/mid-teleport local authority must suppress replicas");

            // 3. Once no longer local, kinematics are accepted normally.
            mgr.setLocalAuthorityCheckForTest(id -> false);
            mgr.onInboundKinematicBatch(batch);
            assertNotNull(mgr.getRemoteSnapshot(playerId), "Remote player kinematics should be tracked once non-local");

            // 4. ensureNoCrossRegionReplicaConflict must await tracked pending async removals and clean up map (S-002).
            final java.util.concurrent.CompletableFuture<Void> pendingRemoval = new java.util.concurrent.CompletableFuture<>();
            mgr.trackPendingRemovalForTest(playerId, pendingRemoval);
            assertEquals(1, mgr.pendingReplicaRemovalCount());
            final java.util.concurrent.CompletableFuture<Void> barrier =
                mgr.ensureNoCrossRegionReplicaConflict(null, playerId, new net.minecraft.world.level.ChunkPos(32, -1), 7007);
            assertTrue(mgr.hasJoiningPlayerGuard(playerId));
            assertNull(mgr.getRemoteSnapshot(playerId), "ensureNoCrossRegionReplicaConflict must evict stale remote snapshot");
            assertFalse(barrier.isDone(), "PrepareSpawnTask barrier must wait for in-flight async replica removal");

            pendingRemoval.complete(null);
            assertTrue(barrier.isDone(), "Barrier must complete once async replica removal completes");
            assertEquals(0, mgr.pendingReplicaRemovalCount(), "Completed pending removal must be evicted from map (S-002)");
        }
    }
}
