package dev.leafcraft.goldleaf.sharding;

import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic Gate 1 unit and state-machine fuzz tests for {@link GoldLeafShardLeaseTable}
 * covering equal-epoch partition-heal convergence, expired-remote lease rejection, expiry epoch
 * watermark monotonicity, and clock-seeded restart fencing ({@code goldleaf-ADR-001},
 * {@code S-004}).
 *
 * @governedBy goldleaf-ADR-001
 * @trace S-004
 */
class GoldLeafShardLeaseTableTest {

    private static final String WORLD = "minecraft:overworld";

    @Test
    void equalEpochPartitionConflictConvergesDeterministicallyByOwnerOrder() {
        final AtomicLong clock = new AtomicLong(10_000L);
        final GoldLeafShardLeaseTable shardA = new GoldLeafShardLeaseTable("shard-a", clock::get);
        final GoldLeafShardLeaseTable shardB = new GoldLeafShardLeaseTable("shard-b", clock::get);

        // Both sides independently acquire epoch 1 during a network partition
        final RegionShardFence.RegionLeaseRecord leaseA = shardA.tryAcquireLease(WORLD, 0, 0, "shard-a", 0L, 5_000L);
        final RegionShardFence.RegionLeaseRecord leaseB = shardB.tryAcquireLease(WORLD, 0, 0, "shard-b", 0L, 5_000L);
        assertNotNull(leaseA);
        assertNotNull(leaseB);
        assertEquals(1L, leaseA.leaseEpoch());
        assertEquals(1L, leaseB.leaseEpoch());

        // Partition heals: mutual gossip in both directions must converge to lexicographically smaller owner ("shard-a")
        assertFalse(shardA.applyRemoteLease(leaseB), "Lexicographically larger equal-epoch owner must not displace shard-a");
        assertTrue(shardB.applyRemoteLease(leaseA), "Lexicographically smaller equal-epoch owner must displace shard-b");

        final RegionShardFence.RegionLeaseRecord resolvedA = shardA.getActiveLease(WORLD, 0, 0);
        final RegionShardFence.RegionLeaseRecord resolvedB = shardB.getActiveLease(WORLD, 0, 0);
        assertNotNull(resolvedA);
        assertNotNull(resolvedB);
        assertEquals("shard-a", resolvedA.ownerShardId());
        assertEquals("shard-a", resolvedB.ownerShardId());
        assertEquals(resolvedA.leaseEpoch(), resolvedB.leaseEpoch());
    }

    @Test
    void expiredRemoteLeaseNeverDisplacesActiveLocalLeaseAndSameOwnerExtendsExpiry() {
        final AtomicLong clock = new AtomicLong(10_000L);
        final GoldLeafShardLeaseTable table = new GoldLeafShardLeaseTable("shard-b", clock::get);

        final RegionShardFence.RegionLeaseRecord local = table.tryAcquireLease(WORLD, 2, 3, "shard-b", 0L, 5_000L);
        assertNotNull(local);

        // Already-expired remote lease with higher epoch must be rejected while local lease is active
        final RegionShardFence.RegionLeaseRecord expiredRemote = new RegionShardFence.RegionLeaseRecord(
            WORLD, 2, 3, "shard-a", local.leaseEpoch() + 10L, clock.get() - 1L
        );
        assertFalse(table.applyRemoteLease(expiredRemote), "Expired remote lease must not displace active local lease");
        final RegionShardFence.RegionLeaseRecord stillLocal = table.getActiveLease(WORLD, 2, 3);
        assertNotNull(stillLocal);
        assertEquals("shard-b", stillLocal.ownerShardId());

        // Same-owner equal-epoch record with greater expiry extends lease
        final RegionShardFence.RegionLeaseRecord extended = new RegionShardFence.RegionLeaseRecord(
            WORLD, 2, 3, "shard-b", local.leaseEpoch(), local.expiresAtMillis() + 3_000L
        );
        assertTrue(table.applyRemoteLease(extended), "Same-owner equal-epoch renewal with longer expiry must apply");
        final RegionShardFence.RegionLeaseRecord updated = table.getActiveLease(WORLD, 2, 3);
        assertNotNull(updated);
        assertEquals(local.expiresAtMillis() + 3_000L, updated.expiresAtMillis());
    }

    @Test
    void threeShardPartitionClockSkewAndGcPauseFuzzerHasZeroEqualEpochSplitBrains() {
        final Random rng = new Random(20261216L);
        final long baseTime = 1_000_000L;
        final long[] clocks = new long[] {baseTime, baseTime + 75L, baseTime - 90L};
        final String[] ids = new String[] {"shard-0", "shard-1", "shard-2"};
        final GoldLeafShardLeaseTable[] tables = new GoldLeafShardLeaseTable[3];
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            tables[i] = new GoldLeafShardLeaseTable(ids[i], () -> clocks[idx]);
        }

        int splitBrains = 0;
        for (int step = 0; step < 10_000; step++) {
            // Advance clocks with +/- 200ms skew and occasional GC pauses
            final long baseDelta = 250L + rng.nextInt(1_500);
            for (int i = 0; i < 3; i++) {
                final long skew = rng.nextInt(401) - 200;
                final long gcPause = rng.nextInt(50) == 0 ? 4_000L : 0L;
                clocks[i] = Math.max(clocks[i] + 1L, clocks[i] + baseDelta + skew + gcPause);
            }

            // Random local acquisition attempts during partition
            for (int i = 0; i < 3; i++) {
                if (rng.nextInt(3) == 0) {
                    tables[i].tryAcquireLease(WORLD, 0, 0, ids[i], 0L, 3_000L);
                }
            }

            // Periodic partition heal: synchronize clocks and exchange leases pairwise in both directions
            if (step % 5 == 0) {
                final long maxClock = Math.max(clocks[0], Math.max(clocks[1], clocks[2]));
                clocks[0] = maxClock;
                clocks[1] = maxClock;
                clocks[2] = maxClock;

                for (int round = 0; round < 2; round++) {
                    for (int a = 0; a < 3; a++) {
                        final RegionShardFence.RegionLeaseRecord rec = tables[a].getActiveLease(WORLD, 0, 0);
                        if (rec != null) {
                            for (int b = 0; b < 3; b++) {
                                if (a != b) {
                                    tables[b].applyRemoteLease(rec);
                                }
                            }
                        }
                    }
                }

                // After full bidirectional gossip at aligned clock, all active owners MUST agree
                String agreedOwner = null;
                long agreedEpoch = -1L;
                for (int i = 0; i < 3; i++) {
                    final RegionShardFence.RegionLeaseRecord active = tables[i].getActiveLease(WORLD, 0, 0);
                    if (active != null) {
                        if (agreedOwner == null) {
                            agreedOwner = active.ownerShardId();
                            agreedEpoch = active.leaseEpoch();
                        } else if (!agreedOwner.equals(active.ownerShardId()) || agreedEpoch != active.leaseEpoch()) {
                            splitBrains++;
                            break;
                        }
                    }
                }
            }
        }
        assertEquals(0, splitBrains, "Healed partition gossip must leave zero permanent split-brains");
    }

    @Test
    void expiredLeaseWatermarkAndClockSeededRestartFloorPreventEpochCollisions() {
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final GoldLeafShardLeaseTable preCrash = new GoldLeafShardLeaseTable(
            "shard-a",
            clock::get,
            GoldLeafShardLeaseTable.computeWallClockEpochFloor(clock::get)
        );
        final RegionShardFence.RegionLeaseRecord first = preCrash.tryAcquireLease(WORLD, 4, 5, "shard-a", 0L, 2_000L);
        assertNotNull(first);
        final RegionShardFence.RegionLeaseRecord renewed = preCrash.tryAcquireLease(WORLD, 4, 5, "shard-a", first.leaseEpoch(), 2_000L);
        assertNotNull(renewed);
        assertEquals(first.leaseEpoch() + 1L, renewed.leaseEpoch());

        // Expire and purge via getActiveLease -> watermark prevents epoch regression on subsequent acquire
        clock.addAndGet(3_000L);
        assertEquals(null, preCrash.getActiveLease(WORLD, 4, 5));
        final RegionShardFence.RegionLeaseRecord afterExpiry = preCrash.tryAcquireLease(WORLD, 4, 5, "shard-a", 0L, 2_000L);
        assertNotNull(afterExpiry);
        assertTrue(afterExpiry.leaseEpoch() > renewed.leaseEpoch(), "Expired removal must preserve epoch monotonicity");

        // Simulate crash + restart 100ms later with fresh clock-seeded table -> strictly outranks pre-crash epoch
        clock.addAndGet(100L);
        final GoldLeafShardLeaseTable restarted = new GoldLeafShardLeaseTable(
            "shard-a",
            clock::get,
            GoldLeafShardLeaseTable.computeWallClockEpochFloor(clock::get)
        );
        final RegionShardFence.RegionLeaseRecord postRestart = restarted.tryAcquireLease(WORLD, 4, 5, "shard-a", 0L, 2_000L);
        assertNotNull(postRestart);
        assertTrue(
            postRestart.leaseEpoch() > afterExpiry.leaseEpoch(),
            "Clock-seeded restart floor must outrank pre-crash epochs"
        );

        // 1-arg production constructor seeds a positive wall-clock floor automatically
        final GoldLeafShardLeaseTable prod = new GoldLeafShardLeaseTable("prod-shard");
        assertTrue(prod.initialEpochFloor() > 1_000_000_000_000L);
    }

    @Test
    void hysteresisClampingReleaseLeaseConflictRejectionAndWatermarkAccessors() {
        final AtomicLong clock = new AtomicLong(50_000L);
        final GoldLeafShardLeaseTable table = new GoldLeafShardLeaseTable("shard-a", clock::get);
        assertEquals("shard-a", table.localNodeId());
        assertEquals(0L, table.expiredEpochWatermark());

        // Blank nodeId / ownerShardId fail closed
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> new GoldLeafShardLeaseTable("   ", clock::get)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> table.tryAcquireLease(WORLD, 0, 0, " ", 0L, 1_000L)
        );

        // Handoff hysteresis clamps to [0, 128]
        table.setHandoffHysteresisBlocks(-10);
        assertEquals(0, table.handoffHysteresisBlocks());
        table.setHandoffHysteresisBlocks(500);
        assertEquals(128, table.handoffHysteresisBlocks());
        table.setHandoffHysteresisBlocks(32);
        assertEquals(32, table.handoffHysteresisBlocks());

        // Different owner with wrong expectedEpoch is rejected while active
        final RegionShardFence.RegionLeaseRecord lease = table.tryAcquireLease(WORLD, 1, 1, "shard-a", 0L, 5_000L);
        assertNotNull(lease);
        assertEquals(null, table.tryAcquireLease(WORLD, 1, 1, "shard-b", 999L, 5_000L));

        // Same-owner equal-epoch record with shorter or equal expiry is rejected
        final RegionShardFence.RegionLeaseRecord shorter = new RegionShardFence.RegionLeaseRecord(
            WORLD, 1, 1, "shard-a", lease.leaseEpoch(), lease.expiresAtMillis()
        );
        assertFalse(table.applyRemoteLease(shorter));

        // Higher-epoch remote lease supersedes active local lease
        final RegionShardFence.RegionLeaseRecord higher = new RegionShardFence.RegionLeaseRecord(
            WORLD, 1, 1, "shard-z", lease.leaseEpoch() + 5L, clock.get() + 5_000L
        );
        assertTrue(table.applyRemoteLease(higher));
        assertEquals("shard-z", table.getActiveLease(WORLD, 1, 1).ownerShardId());

        // releaseLease requires matching ownerShardId
        assertFalse(table.releaseLease(WORLD, 1, 1, "shard-a"));
        assertTrue(table.releaseLease(WORLD, 1, 1, "shard-z"));
        assertEquals(null, table.getActiveLease(WORLD, 1, 1));
        assertFalse(table.releaseLease(WORLD, 1, 1, "shard-z"));
    }

    @Test
    void handoffHysteresisFourSeamsCrowdOffloadSuppressionMergeFenceAndLocalLeaseListing() {
        final AtomicLong clock = new AtomicLong(100_000L);
        final GoldLeafShardLeaseTable table = new GoldLeafShardLeaseTable("shard-local", clock::get);

        // Local section or unleased section never triggers handoff
        table.tryAcquireLease(WORLD, 0, 0, "shard-local", 0L, 10_000L);
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 0, 0, 128.0D, 128.0D, 4));
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 9, 9, 128.0D, 128.0D, 4));

        // Remote section (1, 1) owned by shard-remote; regionShift = 4 -> sectionBlocks = 256 -> X in [256, 512], Z in [256, 512]
        assertTrue(table.applyRemoteLease(
            new RegionShardFence.RegionLeaseRecord(WORLD, 1, 1, "shard-remote", 1L, clock.get() + 10_000L)
        ));
        assertEquals(2, table.activeLeaseCount());
        assertEquals(1, table.listLocalLeases().size());
        assertTrue(table.isMergeFenced(null, 0, 0, 1, 1));

        // Default hysteresis = 16 blocks on all 4 seams bordering non-remote neighbors
        table.setHandoffHysteresisBlocks(16);
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 256.0D + 15.0D, 384.0D, 4)); // west seam
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 512.0D - 15.0D, 384.0D, 4)); // east seam
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 384.0D, 256.0D + 15.0D, 4)); // north seam
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 384.0D, 512.0D - 15.0D, 4)); // south seam
        assertTrue(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 384.0D, 384.0D, 4));          // interior

        // When west neighbor (0, 1) is owned by same shard-remote, west seam no longer holds handoff
        assertTrue(table.applyRemoteLease(
            new RegionShardFence.RegionLeaseRecord(WORLD, 0, 1, "shard-remote", 1L, clock.get() + 10_000L)
        ));
        assertTrue(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 256.0D + 2.0D, 384.0D, 4));

        // Crowd-offload local active member suppresses handoff
        table.setCrowdOffloadMembershipCheck((w, sx, sz) -> sx == 1 && sz == 1);
        assertFalse(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 384.0D, 384.0D, 4));
        table.setCrowdOffloadMembershipCheck(null);

        // Zero hysteresis triggers immediately even right on the seam
        table.setHandoffHysteresisBlocks(0);
        assertTrue(table.shouldTriggerHandoffForWorld(WORLD, 1, 1, 512.0D - 1.0D, 512.0D - 1.0D, 4));
    }
}
