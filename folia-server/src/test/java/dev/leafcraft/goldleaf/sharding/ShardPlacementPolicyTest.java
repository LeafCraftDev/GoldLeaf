package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for native {@code .lca} {@link ShardPlacementPolicy}, declustered RAID-1 backup
 * selection, off-tick {@code 0x19}/{@code 0x1A} mirror sync, and balanced automatic crash failover
 * ({@code goldleaf-ADR-036} §3.4–§3.6, A.3.1–A.3.3).
 */
final class ShardPlacementPolicyTest {

    private static final String WORLD = "minecraft:overworld";

    @Test
    void ehrwDeterminismProportionalWeightingAndChurnBound() {
        final long h1 = ShardPlacementPolicy.computeEhrwHash64(WORLD, 3, -7, "shard-a");
        final long h2 = ShardPlacementPolicy.computeEhrwHash64(WORLD, 3, -7, "shard-a");
        assertEquals(h1, h2, "E-HRW hash must be deterministic");

        // Guard IEEE-754 u == 1.0 boundary (hash64 = -1L -> all 1s)
        final double maxHashScore = ShardPlacementPolicy.computeEhrwScore(-1L, 1_000);
        assertTrue(Double.isFinite(maxHashScore) && maxHashScore > 0.0D,
            "Max unsigned hash64 must yield finite positive score, got " + maxHashScore);

        // Proportional weighting: weight 3.0 vs 1.0 across 2000 regions -> ~75% vs ~25%
        final List<ShardPlacementPolicy.ShardCandidate> weighted = List.of(
            new ShardPlacementPolicy.ShardCandidate("heavy", "global", 3_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("light", "global", 1_000, 0, 10.0D, true)
        );
        int heavyWins = 0;
        for (int rx = 0; rx < 2_000; rx++) {
            final List<String> picked = ShardPlacementPolicy.selectBackupShards(
                WORLD, rx, 0, "primary", List.of(), List.of(), weighted,
                2, false, false, ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
            );
            assertEquals(1, picked.size());
            if ("heavy".equals(picked.get(0))) {
                heavyWins++;
            }
        }
        assertTrue(heavyWins >= 1_350 && heavyWins <= 1_650,
            "Expected ~75% (1500) heavy wins for 3:1 weight ratio, got " + heavyWins);

        // Minimal O(1/N) churn when 1 shard leaves a 4-node cluster
        final List<ShardPlacementPolicy.ShardCandidate> fourNodes = List.of(
            new ShardPlacementPolicy.ShardCandidate("s1", "global", 1_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("s2", "global", 1_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("s3", "global", 1_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("s4", "global", 1_000, 0, 10.0D, true)
        );
        final List<ShardPlacementPolicy.ShardCandidate> threeNodes = fourNodes.subList(0, 3);
        int unaffectedMoved = 0;
        for (int rx = 0; rx < 400; rx++) {
            final String before = ShardPlacementPolicy.selectPrimaryForRegion(
                WORLD, rx * 4, 0, "global", null, fourNodes, List.of(), 100, 40.0D
            );
            final String after = ShardPlacementPolicy.selectPrimaryForRegion(
                WORLD, rx * 4, 0, "global", null, threeNodes, List.of(), 100, 40.0D
            );
            if (!"s4".equals(before) && !before.equals(after)) {
                unaffectedMoved++;
            }
        }
        assertEquals(0, unaffectedMoved, "E-HRW must never remap regions not owned by the removed shard");
    }

    @Test
    void coarseGridSuperRegionContinuityStaticTerritoryAndAutoWeight() {
        final List<ShardPlacementPolicy.ShardCandidate> candidates = List.of(
            new ShardPlacementPolicy.ShardCandidate("shard-a", "eu-central", 1_000, 5, 12.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-b", "eu-central", 1_000, 5, 12.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-c", "na-east", 1_000, 5, 12.0D, true)
        );

        // All 16 regions inside super-region (0, 0) must map to the exact same primary shard
        final String expected = ShardPlacementPolicy.selectPrimaryForRegion(
            WORLD, 0, 0, "eu-central", null, candidates, List.of(), 100, 40.0D
        );
        assertNotNull(expected);
        assertTrue("shard-a".equals(expected) || "shard-b".equals(expected),
            "Must prefer unsaturated same-locale eu-central shard, got " + expected);
        for (int rx = 0; rx < 4; rx++) {
            for (int rz = 0; rz < 4; rz++) {
                assertEquals(
                    expected,
                    ShardPlacementPolicy.selectPrimaryForRegion(
                        WORLD, rx, rz, "eu-central", null, candidates, List.of(), 100, 40.0D
                    ),
                    "4x4 super-region must keep contiguous primary ownership"
                );
            }
        }

        // Static territory overrides E-HRW when named shard is ACTIVE
        final List<ShardPlacementPolicy.StaticTerritory> territories = List.of(
            new ShardPlacementPolicy.StaticTerritory(WORLD, -1, 1, -1, 1, "shard-c")
        );
        assertEquals(
            "shard-c",
            ShardPlacementPolicy.selectPrimaryForRegion(
                WORLD, 0, 0, "eu-central", null, candidates, territories, 100, 40.0D
            )
        );

        // A.3.3 automatic capacityWeightMilli formula verification
        // 4 cores -> cpuFactor=1.0; 8 GiB -> heapFactor=1.0; 51200 MB -> nvmeFactor=1.0 => 1000
        assertEquals(
            1_000,
            ShardPlacementPolicy.computeAutoCapacityWeightMilli(4, 8L * 1_073_741_824L, 51_200L)
        );
        // Clamping bounds: tiny host -> >= 250, massive host -> <= 16000
        assertEquals(250, ShardPlacementPolicy.computeAutoCapacityWeightMilli(1, 512L * 1_048_576L, 0L));
        assertEquals(16_000, ShardPlacementPolicy.computeAutoCapacityWeightMilli(256, 512L * 1_073_741_824L, 10_000_000L));
    }

    @Test
    void overlapAsReplicaOffloadAsReplicaAndDeclusteredRaid1() {
        final List<ShardPlacementPolicy.ShardCandidate> cluster = List.of(
            new ShardPlacementPolicy.ShardCandidate("shard-a", "global", 1_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-b", "global", 1_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-c", "global", 1_000, 0, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-d", "global", 1_000, 0, 10.0D, true)
        );

        // Priority 1: Offload-as-Replica selects active offload shard even when another neighbor exists
        final List<String> offloadBackup = ShardPlacementPolicy.selectBackupShards(
            WORLD, 10, 10, "shard-a",
            Set.of("shard-b"),
            Set.of("shard-d"),
            cluster,
            2, true, true, ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
        );
        assertEquals(List.of("shard-d"), offloadBackup, "Offload-as-Replica must take priority");

        // Priority 2: Overlap-as-Replica selects adjacent neighbor shard for border regions
        final List<String> borderBackup = ShardPlacementPolicy.selectBackupShards(
            WORLD, 10, 10, "shard-a",
            Set.of("shard-b"),
            List.of(),
            cluster,
            2, true, true, ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
        );
        assertEquals(List.of("shard-b"), borderBackup, "Overlap-as-Replica must reuse adjacent neighbor");

        // Priority 3: Interior declustered RAID-1 spreads shard-a's interior backups across b, c, d
        final Map<String, Integer> backupCounts = new HashMap<>();
        for (int rx = 0; rx < 60; rx++) {
            final List<String> backups = ShardPlacementPolicy.selectBackupShards(
                WORLD, rx, 20, "shard-a",
                List.of(),
                List.of(),
                cluster,
                2, true, true, ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
            );
            assertEquals(1, backups.size());
            assertNotEquals("shard-a", backups.get(0));
            backupCounts.merge(backups.get(0), 1, Integer::sum);
        }
        assertEquals(3, backupCounts.size(), "All 3 surviving shards must receive interior RAID-1 backups");
        for (final int count : backupCounts.values()) {
            assertTrue(count >= 8, "Declustered backup distribution should be balanced, got " + backupCounts);
        }
    }

    @Test
    void declusteredAutomaticCrashFailoverAndOffTickMirrorSync() throws Exception {
        final AtomicLong clock = new AtomicLong(100_000L);
        final List<String> ids = List.of("shard-a", "shard-b", "shard-c", "shard-d");
        final Map<String, GoldLeafShardEngine> engines = new LinkedHashMap<>();
        final Map<String, GoldLeafShardLeaseTable> tables = new LinkedHashMap<>();
        final List<GoldLeafShardPeerTransport> transports = new ArrayList<>();

        try {
            for (final String id : ids) {
                final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
                cfg.enabled = true;
                cfg.nodeId = id;
                cfg.clusterSecret = "test-secret";
                cfg.leaseTtlMs = 5_000L;
                cfg.placement.autoFailoverEnabled = true;
                cfg.placement.heartbeatIntervalMs = 1_000L;
                cfg.placement.heartbeatMissThreshold = 3;
                cfg.placement.replicationFactor = 2;

                final GoldLeafShardLeaseTable table = new GoldLeafShardLeaseTable(id, clock::get);
                final Set<String> peerSet = new java.util.LinkedHashSet<>();
                for (final String peerId : ids) {
                    if (!peerId.equals(id)) {
                        peerSet.add(peerId);
                    }
                }
                final String senderId = id;
                final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
                    id,
                    peerSet,
                    (targetId, bytes) -> {
                        final GoldLeafShardEngine target = engines.get(targetId);
                        if (target != null) {
                            target.onInboundFrame(senderId, bytes);
                        }
                    }
                );
                final GoldLeafShardEngine engine = new GoldLeafShardEngine(
                    cfg, table, transport, new LcaResidencyManager(64), clock::get
                );
                tables.put(id, table);
                transports.add(transport);
                engines.put(id, engine);
            }

            // Exchange initial 0x1D heartbeats so all 4 shards know each other as healthy
            for (final GoldLeafShardEngine engine : engines.values()) {
                engine.broadcastHeartbeat(10_000, 12_000, 5, 100_000L);
            }

            // shard-a acquires 12 interior regions (1 section per region at rx = 10, 14, ..., 54)
            final GoldLeafShardEngine engineA = engines.get("shard-a");
            final List<Integer> regionXs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int rx = 10 + i * 4;
                regionXs.add(rx);
                final int sx = rx << 1; // 16x16 sections -> 2 sections per 32x32 region
                final RegionShardFence.RegionLeaseRecord lease =
                    engineA.claimLocalSectionLease(WORLD, sx, 0);
                assertNotNull(lease);
                assertEquals("shard-a", lease.ownerShardId());
                assertEquals(1L, lease.leaseEpoch());
            }

            // Off-tick RAID-1 mirror sync: each region is synced by exactly 1 designated backup
            int totalSynced = 0;
            for (final String survivorId : List.of("shard-b", "shard-c", "shard-d")) {
                totalSynced += engines.get(survivorId).syncDesignatedBackupRegions(null);
            }
            assertEquals(12, totalSynced, "Exactly 1 designated backup must sync each of the 12 regions");

            // Simulate SIGKILL on shard-a: advance clock past lease TTL (5s) and heartbeat miss (3s),
            // while survivors refresh their own heartbeats.
            clock.addAndGet(6_000L);
            for (final String survivorId : List.of("shard-b", "shard-c", "shard-d")) {
                engines.get(survivorId).broadcastHeartbeat(10_000, 12_000, 5, 100_000L);
            }

            // Each survivor evaluates declustered crash takeover independently
            final Map<String, Integer> promotedBySurvivor = new HashMap<>();
            for (final String survivorId : List.of("shard-b", "shard-c", "shard-d")) {
                final int promoted = engines.get(survivorId).evaluateCrashFailoverTakeovers();
                promotedBySurvivor.put(survivorId, promoted);
            }

            final int totalPromoted = promotedBySurvivor.values().stream().mapToInt(Integer::intValue).sum();
            assertEquals(12, totalPromoted, "All 12 expired regions must be promoted with zero duplicates");
            assertTrue(
                promotedBySurvivor.values().stream().filter(v -> v > 0).count() >= 2,
                "Failover load must spread across multiple survivors, got " + promotedBySurvivor
            );

            // Verify every promoted lease now has epoch 2 on all survivors and rejects stale epoch 1 from shard-a
            for (final int rx : regionXs) {
                final int sx = rx << 1;
                final RegionShardFence.RegionLeaseRecord current = tables.get("shard-b").getActiveLease(WORLD, sx, 0);
                assertNotNull(current);
                assertNotEquals("shard-a", current.ownerShardId());
                assertEquals(2L, current.leaseEpoch(), "Promoted lease must bump epoch to previous + 1");

                // Stale delayed 0x13 from failed shard-a with epoch 1 must be rejected fail-closed (S-004)
                final boolean appliedStale = tables.get("shard-b").applyRemoteLease(
                    new RegionShardFence.RegionLeaseRecord(WORLD, sx, 0, "shard-a", 1L, clock.get() + 60_000L)
                );
                assertFalse(appliedStale, "Stale epoch from failed primary must be rejected fail-closed");
            }
        } finally {
            for (final GoldLeafShardEngine engine : engines.values()) {
                engine.close();
            }
            for (final GoldLeafShardPeerTransport transport : transports) {
                transport.close();
            }
        }
    }

    @Test
    void rebalanceCandidatePrefersContiguousBoundaryAndSeedsIdlePeer() {
        // 3x3 block owned by shard-a at x in [0..2], z in [0..2]; shard-b owns adjacent (3, 1).
        final List<RegionShardFence.RegionLeaseRecord> leases = new ArrayList<>();
        for (int sx = 0; sx <= 2; sx++) {
            for (int sz = 0; sz <= 2; sz++) {
                leases.add(new RegionShardFence.RegionLeaseRecord(WORLD, sx, sz, "shard-a", 1L, 0L));
            }
        }
        leases.add(new RegionShardFence.RegionLeaseRecord(WORLD, 3, 1, "shard-b", 1L, 0L));

        final Map<String, ShardPlacementPolicy.ShardLoadSnapshot> peers = Map.of(
            "shard-b", new ShardPlacementPolicy.ShardLoadSnapshot("shard-b", 5.0D, 1, true)
        );

        // Must pick boundary section (2, 1) touching shard-b, never interior (1, 1) checkerboard split.
        final var boundaryChoice = ShardPlacementPolicy.selectRebalanceCandidate(
            "shard-a", 25.0D, 10, leases, peers, 12.0D, 1.5D, Set.of()
        );
        assertTrue(boundaryChoice.isPresent(), "Expected a contiguous boundary rebalance candidate");
        assertEquals(2, boundaryChoice.get().sectionX());
        assertEquals(1, boundaryChoice.get().sectionZ());
        assertEquals("shard-b", boundaryChoice.get().targetShardId());
        assertTrue(boundaryChoice.get().costReduction() > 0.0D);

        // Below minMsptDelta -> rejected.
        assertTrue(
            ShardPlacementPolicy.selectRebalanceCandidate(
                "shard-a", 15.0D, 10, leases, peers, 12.0D, 1.5D, Set.of()
            ).isEmpty(),
            "MSPT delta 10.0 < minMsptDelta 12.0 must be rejected"
        );

        // Seeding a 0-lease idle peer picks a peripheral corner/edge section (localNeighbors == 2)
        // rather than the interior (1, 1) (localNeighbors == 4).
        final List<RegionShardFence.RegionLeaseRecord> onlyALeases = new ArrayList<>();
        for (int sx = 0; sx <= 2; sx++) {
            for (int sz = 0; sz <= 2; sz++) {
                onlyALeases.add(new RegionShardFence.RegionLeaseRecord(WORLD, sx, sz, "shard-a", 1L, 0L));
            }
        }
        final var seedChoice = ShardPlacementPolicy.selectRebalanceCandidate(
            "shard-a", 25.0D, 10, onlyALeases, peers, 12.0D, 1.5D, Set.of()
        );
        assertTrue(seedChoice.isPresent(), "Expected a peripheral seed candidate for 0-lease idle peer");
        assertFalse(
            seedChoice.get().sectionX() == 1 && seedChoice.get().sectionZ() == 1,
            "Interior section (1,1) must not be chosen over peripheral corner when seeding an idle peer"
        );

        // Excessive seamPerimeterWeight making costReduction <= 0 -> rejected.
        assertTrue(
            ShardPlacementPolicy.selectRebalanceCandidate(
                "shard-a", 20.0D, 2, onlyALeases, peers, 12.0D, 20.0D, Set.of()
            ).isEmpty(),
            "Non-positive costReduction due to seamPerimeterWeight must be rejected"
        );
    }

    @Test
    void saturatedFallbackRoutesStrongMajorityAwayFromHeavilyOverloadedShard() {
        // Both shards exceed soft caps (softPlayerCap=100, msptSoftCeiling=40.0):
        // shard-a is severely overloaded (500p / 85 ms) vs shard-b lightly over cap (110p / 42 ms).
        final List<ShardPlacementPolicy.ShardCandidate> saturatedCluster = List.of(
            new ShardPlacementPolicy.ShardCandidate("shard-a", "global", 1_000, 500, 85.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-b", "global", 1_000, 110, 42.0D, true)
        );
        int routedToLight = 0;
        int routedToHeavy = 0;
        final int totalSuperRegions = 256;
        for (int i = 0; i < totalSuperRegions; i++) {
            final String chosen = ShardPlacementPolicy.selectPrimaryForRegion(
                WORLD, i * 4, 0, "global", null, saturatedCluster, List.of(), 100, 40.0D
            );
            if ("shard-b".equals(chosen)) {
                routedToLight++;
            } else if ("shard-a".equals(chosen)) {
                routedToHeavy++;
            }
        }
        assertEquals(totalSuperRegions, routedToLight + routedToHeavy);
        assertTrue(
            routedToLight >= 180,
            "Inverse-overload weighted E-HRW must route >= 70% of saturated placements to lightly overloaded shard-b, got "
                + routedToLight + "/" + totalSuperRegions + " (heavy=" + routedToHeavy + ")"
        );
    }

    @Test
    void rankCandidatesForRegionAndIsDesignatedBackupEnforceBoundariesAndActiveFiltering() {
        final List<ShardPlacementPolicy.ShardCandidate> mixed = List.of(
            new ShardPlacementPolicy.ShardCandidate("shard-a", "eu", 1_000, 10, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-b", "eu", 1_000, 10, 10.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-dead", "eu", 1_000, 0, 5.0D, false)
        );
        assertTrue(ShardPlacementPolicy.rankCandidatesForRegion(WORLD, 0, 0, null, 2).isEmpty());
        assertTrue(ShardPlacementPolicy.rankCandidatesForRegion(WORLD, 0, 0, List.of(), 2).isEmpty());
        assertTrue(ShardPlacementPolicy.rankCandidatesForRegion(WORLD, 0, 0, mixed, 0).isEmpty());
        final List<String> ranked = ShardPlacementPolicy.rankCandidatesForRegion(WORLD, 2, 3, mixed, 5);
        assertEquals(2, ranked.size());
        assertFalse(ranked.contains("shard-dead"));

        assertFalse(ShardPlacementPolicy.isDesignatedBackup(
            WORLD, 2, 3, "shard-a", "shard-a", List.of(), List.of(), mixed, 2, true, true,
            ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
        ));
        assertFalse(ShardPlacementPolicy.isDesignatedBackup(
            WORLD, 2, 3, "shard-a", " ", List.of(), List.of(), mixed, 2, true, true,
            ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
        ));
        assertTrue(ShardPlacementPolicy.isDesignatedBackup(
            WORLD, 2, 3, "shard-a", "shard-b", List.of(), List.of(), mixed, 2, true, true,
            ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
        ));
        assertFalse(ShardPlacementPolicy.isDesignatedBackup(
            WORLD, 2, 3, "shard-a", "shard-b", List.of(), List.of(), mixed, 1, true, true,
            ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1
        ));
    }
}
