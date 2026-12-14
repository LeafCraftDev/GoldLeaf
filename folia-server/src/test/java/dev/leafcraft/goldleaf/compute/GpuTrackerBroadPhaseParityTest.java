package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.nio.file.Path;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class GpuTrackerBroadPhaseParityTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        GpuTrackerBroadPhaseCoordinator.clearCachedHandleForTest();
    }

    private static GoldLeafComputeServiceImpl newService(final Path cacheDir, final GoldLeafWorkloadArbiter arbiter) {
        final GoldLeafComputeServiceImpl.ComputePolicy policy = new GoldLeafComputeServiceImpl.ComputePolicy(
            true, false, Set.of(), 128L * 1024L * 1024L, 512L * 1024L * 1024L, 6_000_000L, 2
        );
        return new GoldLeafComputeServiceImpl(() -> policy, cacheDir, false, arbiter);
    }

    private static GoldLeafWorkloadArbiter newArbiter() {
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, TimeUnit.MILLISECONDS.toNanos(100), 60, 512L * 1024L * 1024L,
            TimeUnit.MILLISECONDS.toNanos(4), 2, 50,
            true, 8, true, 16, false, 4, true, 2, true, 10_000,
            false, 128, 8192, "cpu",
            false, 35.0, 28.0, 46.0, 32, 4,
            false, "off", 30.0, 24.0, true, 8, 60, ""
        );
        return new GoldLeafWorkloadArbiter(() -> policy);
    }

    private static float[] randomXyzw(final int count, final float span, final float minRange, final float maxRange, final long seed) {
        final Random rng = new Random(seed);
        final float[] arr = new float[count * 4];
        for (int i = 0; i < count; i++) {
            final int o = i * 4;
            arr[o] = (rng.nextFloat() * 2.0f - 1.0f) * span;
            arr[o + 1] = 64.0f + rng.nextFloat() * 32.0f;
            arr[o + 2] = (rng.nextFloat() * 2.0f - 1.0f) * span;
            arr[o + 3] = minRange + rng.nextFloat() * (maxRange - minRange);
        }
        return arr;
    }

    @Test
    void gpuBitsetAndEnterLeaveDeltasMatchCpuBitForBit() {
        final int entities = 500;
        final int players = 250; // 125,000 pairs
        final float[] entT0 = randomXyzw(entities, 160.0f, 32.0f, 80.0f, 101L);
        final float[] plT0 = randomXyzw(players, 160.0f, 64.0f, 128.0f, 202L);

        // Move entities slightly for tick T1 to exercise both enter and leave deltas.
        final float[] entT1 = entT0.clone();
        for (int e = 0; e < entities; e++) {
            entT1[e * 4] += (e % 2 == 0) ? 12.0f : -12.0f;
            entT1[e * 4 + 2] += (e % 3 == 0) ? 9.0f : -9.0f;
        }

        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("tracker-test", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();
            final long ringLeasesBefore = GpuTrackerBroadPhaseCoordinator.totalRingWaveLeases();

            final var gpuT0 = GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                entT0, entities, plT0, players, service, arbiter, cb, 10_000, now
            );
            final var gpuT1 = GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                entT1, entities, plT0, players, service, arbiter, cb, 10_000, now
            );
            if (service.isGpuAvailable()) {
                assertTrue(gpuT0.executedOnGpu());
                assertTrue(gpuT1.executedOnGpu());
                assertTrue(
                    GpuTrackerBroadPhaseCoordinator.totalRingWaveLeases() >= ringLeasesBefore + 2L,
                    "TICKLESS-06: GPU tracker broad-phase dispatches must pin NativeComputeRing AsyncWaveLease"
                );
            }
            assertEquals(0, NativeComputeRing.forCurrentThread().inFlightAsyncLeaseCount(), "S-002: no leaked ring wave leases");
            QsbrReclaimer.drainQuiescentForTests();
            assertEquals(
                QsbrReclaimer.currentEpoch(),
                QsbrReclaimer.cachedSafeEpoch(),
                "S-002: safe QSBR epoch must catch up with zero leaked async wave leases"
            );

            final int[] cpuT0 = GpuTrackerBroadPhaseCoordinator.evaluatePairsCpu(entT0, entities, plT0, players);
            final int[] cpuT1 = GpuTrackerBroadPhaseCoordinator.evaluatePairsCpu(entT1, entities, plT0, players);
            assertArrayEquals(cpuT0, gpuT0.visibilityWords());
            assertArrayEquals(cpuT1, gpuT1.visibilityWords());

            final var gpuDeltas = GpuTrackerBroadPhaseCoordinator.computeVisibilityDeltas(
                gpuT0.visibilityWords(), gpuT1.visibilityWords(), entities, players
            );
            final var cpuDeltas = GpuTrackerBroadPhaseCoordinator.computeVisibilityDeltas(
                cpuT0, cpuT1, entities, players
            );
            assertEquals(cpuDeltas.entered(), gpuDeltas.entered());
            assertEquals(cpuDeltas.left(), gpuDeltas.left());
            assertFalse(gpuDeltas.entered().isEmpty());
            assertFalse(gpuDeltas.left().isEmpty());
        }
    }

    @Test
    void enforcesMinPairsThresholdP0PreemptionAndCircuitBreaker() {
        final float[] ent = randomXyzw(200, 100.0f, 48.0f, 64.0f, 1L);
        final float[] pl = randomXyzw(100, 100.0f, 64.0f, 96.0f, 2L);
        final GoldLeafWorkloadArbiter arbiter = newArbiter();

        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("tracker-preempt", 1, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            // 50 x 50 = 2,500 pairs < 10,000 -> spills to CPU.
            final var small = GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                ent, 50, pl, 50, service, arbiter, cb, 10_000, now
            );
            assertFalse(small.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD, small.spillReason());
            }

            // P0 critical burst preempts P3 tracker broad-phase.
            final var p0 = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P0_CRITICAL_BURST, 4096L, 2, 1, cb, now
            );
            assertTrue(p0.admittedGpu() && p0.lease() != null);
            try (GoldLeafWorkloadArbiter.Lease ignored = p0.lease()) {
                final var preempted = GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                    ent, 200, pl, 100, service, arbiter, cb, 10_000, now
                );
                assertFalse(preempted.executedOnGpu());
                if (service.isGpuAvailable()) {
                    assertEquals(GoldLeafWorkloadArbiter.SpillReason.P0_BURST_PREEMPTED, preempted.spillReason());
                }
            }

            cb.recordFailure("injected_tracker_fault", null);
            final var tripped = GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                ent, 200, pl, 100, service, arbiter, cb, 10_000, now
            );
            assertFalse(tripped.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN, tripped.spillReason());
            }
        }
    }

    @Test
    void gate10BenchmarkGpuVsCpuCrowdedHubBroadPhase() {
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            if (!service.isGpuAvailable()) {
                return;
            }
            final int entities = 2000;
            final int players = 500; // 1,000,000 crowded-hub entity x player pairs
            final float[] ent = randomXyzw(entities, 256.0f, 48.0f, 80.0f, 555L);
            final float[] pl = randomXyzw(players, 256.0f, 64.0f, 128.0f, 666L);
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("tracker-test", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            for (int i = 0; i < 4; i++) {
                assertTrue(GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                    ent, entities, pl, players, service, arbiter, cb, 10_000, now
                ).executedOnGpu());
                GpuTrackerBroadPhaseCoordinator.evaluatePairsCpu(ent, entities, pl, players);
            }

            final int iters = 30;
            final long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                assertTrue(GpuTrackerBroadPhaseCoordinator.evaluatePairs(
                    ent, entities, pl, players, service, arbiter, cb, 10_000, now
                ).executedOnGpu());
            }
            final long gpuNs = System.nanoTime() - t0;

            final long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                GpuTrackerBroadPhaseCoordinator.evaluatePairsCpu(ent, entities, pl, players);
            }
            final long cpuNs = System.nanoTime() - t1;
            final double speedup = (double) cpuNs / Math.max(1.0, (double) gpuNs);
            System.out.printf(
                "[Gate10-GpuTracker] %dx%d (%d pairs) x %d: gpu=%.2fms vs cpu=%.2fms => speedup=%.2fx (promote=%s)%n",
                entities, players, entities * players, iters,
                gpuNs / 1_000_000.0, cpuNs / 1_000_000.0, speedup, speedup >= 1.15
            );
        }
    }
}
