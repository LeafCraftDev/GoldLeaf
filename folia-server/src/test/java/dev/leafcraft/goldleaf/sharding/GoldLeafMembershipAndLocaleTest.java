package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for ported {@code LeafShard} capabilities in {@code GoldLeaf}: authenticated
 * {@code 0x1F} cluster membership gossip with dynamic peer wiring ({@code goldleaf-ADR-036} §3.8,
 * A.1.4, A.4) and 4-guard majority-locale lease migration triggering {@code 0x20} Pre-Warm Atomic
 * Cutover ({@code goldleaf-ADR-036} §3.9.5, {@code leafshard-ADR-005}).
 */
class GoldLeafMembershipAndLocaleTest {

    private static GoldLeafConfig.Sharding shardingConfig(
        final String nodeId,
        final String localeGroup,
        final String secret
    ) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.localeGroup = localeGroup;
        cfg.clusterSecret = secret;
        cfg.clockSkewMaxMs = 5_000L;
        cfg.leaseTtlMs = 30_000L;
        cfg.placement.localeMigrationEnabled = true;
        cfg.placement.localeMigrationMajorityRatio = 0.75D;
        cfg.placement.localeMigrationCooldownSec = 60;
        cfg.placement.localeMigrationCombatFreezeMs = 10_000L;
        return cfg;
    }

    @Test
    void clusterMembershipSyncWiresDynamicPeersAndRejectsStaleOrReplayedFrames() throws Exception {
        final AtomicLong clock = new AtomicLong(500_000L);
        final GoldLeafConfig.Sharding cfg = shardingConfig("shard-a", "na-east", "mesh-secret");
        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a", clock::get);
        final GoldLeafShardPeerTransport transport =
            GoldLeafShardPeerTransport.createLoopback("shard-a", Set.of(), (target, bytes) -> {});

        try (GoldLeafShardEngine engine = new GoldLeafShardEngine(
            cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get
        )) {
            final GoldLeafShardPeerTransport.ClusterMembershipSync sync =
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-eu-1",
                    2L,
                    1L,
                    12,
                    500_000L,
                    List.of(
                        new GoldLeafShardPeerTransport.ShardMemberRecord(
                            "shard-a", "na-east", "10.0.0.1", 25565, "10.0.0.1", 25590,
                            1_000, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, 500_000L
                        ),
                        new GoldLeafShardPeerTransport.ShardMemberRecord(
                            "shard-eu-1", "eu-central", "10.0.0.2", 25565, "10.0.0.2", 25591,
                            1_200, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, 500_000L
                        )
                    ),
                    List.of(
                        new GoldLeafShardPeerTransport.ProxyMemberRecord(
                            "proxy-eu-1", "eu-central", "10.0.0.10", 25585, "eu.example.com", 25565,
                            12, GoldLeafShardPeerTransport.MEMBER_STATE_ACTIVE, 500_000L
                        )
                    ),
                    List.of()
                );

            final byte[] wire = GoldLeafShardPeerTransport.encodeClusterMembershipSync(sync, "mesh-secret");
            assertEquals(GoldLeafShardPeerTransport.FRAME_CLUSTER_MEMBERSHIP_SYNC,
                GoldLeafShardPeerTransport.peekFrameType(wire));
            assertThrows(IOException.class,
                () -> GoldLeafShardPeerTransport.decodeClusterMembershipSync(wire, "wrong-secret"));

            engine.onInboundFrame("proxy-eu-1", wire);
            assertEquals(2L, engine.membershipEpoch());
            assertEquals(1L, engine.membershipSyncsReceived());
            assertTrue(transport.peerIds().contains("shard-eu-1"));
            assertTrue(transport.peerIds().contains("proxy-eu-1"));
            assertFalse(transport.peerIds().contains("shard-a"));

            // Replay (same frameSeq=1) rejected fail-closed.
            assertFalse(engine.handleInboundClusterMembershipSync(sync));

            // Stale epoch (1 < 2) rejected fail-closed.
            final GoldLeafShardPeerTransport.ClusterMembershipSync stale =
                new GoldLeafShardPeerTransport.ClusterMembershipSync(
                    "proxy-eu-1", 1L, 2L, 12, 500_000L, List.of(), List.of(), List.of()
                );
            assertFalse(engine.handleInboundClusterMembershipSync(stale));
        }
    }

    @Test
    void majorityLocaleMigrationEnforcesAllFourGuardsAndTriggersCutover() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final GoldLeafConfig.Sharding cfgNa = shardingConfig("shard-na", "na-east", "locale-secret");
        final GoldLeafConfig.Sharding cfgEu = shardingConfig("shard-eu", "eu-central", "locale-secret");

        final GoldLeafShardLeaseTable leaseNa = new GoldLeafShardLeaseTable("shard-na", clock::get);
        final GoldLeafShardLeaseTable leaseEu = new GoldLeafShardLeaseTable("shard-eu", clock::get);

        final AtomicReference<GoldLeafShardEngine> refNa = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refEu = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportNa = GoldLeafShardPeerTransport.createLoopback(
            "shard-na",
            Set.of("shard-eu"),
            (target, frame) -> {
                if ("shard-eu".equals(target) && refEu.get() != null) {
                    refEu.get().onInboundFrame("shard-na", frame);
                }
            }
        );
        final GoldLeafShardPeerTransport transportEu = GoldLeafShardPeerTransport.createLoopback(
            "shard-eu",
            Set.of("shard-na"),
            (target, frame) -> {
                if ("shard-na".equals(target) && refNa.get() != null) {
                    refNa.get().onInboundFrame("shard-eu", frame);
                }
            }
        );

        try (GoldLeafShardEngine engineNa = new GoldLeafShardEngine(
                cfgNa, leaseNa, transportNa, new LcaResidencyManager(64), clock::get
            );
            GoldLeafShardEngine engineEu = new GoldLeafShardEngine(
                cfgEu, leaseEu, transportEu, new LcaResidencyManager(64), clock::get
            )) {
            refNa.set(engineNa);
            refEu.set(engineEu);

            // Exchange heartbeats so shard-na knows shard-eu is healthy in eu-central.
            engineEu.broadcastHeartbeat(10_000, 12_000, 4, 50_000L);
            assertNotNull(engineNa.getPeerHeartbeat("shard-eu"));

            // Acquire section (2, 3) on shard-na.
            leaseNa.tryAcquireLease("minecraft:overworld", 2, 3, "shard-na", 0L, 30_000L);
            final long initialEpoch = leaseNa.getActiveLease("minecraft:overworld", 2, 3).leaseEpoch();

            final UUID p1 = UUID.randomUUID();
            final UUID p2 = UUID.randomUUID();
            final UUID p3 = UUID.randomUUID();
            final UUID p4 = UUID.randomUUID();
            engineNa.recordPlayerLocalePresence("minecraft:overworld", 2, 3, p1, "eu-central");
            engineNa.recordPlayerLocalePresence("minecraft:overworld", 2, 3, p2, "eu-central");
            engineNa.recordPlayerLocalePresence("minecraft:overworld", 2, 3, p3, "na-east");
            engineNa.recordPlayerLocalePresence("minecraft:overworld", 2, 3, p4, "na-east");

            // Guard 1: Static pin suppresses migration.
            engineNa.pinStaticSection("minecraft:overworld", 2, 3, true);
            assertEquals(
                GoldLeafShardEngine.LocaleMigrationStatus.SUPPRESSED_PINNED_STATIC,
                engineNa.evaluateLocaleLeaseMigration("minecraft:overworld", 2, 3, null).status()
            );
            engineNa.pinStaticSection("minecraft:overworld", 2, 3, false);

            // Guard 2: Combat freeze suppresses migration.
            engineNa.recordSectionCombatActivity("minecraft:overworld", 2, 3);
            assertEquals(
                GoldLeafShardEngine.LocaleMigrationStatus.SUPPRESSED_COMBAT_FREEZE,
                engineNa.evaluateLocaleLeaseMigration("minecraft:overworld", 2, 3, null).status()
            );

            // Advance past 10s combat freeze; 2/4 (50%) is below 75% majority threshold (Guard 3).
            clock.addAndGet(11_000L);
            assertEquals(
                GoldLeafShardEngine.LocaleMigrationStatus.BELOW_MAJORITY_THRESHOLD,
                engineNa.evaluateLocaleLeaseMigration("minecraft:overworld", 2, 3, null).status()
            );

            // Shift to 3/4 (75%) eu-central -> enters cooldown window (Guard 4).
            engineNa.recordPlayerLocalePresence("minecraft:overworld", 2, 3, p3, "eu-central");
            final var pendingDecision =
                engineNa.evaluateLocaleLeaseMigration("minecraft:overworld", 2, 3, null);
            assertEquals(GoldLeafShardEngine.LocaleMigrationStatus.COOLDOWN_PENDING, pendingDecision.status());
            assertNull(pendingDecision.transferId());

            // Advance 61s past cooldown -> initiates 0x20 Pre-Warm Atomic Cutover to shard-eu!
            clock.addAndGet(61_000L);
            // Refresh lease so it is unexpired after clock advance.
            leaseNa.tryAcquireLease("minecraft:overworld", 2, 3, "shard-na", initialEpoch, 30_000L);
            final long epochBeforeTransfer = leaseNa.getActiveLease("minecraft:overworld", 2, 3).leaseEpoch();

            final var migratedDecision =
                engineNa.evaluateLocaleLeaseMigration("minecraft:overworld", 2, 3, null);
            assertEquals(GoldLeafShardEngine.LocaleMigrationStatus.TRANSFER_INITIATED, migratedDecision.status());
            assertEquals("shard-eu", migratedDecision.targetShardId());
            assertEquals("eu-central", migratedDecision.dominantLocaleGroup());
            assertNotNull(migratedDecision.transferId());

            // Verify 0x20 cutover completed end-to-end and transferred lease with epoch + 1.
            assertEquals(1L, engineNa.leaseTransfersCompleted());
            final var newLeaseOnEu = leaseEu.getActiveLease("minecraft:overworld", 2, 3);
            assertNotNull(newLeaseOnEu);
            assertEquals("shard-eu", newLeaseOnEu.ownerShardId());
            assertEquals(epochBeforeTransfer + 1L, newLeaseOnEu.leaseEpoch());
            assertTrue(newLeaseOnEu.leaseEpoch() > initialEpoch);
        }
    }

    @Test
    void configRejectsJoinWithoutClusterSecretFailClosed() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.sharding.enabled = true;
        cfg.sharding.join.add("10.0.0.10:25585");
        cfg.sharding.clusterSecret = "";
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.sharding.clusterSecret = "valid-secret";
        cfg.sharding.placement.localeMigrationMajorityRatio = 0.40D;
        assertThrows(ConfigurateException.class, cfg::validate);
    }
}
