package dev.leafcraft.goldleaf.canary;

import dev.leafcraft.goldleaf.compat.CausalTicket;
import dev.leafcraft.goldleaf.compat.CompatWaitForGraph;
import dev.leafcraft.goldleaf.lod.GoldLeafLodWireCodec;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable;
import dev.leafcraft.goldleaf.telemetry.GoldLeafMetricsCollector;
import io.github.dailystruggle.metrics.api.MetricsSnapshot;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic {@code @Tag("Canary")} state-machine and codec fuzzer covering 3-shard lease
 * partition/skew/restart convergence, 200-trial 66–80-node acyclic WFG oldest-chain survival,
 * 5,000-payload LOD wire-codec fuzzing, and stale-region expiry + 1m/5m/15m EWMA divergence.
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-044, goldleaf-ADR-052
 * @trace S-002, S-004
 */
@Tag("Canary")
final class PartitionAndCodecFuzzCanaryTest {

    private static final String WORLD = "minecraft:overworld";

    @Test
    void tenThousandStepThreeShardLeasePartitionSkewAndRestartFuzzerHasZeroSplitBrainsOrCollisions() {
        final Random rng = new Random(20261216L);
        final long baseTime = 1_700_000_000_000L;
        final long[] clocks = new long[] {baseTime, baseTime + 75L, baseTime - 90L};
        final String[] ids = new String[] {"shard-0", "shard-1", "shard-2"};
        final GoldLeafShardLeaseTable[] tables = new GoldLeafShardLeaseTable[3];
        final long[] maxObservedPerShard = new long[3];
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            tables[i] = new GoldLeafShardLeaseTable(
                ids[i],
                () -> clocks[idx],
                GoldLeafShardLeaseTable.computeWallClockEpochFloor(() -> clocks[idx])
            );
        }

        int splitBrains = 0;
        int restartCollisions = 0;
        for (int step = 0; step < 10_000; step++) {
            final long baseDelta = 250L + rng.nextInt(1_500);
            for (int i = 0; i < 3; i++) {
                final long skew = rng.nextInt(401) - 200;
                final long gcPause = rng.nextInt(50) == 0 ? 4_000L : 0L;
                clocks[i] = Math.max(clocks[i] + 1L, clocks[i] + baseDelta + skew + gcPause);
            }

            // Periodic simulated crash + clock-seeded restart on a random shard
            if (step > 0 && step % 200 == 0) {
                final int victim = rng.nextInt(3);
                clocks[victim] += 100L;
                tables[victim] = new GoldLeafShardLeaseTable(
                    ids[victim],
                    () -> clocks[victim],
                    GoldLeafShardLeaseTable.computeWallClockEpochFloor(() -> clocks[victim])
                );
                final RegionShardFence.RegionLeaseRecord postRestart =
                    tables[victim].tryAcquireLease(WORLD, 0, 0, ids[victim], 0L, 3_000L);
                if (postRestart != null && postRestart.leaseEpoch() <= maxObservedPerShard[victim]) {
                    restartCollisions++;
                }
                if (postRestart != null) {
                    maxObservedPerShard[victim] = Math.max(maxObservedPerShard[victim], postRestart.leaseEpoch());
                }
            }

            for (int i = 0; i < 3; i++) {
                if (rng.nextInt(3) == 0) {
                    final RegionShardFence.RegionLeaseRecord acquired =
                        tables[i].tryAcquireLease(WORLD, 0, 0, ids[i], 0L, 3_000L);
                    if (acquired != null) {
                        maxObservedPerShard[i] = Math.max(maxObservedPerShard[i], acquired.leaseEpoch());
                    }
                }
            }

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
                String agreedOwner = null;
                long agreedEpoch = -1L;
                for (int i = 0; i < 3; i++) {
                    final RegionShardFence.RegionLeaseRecord active = tables[i].getActiveLease(WORLD, 0, 0);
                    if (active != null) {
                        maxObservedPerShard[i] = Math.max(maxObservedPerShard[i], active.leaseEpoch());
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
        assertEquals(0, splitBrains, "10,000-step 3-shard fuzzer must produce 0 permanent equal-epoch split-brains");
        assertEquals(0, restartCollisions, "Clock-seeded restart floor must produce 0 restart epoch collisions");
    }

    @Test
    void twoHundredTrialAcyclicWfgFuzzerNeverWoundsOldestChain() {
        final Random rng = new Random(20261216L);
        int oldestWounded = 0;
        for (int trial = 0; trial < 200; trial++) {
            final CompatWaitForGraph wfg = new CompatWaitForGraph();
            final int nodeCount = 66 + rng.nextInt(15);
            final long[] chainIds = new long[nodeCount];
            for (int i = 0; i < nodeCount; i++) {
                final long cid = 101L + i;
                final long lamport = 101L + rng.nextInt(10_000);
                chainIds[i] = cid;
                wfg.registerChainTicket(new CausalTicket(cid, 1L, 0L, lamport, 1, "r:" + cid));
            }
            for (int i = 0; i < nodeCount - 1; i++) {
                assertNull(wfg.registerWaitEdgeSync(
                    new CausalTicket(chainIds[i], 1L, 0L, 101L + i, 1, "r:" + chainIds[i]),
                    chainIds[i + 1],
                    "e:" + i
                ));
            }
            final CausalTicket oldest = new CausalTicket(1L, 1L, 0L, 1L, 0, "r:oldest");
            final CompatWaitForGraph.WoundDecision decision = wfg.registerWaitEdgeSync(oldest, chainIds[0], "e:overflow");
            assertNotNull(decision);
            assertTrue(decision.capOverflow());
            if (decision.woundedChainId() == oldest.chainId()) {
                oldestWounded++;
            }
            assertEquals(oldest.chainId(), decision.winnerChainId());
        }
        assertEquals(0, oldestWounded, "200-trial 66-80-node acyclic WFG fuzzer must produce 0 oldest-chain wounds");
    }

    @Test
    void fiveThousandPayloadLodWireCodecFuzzerProducesZeroUnexpectedExceptions() {
        final Random rng = new Random(20261216L);
        int processed = 0;
        for (int i = 0; i < 5_000; i++) {
            final int len = rng.nextInt(256);
            final byte[] payload = new byte[len];
            rng.nextBytes(payload);
            if (len > 0 && (i % 3) != 0) {
                payload[0] = (byte) (1 + rng.nextInt(7));
            }
            GoldLeafLodWireCodec.peekOpcode(payload);
            GoldLeafLodWireCodec.decodeHello(payload);
            GoldLeafLodWireCodec.decodeSessionConfig(payload);
            GoldLeafLodWireCodec.decodeChunkRequestBatch(payload, GoldLeafLodWireCodec.MAX_REQUEST_BATCH_LIMIT);
            GoldLeafLodWireCodec.decodeChunkData(payload);
            GoldLeafLodWireCodec.decodeStatusBatch(payload);
            GoldLeafLodWireCodec.decodeInvalidateBatch(payload);
            GoldLeafLodWireCodec.decodeCancelRequests(payload);
            processed++;
        }
        assertEquals(5_000, processed, "All 5,000 fuzzed LOD wire payloads must decode without throwing");
    }

    @Test
    void deadRegionExpiryAndMultiWindowTpsEwmaDivergenceHoldUnderMetricsCollector() {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final GoldLeafMetricsCollector collector = new GoldLeafMetricsCollector(
            clock::get, GoldLeafMetricsCollector.DEFAULT_MAX_REGION_AGE_MS
        );
        collector.recordRegionSample("dead-1h", 4.0D, 180.0D, 0, 0, 1L, 3_600_000L);
        for (int i = 0; i < 10; i++) {
            collector.recordRegionSample("live-" + i, 20.0D, 8.0D, 5, 0, 10L, 50L);
        }
        final MetricsSnapshot clean = collector.snapshot(400);
        assertEquals(10, clean.foliaRegions.size());
        assertEquals(20.0D, clean.tps1m, 1e-6D);
        assertEquals(8.0D, clean.mspt, 1e-6D);

        for (int s = 1; s <= 60; s++) {
            clock.addAndGet(1_000L);
            collector.recordRegionSample("live-0", 10.0D, 45.0D, 5, 0, 10L + s, 50L);
            for (int i = 1; i < 10; i++) {
                collector.recordRegionSample("live-" + i, 20.0D, 8.0D, 5, 0, 10L + s, 50L);
            }
        }
        final MetricsSnapshot diverged = collector.snapshot(400);
        assertTrue(
            diverged.tps1m < diverged.tps5m && diverged.tps5m < diverged.tps15m,
            "1m < 5m < 15m EWMA windows must strictly diverge under 60s TPS drop: "
                + diverged.tps1m + " / " + diverged.tps5m + " / " + diverged.tps15m
        );
    }
}
