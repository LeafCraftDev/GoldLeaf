package dev.leafcraft.goldleaf.canary;

import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.scheduler.ChunkFarmPinEvaluator;
import dev.leafcraft.goldleaf.scheduler.RegionChunkPacer;
import dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure;
import dev.leafcraft.goldleaf.sharding.ShardPlacementPolicy;
import dev.leafcraft.goldleaf.telemetry.ChunkExecutionMask;
import dev.leafcraft.goldleaf.threading.GoldLeafContextualRegionSplitPolicy;
import dev.leafcraft.goldleaf.threading.RegionReadOnlyFanOut;
import io.papermc.paper.spi.ChunkActivityCounters;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic {@code @Tag("Canary")} suite covering high-player anarchy/hub scenarios:
 * 400-player AIMD gen budgets + 1,000-trial randomized integer budget fuzzing, 400x63 Sybil
 * backpressure, 64 idle-hopper / 520-chunk farm sweeps, P1 VRAM capping + P2 anti-starvation,
 * straggler fan-out work stealing, split backoff, and saturated 4x4 super-region placement.
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-027, goldleaf-ADR-033, goldleaf-ADR-038, goldleaf-ADR-053
 * @trace S-002, S-004, S-005
 */
@Tag("Canary")
final class AnarchyCrowdAndBackpressureCanaryTest {

    @Test
    void fourHundredGeneratingPlayersRespectAimdCapAnd1000TrialBudgetFuzzHasZeroOverAllocations() {
        final RegionChunkPacer.RegionGenBudget throttled = RegionChunkPacer.computeRegionGenBudget(
            800L, 400, 0.15D, 14.26D
        );
        assertTrue(throttled.totalBudget() <= 120, "400p at aimdScale=0.15 must stay <= 120, got " + throttled.totalBudget());
        assertEquals(0, throttled.minPerPlayer());

        final Random rng = new Random(20261216L);
        int overBudgetViolations = 0;
        for (int trial = 0; trial < 1_000; trial++) {
            final int n = 1 + rng.nextInt(40);
            final Map<Long, Integer> demands = new LinkedHashMap<>();
            final Map<Long, Double> weights = new LinkedHashMap<>();
            for (int i = 0; i < n; i++) {
                demands.put((long) i, rng.nextInt(16));
                weights.put((long) i, 0.5D + rng.nextDouble() * 50.0D);
            }
            final int totalBudget = rng.nextInt(32);
            final int minPerActive = rng.nextInt(4);
            final Map<Long, Integer> grants = RegionChunkPacer.allocateIntegerBudgets(demands, weights, totalBudget, minPerActive);
            long sum = 0L;
            for (int i = 0; i < n; i++) {
                final int grant = grants.getOrDefault((long) i, 0);
                assertTrue(grant >= 0 && grant <= demands.get((long) i));
                sum += grant;
            }
            if (sum > totalBudget) {
                overBudgetViolations++;
            }
        }
        assertEquals(0, overBudgetViolations, "1,000-trial allocateIntegerBudgets fuzz must have 0 over-budget grants");
    }

    @Test
    void sybil400x63DebtCrowdIsThrottledWhileZeroDebtDiskTravelerStaysExempt() {
        final AdaptiveChunkGenBackpressure bp = AdaptiveChunkGenBackpressure.withHeapOccupancySupplier(() -> 0.30D);
        final long t0 = TimeUnit.SECONDS.toNanos(500L);
        final int sybilCount = 400;
        final UUID[] sybils = new UUID[sybilCount];
        for (int i = 0; i < sybilCount; i++) {
            sybils[i] = UUID.randomUUID();
            bp.recordNewChunkGenerations(sybils[i], 63, t0);
        }
        int throttled = 0;
        for (int i = 0; i < sybilCount; i++) {
            final var decision = bp.evaluate(sybils[i], 10_000, 16L, 10, 15.0D, t0);
            if (decision.backpressureActive() && decision.maxGenerationsThisTick() < 16L) {
                throttled++;
            }
        }
        assertEquals(sybilCount, throttled, "400/400 Sybil players at debt=63 must be throttled under queue saturation");

        final var traveler = bp.evaluate(UUID.randomUUID(), 10_000, 16L, 10, 15.0D, t0);
        assertFalse(traveler.backpressureActive(), "0-debt disk traveler must stay exempt");
        assertEquals(16L, traveler.maxGenerationsThisTick());
    }

    @Test
    void idleHoppersNeverPinEmergencyMsptYieldsIsPinnedAnd520ChunkSweepPreservesActiveFarms() {
        final ChunkFarmPinEvaluator evaluator = new ChunkFarmPinEvaluator();
        for (int i = 0; i < 64; i++) {
            final long k = packChunkKey(i, 0);
            for (int t = 0; t < 3; t++) {
                assertFalse(evaluator.shouldPinChunk(k, 100L + t, 0, 2, 0, ChunkExecutionMask.NONE, 18.0D));
            }
        }
        assertEquals(0, evaluator.pinnedCount(), "64 idle-hopper chunks must pin 0 slots");

        final long farmKey = packChunkKey(500, 500);
        assertFalse(evaluator.shouldPinChunk(farmKey, 120L, 0, 2, 1, ChunkExecutionMask.NONE, 18.0D));
        assertFalse(evaluator.shouldPinChunk(farmKey, 121L, 0, 2, 1, ChunkExecutionMask.NONE, 18.0D));
        assertTrue(evaluator.shouldPinChunk(farmKey, 122L, 0, 2, 1, ChunkExecutionMask.NONE, 18.0D));
        assertTrue(evaluator.isPinned(farmKey, 122L));

        // 49 ms emergency MSPT immediately suppresses both shouldPinChunk and isPinned
        assertFalse(evaluator.shouldPinChunk(farmKey, 123L, 0, 2, 1, ChunkExecutionMask.NONE, 49.0D));
        assertFalse(evaluator.isPinned(farmKey, 123L));
        assertTrue(evaluator.shouldPinChunk(farmKey, 124L, 0, 2, 1, ChunkExecutionMask.NONE, 30.0D));
        assertTrue(evaluator.isPinned(farmKey, 124L));

        // 520-chunk baseline sweep never evicts pinned farm baseline or causes false >256 disqualification
        final ChunkActivityCounters farmCounters = new ChunkActivityCounters();
        for (int i = 0; i < 310; i++) {
            farmCounters.recordHopperTransfer();
        }
        assertEquals(0, evaluator.computeMechanicalOpsDelta(farmKey, 125L, farmCounters));

        final ChunkActivityCounters sweepCounters = new ChunkActivityCounters();
        sweepCounters.recordRedstoneUpdate();
        for (int i = 0; i < 520; i++) {
            evaluator.computeMechanicalOpsDelta(packChunkKey(10_000 + i, 0), 126L + (i / 100), sweepCounters);
        }
        for (int i = 0; i < 5; i++) {
            farmCounters.recordHopperTransfer();
        }
        assertEquals(5, evaluator.computeMechanicalOpsDelta(farmKey, 132L, farmCounters));
    }

    @Test
    void p1WorldgenVramCapP2AntiStarvationFanOutWorkStealingSplitBackoffAndSaturatedPlacement() {
        // 1. GoldLeafWorkloadArbiter: 5 concurrent 64 MiB P1 waves into 100 MiB cap + P2 anti-starvation
        final long cap = 100L * 1024L * 1024L;
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, TimeUnit.MILLISECONDS.toNanos(250L), 60, cap, TimeUnit.MILLISECONDS.toNanos(2L),
            2, 50, false, 16, false, 16, false, 4, true, 4, false, 10_000
        ));
        final long t0 = TimeUnit.SECONDS.toNanos(50L);
        final List<GoldLeafWorkloadArbiter.Lease> p1Leases = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            final var adm = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P1_WORLDGEN, 64L * 1024L * 1024L, 16, 1, null, t0 + i * 1_000L
            );
            if (adm.admittedGpu() && adm.lease() != null) {
                p1Leases.add(adm.lease());
            }
        }
        assertEquals(1, p1Leases.size());
        assertTrue(arbiter.snapshot().activeWorldgenVramBytes() <= cap);
        for (final var l : p1Leases) {
            l.closeAt(t0 + TimeUnit.MILLISECONDS.toNanos(10L));
        }

        long now = t0 + TimeUnit.MILLISECONDS.toNanos(20L);
        int p2Admitted = 0;
        for (int w = 0; w < 24; w++) {
            final var wg = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P1_WORLDGEN, 32L * 1024L * 1024L, 16, 1, null, now
            );
            assertTrue(wg.admittedGpu() && wg.lease() != null);
            wg.lease().closeAt(now + TimeUnit.MILLISECONDS.toNanos(10L));
            now += TimeUnit.MILLISECONDS.toNanos(30L);
            final var p2 = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET, 4L * 1024L * 1024L, 16, 16, null, now
            );
            if (p2.admittedGpu() && p2.lease() != null) {
                p2Admitted++;
                p2.lease().close();
            }
        }
        assertTrue(p2Admitted >= 2, "P2 anti-starvation must admit dispatches under 33 Hz worldgen waves");

        // 2. RegionReadOnlyFanOut: dynamic work-stealing shares front-loaded straggler + bounded await timeout
        final RegionReadOnlyFanOut fanOut = new RegionReadOnlyFanOut(
            true, 10.0D, 5.0D, 4, max -> Math.min(max, 3), () -> 50.0D, () -> 11L
        );
        try {
            final Set<Long> frontThreads = Collections.newSetFromMap(new ConcurrentHashMap<>());
            final boolean[] visited = new boolean[1024];
            assertTrue(fanOut.dispatchRange(1024, 16, (s, e) -> {
                for (int i = s; i < e; i++) {
                    visited[i] = true;
                    if (i < 256) {
                        frontThreads.add(Thread.currentThread().threadId());
                        try {
                            Thread.sleep(0L, 100_000);
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }));
            for (int i = 0; i < visited.length; i++) {
                assertTrue(visited[i]);
            }
            assertTrue(frontThreads.size() >= 2, "Dynamic work-stealing must share front-loaded stragglers across threads");

            final long ownerId = Thread.currentThread().threadId();
            final CountDownLatch releaseHung = new CountDownLatch(1);
            final long start = System.nanoTime();
            try {
                assertFalse(fanOut.dispatchRange(256, 32, (s, e) -> {
                    if (Thread.currentThread().threadId() != ownerId) {
                        try {
                            releaseHung.await(5L, TimeUnit.SECONDS);
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    } else {
                        try {
                            Thread.sleep(10L);
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }));
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2_000L);
            } finally {
                releaseHung.countDown();
            }
        } finally {
            fanOut.shutdown();
        }

        // 3. GoldLeafContextualRegionSplitPolicy: backoff on unsplittable cluster & 4,097 non-wiping eviction
        final GoldLeafContextualRegionSplitPolicy splitPolicy = new GoldLeafContextualRegionSplitPolicy(
            true, 35.0D, 20, max -> 2
        );
        final long splitT0 = TimeUnit.SECONDS.toNanos(500L);
        int allowed = 0;
        for (int i = 0; i < 100; i++) {
            if (splitPolicy.shouldAttemptContextualSplit(null, 777L, 45.0D, splitT0 + TimeUnit.MILLISECONDS.toNanos(i * 10L))) {
                allowed++;
            }
        }
        assertEquals(1, allowed, "Unsplittable region must back off instead of retrying 100x");
        for (long rid = 1L; rid <= 4096L; rid++) {
            splitPolicy.recordRegionSplit(rid, splitT0 + rid);
        }
        splitPolicy.recordRegionSplit(4097L, splitT0 + 5_000L);
        assertEquals(4096, splitPolicy.trackedCooldownCount());
        assertFalse(splitPolicy.shouldAttemptContextualSplit(null, 4000L, 60.0D, splitT0 + TimeUnit.SECONDS.toNanos(10L)));

        // 4. Saturated ShardPlacementPolicy 4x4 super-region routing favors lightly overloaded shard
        final List<ShardPlacementPolicy.ShardCandidate> saturated = List.of(
            new ShardPlacementPolicy.ShardCandidate("shard-heavy", "global", 1_000, 500, 85.0D, true),
            new ShardPlacementPolicy.ShardCandidate("shard-light", "global", 1_000, 110, 42.0D, true)
        );
        int routedLight = 0;
        for (int i = 0; i < 256; i++) {
            final String chosen = ShardPlacementPolicy.selectPrimaryForRegion(
                "minecraft:overworld", i * 4, 0, "global", null, saturated, List.of(), 100, 40.0D
            );
            if ("shard-light".equals(chosen)) {
                routedLight++;
            }
        }
        assertTrue(routedLight >= 180, "Saturated E-HRW must route >=70% away from overloaded shard, got " + routedLight + "/256");
    }

    private static long packChunkKey(final int chunkX, final int chunkZ) {
        return (((long) chunkZ) << 32) | (chunkX & 0xFFFF_FFFFL);
    }
}
