package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.compute.ComputeService;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for {@link GoldLeafWorkloadArbiter}, {@link DisjointMassExplosionCoordinator},
 * {@code compute.arbiter.*} fail-closed config validation, and {@link GoldLeafComputeServiceImpl}
 * {@code P3} cadence step-down under {@code P1_WORLDGEN} pressure ({@code goldleaf-ADR-027}).
 */
class GoldLeafWorkloadArbiterTest {

    private static GoldLeafWorkloadArbiter.ArbiterPolicy testPolicy(
        final boolean enabled,
        final long quietWindowMs,
        final int steadySharePct,
        final long totalVramBytes,
        final boolean massExplosionEnabled,
        final int massExplosionMinBatch
    ) {
        return new GoldLeafWorkloadArbiter.ArbiterPolicy(
            enabled,
            TimeUnit.MILLISECONDS.toNanos(quietWindowMs),
            steadySharePct,
            totalVramBytes,
            TimeUnit.MILLISECONDS.toNanos(2L),
            2,
            50,
            false,
            16,
            false,
            16,
            false,
            4,
            massExplosionEnabled,
            massExplosionMinBatch,
            false,
            10000
        );
    }

    @Test
    void testConfigArbiterBoundsFailClosed() throws Exception {
        final GoldLeafConfig valid = GoldLeafConfig.defaults();
        valid.validate();

        final GoldLeafConfig badQuiet = GoldLeafConfig.defaults();
        badQuiet.compute.arbiter.worldgenQuietWindowMs = 49;
        assertThrows(ConfigurateException.class, badQuiet::validate);

        final GoldLeafConfig badVramLow = GoldLeafConfig.defaults();
        badVramLow.compute.arbiter.steadyStateMaxVramSharePct = 9;
        assertThrows(ConfigurateException.class, badVramLow::validate);

        final GoldLeafConfig badVramHigh = GoldLeafConfig.defaults();
        badVramHigh.compute.arbiter.steadyStateMaxVramSharePct = 91;
        assertThrows(ConfigurateException.class, badVramHigh::validate);

        final GoldLeafConfig badDispatchMs = GoldLeafConfig.defaults();
        badDispatchMs.compute.arbiter.p2MaxDispatchMs = 11;
        assertThrows(ConfigurateException.class, badDispatchMs::validate);

        final GoldLeafConfig badLendPct = GoldLeafConfig.defaults();
        badLendPct.compute.arbiter.pacerMaxLendPct = 81;
        assertThrows(ConfigurateException.class, badLendPct::validate);

        final GoldLeafConfig badBatch = GoldLeafConfig.defaults();
        badBatch.compute.arbiter.massExplosionMinBatch = 0;
        assertThrows(ConfigurateException.class, badBatch::validate);
    }

    @Test
    void testPriorityPreemptionAndQuietWindowGating() {
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            testPolicy(true, 250L, 60, 100L * 1024L * 1024L, true, 4)
        );
        final long t0 = TimeUnit.SECONDS.toNanos(10L);

        assertTrue(arbiter.isWorldgenQuiescent(t0));
        assertFalse(arbiter.shouldStepDownP3(t0));

        // Active P1 worldgen preempts P2 and signals P3 step-down
        final GoldLeafWorkloadArbiter.Lease wgLease = arbiter.enterWorldgenWave(32L * 1024L * 1024L, t0);
        assertFalse(arbiter.isWorldgenQuiescent(t0));
        assertTrue(arbiter.shouldStepDownP3(t0));

        final GoldLeafWorkloadArbiter.DispatchAdmission p2WhileWg = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            4L * 1024L * 1024L,
            16,
            16,
            null,
            t0
        );
        assertFalse(p2WhileWg.admittedGpu());
        assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, p2WhileWg.spillReason());

        // P0 critical burst still gets admitted during active P1 worldgen
        final GoldLeafWorkloadArbiter.DispatchAdmission p0WhileWg = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P0_CRITICAL_BURST,
            8L * 1024L * 1024L,
            4,
            4,
            null,
            t0
        );
        assertTrue(p0WhileWg.admittedGpu());
        assertNotNull(p0WhileWg.lease());

        // While P0 is active, P3 is also preempted
        final GoldLeafWorkloadArbiter.DispatchAdmission p3WhileP0 = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P3_PACED_ECOSYSTEM,
            1024L * 1024L,
            1,
            1,
            null,
            t0
        );
        assertFalse(p3WhileP0.admittedGpu());
        assertEquals(GoldLeafWorkloadArbiter.SpillReason.P0_BURST_PREEMPTED, p3WhileP0.spillReason());

        p0WhileWg.lease().close();
        wgLease.closeAt(t0 + TimeUnit.MILLISECONDS.toNanos(10L));

        // Still inside 250ms quiet window -> P2 still spills
        final long tTooSoon = t0 + TimeUnit.MILLISECONDS.toNanos(100L);
        assertFalse(arbiter.isWorldgenQuiescent(tTooSoon));
        final GoldLeafWorkloadArbiter.DispatchAdmission p2TooSoon = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            4L * 1024L * 1024L,
            16,
            16,
            null,
            tTooSoon
        );
        assertFalse(p2TooSoon.admittedGpu());
        assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, p2TooSoon.spillReason());

        // After quiet window -> P2 is admitted cleanly
        final long tQuiet = t0 + TimeUnit.MILLISECONDS.toNanos(300L);
        assertTrue(arbiter.isWorldgenQuiescent(tQuiet));
        assertFalse(arbiter.shouldStepDownP3(tQuiet));

        final GoldLeafWorkloadArbiter.DispatchAdmission p2Quiet = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            4L * 1024L * 1024L,
            16,
            16,
            null,
            tQuiet
        );
        assertTrue(p2Quiet.admittedGpu());
        assertNotNull(p2Quiet.lease());
        p2Quiet.lease().close();
        // Double-close must be idempotent (S-002)
        p2Quiet.lease().close();

        final GoldLeafWorkloadArbiter.ArbiterSnapshot snap = arbiter.snapshot();
        assertEquals(0, snap.activeP0Dispatches());
        assertEquals(0, snap.activeWorldgenWaves());
        assertEquals(0, snap.activeP2Dispatches());
        assertEquals(0L, snap.activeWorldgenVramBytes());
        assertEquals(0L, snap.activeSteadyStateVramBytes());
    }

    @Test
    void testSharedVramBudgetAndConcurrentZeroLeakContention() throws Exception {
        final long totalVram = 100L * 1024L * 1024L;
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            testPolicy(true, 50L, 60, totalVram, true, 4)
        );
        final long t0 = TimeUnit.SECONDS.toNanos(20L);

        // Steady-state share is 60% = 60 MiB; requesting 61 MiB must spill
        final GoldLeafWorkloadArbiter.DispatchAdmission overShare = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            61L * 1024L * 1024L,
            16,
            16,
            null,
            t0
        );
        assertFalse(overShare.admittedGpu());
        assertEquals(GoldLeafWorkloadArbiter.SpillReason.VRAM_BUDGET_EXCEEDED, overShare.spillReason());

        // Concurrent contention stress across P0, P1, P2, P3 must finish with zero leaked leases/VRAM (S-002)
        final int workers = 8;
        final int iterations = 250;
        final ExecutorService pool = Executors.newFixedThreadPool(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<?>> futures = new ArrayList<>();
        try {
            for (int w = 0; w < workers; w++) {
                final int workerId = w;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        final long ts = t0 + TimeUnit.MILLISECONDS.toNanos(100L + i);
                        final GoldLeafWorkloadArbiter.PriorityLane lane = switch ((workerId + i) & 3) {
                            case 0 -> GoldLeafWorkloadArbiter.PriorityLane.P0_CRITICAL_BURST;
                            case 1 -> GoldLeafWorkloadArbiter.PriorityLane.P1_WORLDGEN;
                            case 2 -> GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET;
                            default -> GoldLeafWorkloadArbiter.PriorityLane.P3_PACED_ECOSYSTEM;
                        };
                        final GoldLeafWorkloadArbiter.DispatchAdmission adm = arbiter.tryAcquireGpuDispatch(
                            lane,
                            4L * 1024L * 1024L,
                            16,
                            1,
                            null,
                            ts
                        );
                        if (adm.admittedGpu() && adm.lease() != null) {
                            try (GoldLeafWorkloadArbiter.Lease lease = adm.lease()) {
                                lease.closeAt(ts + 1_000L);
                            }
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (final Future<?> f : futures) {
                f.get(15L, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        final GoldLeafWorkloadArbiter.ArbiterSnapshot snap = arbiter.snapshot();
        assertEquals(0, snap.activeP0Dispatches());
        assertEquals(0, snap.activeWorldgenWaves());
        assertEquals(0, snap.activeP2Dispatches());
        assertEquals(0, snap.activeP3Dispatches());
        assertEquals(0L, snap.activeWorldgenVramBytes());
        assertEquals(0L, snap.activeSteadyStateVramBytes());
    }

    @Test
    void testCircuitBreakerFailOpen() {
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            testPolicy(true, 50L, 60, 64L * 1024L * 1024L, true, 4)
        );
        final OpenClFailureCircuitBreaker breaker = new OpenClFailureCircuitBreaker("test-arbiter");
        for (int i = 0; i < 10 && breaker.state() != OpenClFailureCircuitBreaker.State.OPEN; i++) {
            breaker.recordFailure(-5, "simulated-opencl-oom", null);
        }
        assertEquals(
            OpenClFailureCircuitBreaker.State.OPEN,
            breaker.state(),
            "Circuit breaker must trip after repeated OpenCL failures"
        );

        final GoldLeafWorkloadArbiter.DispatchAdmission adm = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P0_CRITICAL_BURST,
            1024L,
            8,
            4,
            breaker,
            TimeUnit.SECONDS.toNanos(1L)
        );
        assertFalse(adm.admittedGpu());
        assertEquals(GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN, adm.spillReason());
    }

    @Test
    void testPacedSessionStepDownUnderWorldgenPressure(@TempDir final Path tempDir) throws Exception {
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            testPolicy(true, 250L, 60, 64L * 1024L * 1024L, true, 4)
        );
        final GoldLeafComputeServiceImpl.ComputePolicy computePolicy = new GoldLeafComputeServiceImpl.ComputePolicy(
            true,
            false,
            Set.of(),
            16L * 1024L * 1024L,
            64L * 1024L * 1024L,
            20_000_000L,
            2
        );
        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(() -> computePolicy, tempDir, true, arbiter);
             ComputeService.ComputeKernelHandle handle = service.openBuiltInKernel("test-owner", ComputeService.BuiltInKernels.MASS_EXPLOSION_RAYCAST);
             GoldLeafWorkloadArbiter.Lease wgLease = arbiter.enterWorldgenWave(8L * 1024L * 1024L)) {

            final CountDownLatch completedLatch = new CountDownLatch(2);
            final AtomicInteger completedCount = new AtomicInteger();
            try (ComputeService.PacedSession session = handle.startPacedSession(20, res -> {
                completedCount.incrementAndGet();
                completedLatch.countDown();
            })) {
                final float[] resistances = new float[8 * 8 * 8];
                Arrays.fill(resistances, MassExplosionRaycastKernel.AIR_RESISTANCE);
                final MassExplosionRaycastKernel.PackedBatch packed = MassExplosionRaycastKernel.packBatch(
                    8, 8, 8, resistances, List.of(new MassExplosionRaycastKernel.ExplosionSpec(4f, 4f, 4f, 2f, 42))
                );
                final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                    packed.inputBuffer(),
                    packed.inputBytes(),
                    packed.outputBuffer(),
                    packed.outputBytes(),
                    packed.params(),
                    packed.globalWorkItems(),
                    0,
                    true
                );
                session.submitLatest(req);
                Thread.sleep(80L);
                session.submitLatest(req);
                assertTrue(completedLatch.await(5L, TimeUnit.SECONDS), "PacedSession must complete frames");
                assertTrue(
                    session.effectiveHz() < 20,
                    "P3 PacedSession must step down cadence when P1_WORLDGEN is active (effectiveHz=" + session.effectiveHz() + ")"
                );
                assertTrue(arbiter.snapshot().p3StepDownSignals() > 0L);
            }
        }
    }

    @Test
    void testDisjointMassExplosionPartitionAndBitExactParity(@TempDir final Path tempDir) {
        // 4 mutually disjoint explosions + 1 overlapping with explosion #0 -> must split into 2 waves
        final MassExplosionRaycastKernel.ExplosionSpec e0 = new MassExplosionRaycastKernel.ExplosionSpec(10f, 8f, 10f, 4f, 101);
        final MassExplosionRaycastKernel.ExplosionSpec e1 = new MassExplosionRaycastKernel.ExplosionSpec(35f, 8f, 10f, 4f, 102);
        final MassExplosionRaycastKernel.ExplosionSpec e2 = new MassExplosionRaycastKernel.ExplosionSpec(10f, 8f, 35f, 4f, 103);
        final MassExplosionRaycastKernel.ExplosionSpec e3 = new MassExplosionRaycastKernel.ExplosionSpec(35f, 8f, 35f, 4f, 104);
        final MassExplosionRaycastKernel.ExplosionSpec e4OverlapsE0 = new MassExplosionRaycastKernel.ExplosionSpec(14f, 8f, 12f, 4f, 105);

        assertFalse(DisjointMassExplosionCoordinator.conservativeBlastOverlaps(e0, e1));
        assertTrue(DisjointMassExplosionCoordinator.conservativeBlastOverlaps(e0, e4OverlapsE0));

        final List<List<MassExplosionRaycastKernel.ExplosionSpec>> waves =
            DisjointMassExplosionCoordinator.partitionDisjointWaves(List.of(e0, e1, e2, e3, e4OverlapsE0));
        assertEquals(2, waves.size(), "Overlapping 5th explosion must be isolated into a separate wave");
        assertEquals(4, waves.get(0).size());
        assertEquals(1, waves.get(1).size());

        final int sx = 48, sy = 16, sz = 48;
        final float[] resistances = new float[sx * sy * sz];
        Arrays.fill(resistances, MassExplosionRaycastKernel.AIR_RESISTANCE);
        for (int x = 0; x < sx; x++) {
            for (int z = 0; z < sz; z++) {
                resistances[(7 * sz + z) * sx + x] = 0.5f;
                resistances[(8 * sz + z) * sx + x] = ((x + z) % 3 == 0) ? 1.5f : MassExplosionRaycastKernel.AIR_RESISTANCE;
            }
        }

        // Reference CPU execution for wave 0
        final MassExplosionRaycastKernel.PackedBatch refPacked =
            MassExplosionRaycastKernel.packBatch(sx, sy, sz, resistances, waves.get(0));
        final ByteBuffer refOut = ByteBuffer.allocate(refPacked.outputBytes()).order(ByteOrder.LITTLE_ENDIAN);
        MassExplosionRaycastKernel.executeCpu(refPacked.inputBuffer(), null, refOut, refPacked.params(), refPacked.globalWorkItems());
        final int[] expectedWords = new int[refPacked.outputBytes() / Integer.BYTES];
        for (int i = 0; i < expectedWords.length; i++) {
            expectedWords[i] = refOut.getInt(i * Integer.BYTES);
        }

        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            testPolicy(true, 250L, 60, 128L * 1024L * 1024L, true, 4)
        );
        final GoldLeafComputeServiceImpl.ComputePolicy computePolicy = new GoldLeafComputeServiceImpl.ComputePolicy(
            true, false, Set.of(), 32L * 1024L * 1024L, 128L * 1024L * 1024L, 6_000_000L, 2
        );
        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(() -> computePolicy, tempDir, true, arbiter);
             ComputeService.ComputeKernelHandle handle = service.openBuiltInKernel("test-exp", ComputeService.BuiltInKernels.MASS_EXPLOSION_RAYCAST)) {

            // Wave 0 has 4 disjoint explosions >= minBatch(4) -> admitted to arbiter (CPU fallback in forceCpuFallback test)
            final DisjointMassExplosionCoordinator.WaveResult res0 = DisjointMassExplosionCoordinator.executeDisjointWave(
                sx, sy, sz, resistances, waves.get(0), arbiter, service, handle, TimeUnit.SECONDS.toNanos(5L)
            );
            assertArrayEquals(expectedWords, res0.destroyedBitsetWords(), "Wave 0 bitset must be bit-exact vs CPU reference");
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.NONE, res0.spillReason());

            // Wave 1 has 1 explosion < minBatch(4) -> spills directly to CPU with BELOW_BATCH_THRESHOLD
            final DisjointMassExplosionCoordinator.WaveResult res1 = DisjointMassExplosionCoordinator.executeDisjointWave(
                sx, sy, sz, resistances, waves.get(1), arbiter, service, handle, TimeUnit.SECONDS.toNanos(5L)
            );
            assertFalse(res1.dispatchedGpu());
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD, res1.spillReason());
        }
    }

    @Test
    void testGlobalPolicyCacheReusesIdentityAndInvalidatesOnReload(@TempDir final Path tempDir) throws Exception {
        final Path defaultDir = tempDir.resolve("defaults");
        final Path enabledDir = tempDir.resolve("enabled");
        java.nio.file.Files.createDirectories(defaultDir);
        java.nio.file.Files.createDirectories(enabledDir);
        try {
            GoldLeafConfig.init(defaultDir);
            final GoldLeafWorkloadArbiter.ArbiterPolicy first = GoldLeafWorkloadArbiter.global().currentPolicy();
            final GoldLeafWorkloadArbiter.ArbiterPolicy second = GoldLeafWorkloadArbiter.global().currentPolicy();
            assertSame(first, second, "Steady-state currentPolicy() must reuse the cached ArbiterPolicy instance");
            assertFalse(first.entitySlabOffloadEnabled());

            GoldLeafWorkloadArbiter.invalidateGlobalPolicyCache();
            final GoldLeafWorkloadArbiter.ArbiterPolicy rebuilt = GoldLeafWorkloadArbiter.global().currentPolicy();
            assertNotSame(first, rebuilt, "invalidateGlobalPolicyCache() must force a fresh policy snapshot");
            assertEquals(first, rebuilt);

            java.nio.file.Files.writeString(
                enabledDir.resolve(GoldLeafConfig.FILE_NAME),
                """
                entities:
                  gpu-acceleration: true
                """,
                java.nio.charset.StandardCharsets.UTF_8
            );
            GoldLeafConfig.init(enabledDir);
            final GoldLeafWorkloadArbiter.ArbiterPolicy reloaded = GoldLeafWorkloadArbiter.global().currentPolicy();
            assertTrue(reloaded.entitySlabOffloadEnabled(), "GoldLeafConfig.init() must publish updated ArbiterPolicy");
            assertSame(reloaded, GoldLeafWorkloadArbiter.global().currentPolicy());
        } finally {
            GoldLeafConfig.init(defaultDir);
        }
    }

    @Test
    void testP1WorldgenVramBudgetCapAndP2AntiStarvationFairness() {
        final long totalVram = 100L * 1024L * 1024L;
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            testPolicy(true, 250L, 60, totalVram, true, 4)
        );
        final long t0 = TimeUnit.SECONDS.toNanos(50L);

        // 1. 5 concurrent 64 MiB P1_WORLDGEN waves into a 100 MiB total VRAM cap must admit only 1 and spill 4
        final List<GoldLeafWorkloadArbiter.Lease> admittedP1 = new ArrayList<>();
        int vramSpills = 0;
        for (int i = 0; i < 5; i++) {
            final var adm = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P1_WORLDGEN,
                64L * 1024L * 1024L,
                16,
                1,
                null,
                t0 + i * 1_000L
            );
            if (adm.admittedGpu() && adm.lease() != null) {
                admittedP1.add(adm.lease());
            } else if (adm.spillReason() == GoldLeafWorkloadArbiter.SpillReason.VRAM_BUDGET_EXCEEDED) {
                vramSpills++;
            }
        }
        assertEquals(1, admittedP1.size(), "P1_WORLDGEN must enforce maxTotalVramBytes (100 MiB)");
        assertEquals(4, vramSpills, "Excess P1_WORLDGEN waves must spill with VRAM_BUDGET_EXCEEDED");
        assertTrue(arbiter.snapshot().activeWorldgenVramBytes() <= totalVram);
        for (final var lease : admittedP1) {
            lease.closeAt(t0 + TimeUnit.MILLISECONDS.toNanos(10L));
        }

        // 2. Under continuous 33 Hz exploration waves (gap 30 ms < 250 ms quiet window, activeP1 == 0 between waves),
        //    bounded P2 anti-starvation admits periodic P2 dispatches instead of spilling 100% forever.
        long now = t0 + TimeUnit.MILLISECONDS.toNanos(20L);
        int p2AdmittedUnderWaves = 0;
        for (int wave = 0; wave < 24; wave++) {
            final var wg = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P1_WORLDGEN,
                32L * 1024L * 1024L,
                16,
                1,
                null,
                now
            );
            assertTrue(wg.admittedGpu() && wg.lease() != null);
            wg.lease().closeAt(now + TimeUnit.MILLISECONDS.toNanos(10L));
            now += TimeUnit.MILLISECONDS.toNanos(30L);

            final var p2 = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                4L * 1024L * 1024L,
                16,
                16,
                null,
                now
            );
            if (p2.admittedGpu() && p2.lease() != null) {
                p2AdmittedUnderWaves++;
                p2.lease().close();
            }
        }
        assertTrue(p2AdmittedUnderWaves >= 2, "P2 anti-starvation must admit periodic dispatches when activeP1==0, got " + p2AdmittedUnderWaves);
        assertEquals(0L, arbiter.snapshot().activeWorldgenVramBytes());
        assertEquals(0L, arbiter.snapshot().activeSteadyStateVramBytes());
    }

    @Test
    void testArbiterPolicyCompactConstructorValidationGuards() {
        final long validQuiet = TimeUnit.MILLISECONDS.toNanos(50L);
        final long validP2 = TimeUnit.MILLISECONDS.toNanos(1L);
        final long validVram = 1024L * 1024L;
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet - 1L, 50, validVram, validP2, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 9, validVram, validP2, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 91, validVram, validP2, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 50, 0L, validP2, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 50, validVram, validP2 - 1L, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 50, validVram, TimeUnit.MILLISECONDS.toNanos(10L) + 1L, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 50, validVram, validP2, 0, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 50, validVram, validP2, 1, -1, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        assertThrows(IllegalArgumentException.class, () -> new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 50, validVram, validP2, 1, 81, false, 16, false, 16, false, 4, false, 4, false, 100
        ));
        // Exact boundary values succeed cleanly
        final var minBound = new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 10, 1L, validP2, 1, 0, false, 16, false, 16, false, 4, false, 4, false, 100
        );
        final var maxBound = new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, validQuiet, 90, validVram, TimeUnit.MILLISECONDS.toNanos(10L), 1, 80, false, 16, false, 16, false, 4, false, 4, false, 100
        );
        assertEquals(10, minBound.steadyStateMaxVramSharePct());
        assertEquals(90, maxBound.steadyStateMaxVramSharePct());
    }
}
