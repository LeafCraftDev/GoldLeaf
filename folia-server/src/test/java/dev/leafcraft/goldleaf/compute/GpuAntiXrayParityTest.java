package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.network.LcaAntiXrayFastPath;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class GpuAntiXrayParityTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        GpuAntiXrayCoordinator.shutdownPool();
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

    private static List<GpuAntiXrayCoordinator.SectionInput> buildSections(
        final int count,
        final boolean withHalo,
        final long seed
    ) {
        final Random rng = new Random(seed);
        final List<GpuAntiXrayCoordinator.SectionInput> list = new ArrayList<>(count);
        for (int s = 0; s < count; s++) {
            final int[] ids = new int[4096];
            for (int i = 0; i < 4096; i++) {
                final int r = rng.nextInt(100);
                if (r < 12) {
                    ids[i] = 0; // air
                } else if (r < 20) {
                    ids[i] = (r & 1) == 0 ? 3 : 4; // hidden ores
                } else {
                    ids[i] = (r & 1) == 0 ? 1 : 2; // stone / deepslate
                }
            }
            byte[] halo = null;
            if (withHalo) {
                halo = new byte[GpuAntiXrayCoordinator.HALO_BYTES_PER_SECTION];
                for (int h = 0; h < halo.length; h++) {
                    halo[h] = (byte) (rng.nextInt(10) < 8 ? 1 : 0);
                }
            }
            list.add(new GpuAntiXrayCoordinator.SectionInput(ids, halo));
        }
        return list;
    }

    @Test
    void mode1AndMode2MatchCpuBitForBitWithAndWithoutBorderHalo() {
        final boolean[] opaqueMask = new boolean[16];
        final boolean[] hiddenMask = new boolean[16];
        opaqueMask[1] = true;
        opaqueMask[2] = true;
        opaqueMask[3] = true;
        opaqueMask[4] = true;
        hiddenMask[3] = true;
        hiddenMask[4] = true;
        final int[] mode1Repl = new int[] { 1 };
        final int[] mode2Repl = new int[] { 1, 2, 3, 4, 5 };

        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("antixray-test", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            for (final boolean useHalo : new boolean[] { false, true }) {
                final List<GpuAntiXrayCoordinator.SectionInput> sections = buildSections(16, useHalo, useHalo ? 77L : 42L);
                for (final int mode : new int[] { 1, 2 }) {
                    final int[] repl = mode == 1 ? mode1Repl : mode2Repl;
                    final GpuAntiXrayCoordinator.BatchOutcome gpuOut = GpuAntiXrayCoordinator.obfuscateBatch(
                        sections, mode, hiddenMask, opaqueMask, repl, false,
                        service, arbiter, cb, 16, now
                    );
                    if (service.isGpuAvailable()) {
                        assertTrue(gpuOut.executedOnGpu(), "expected GPU execution for 16-section batch");
                    }
                    final GpuAntiXrayCoordinator.BatchOutcome cpuOut = GpuAntiXrayCoordinator.obfuscateBatch(
                        sections, mode, hiddenMask, opaqueMask, repl, false,
                        null, arbiter, cb, 16, now
                    );
                    assertFalse(cpuOut.executedOnGpu());
                    assertEquals(sections.size(), gpuOut.obfuscatedSections().length);
                    for (int s = 0; s < sections.size(); s++) {
                        assertArrayEquals(
                            cpuOut.obfuscatedSections()[s],
                            gpuOut.obfuscatedSections()[s],
                            "GPU vs CPU Anti-Xray mismatch at section " + s + " mode=" + mode + " useHalo=" + useHalo
                        );
                    }
                }
            }
        }
    }

    @Test
    void enforcesBatchThresholdWorldgenPreemptionAndCircuitBreakerFailOpen() {
        final boolean[] opaqueMask = new boolean[8];
        final boolean[] hiddenMask = new boolean[8];
        opaqueMask[1] = true;
        opaqueMask[3] = true;
        hiddenMask[3] = true;
        final int[] repl = new int[] { 1 };

        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("antixray-preempt", 1, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            // Sub-threshold (< 16 sections) spills cleanly to CPU.
            final var small = GpuAntiXrayCoordinator.obfuscateBatch(
                buildSections(4, false, 1L), 1, hiddenMask, opaqueMask, repl, false,
                service, arbiter, cb, 16, now
            );
            assertFalse(small.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD, small.spillReason());
            }

            // Active P1_WORLDGEN preempts P2 Anti-Xray cleanly without stalling.
            try (GoldLeafWorkloadArbiter.Lease wgLease = arbiter.enterWorldgenWave(4096L, now)) {
                final var preempted = GpuAntiXrayCoordinator.obfuscateBatch(
                    buildSections(16, false, 2L), 1, hiddenMask, opaqueMask, repl, false,
                    service, arbiter, cb, 16, now
                );
                assertFalse(preempted.executedOnGpu());
                if (service.isGpuAvailable()) {
                    assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, preempted.spillReason());
                }
            }

            // Open circuit breaker fails open to CPU (S-004).
            cb.recordFailure("injected_opencl_fault", null);
            final var tripped = GpuAntiXrayCoordinator.obfuscateBatch(
                buildSections(16, false, 3L), 1, hiddenMask, opaqueMask, repl, false,
                service, arbiter, cb, 16, now + TimeUnit.SECONDS.toNanos(2)
            );
            assertFalse(tripped.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN, tripped.spillReason());
            }
        }
    }

    @Test
    void gate10BenchmarkGpuVsNativeSimdAntiXray() {
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            if (!service.isGpuAvailable()) {
                return;
            }
            final boolean[] opaqueMask = new boolean[16];
            final boolean[] hiddenMask = new boolean[16];
            opaqueMask[1] = true;
            opaqueMask[2] = true;
            opaqueMask[3] = true;
            opaqueMask[4] = true;
            hiddenMask[3] = true;
            hiddenMask[4] = true;
            final int[] repl = new int[] { 1, 2, 3, 4 };
            final List<GpuAntiXrayCoordinator.SectionInput> batch = buildSections(64, false, 999L);
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("antixray-test", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            // Warmup GPU program compile + JIT.
            for (int i = 0; i < 4; i++) {
                assertTrue(GpuAntiXrayCoordinator.obfuscateBatch(
                    batch, 2, hiddenMask, opaqueMask, repl, false, service, arbiter, cb, 16, now
                ).executedOnGpu());
                GpuAntiXrayCoordinator.obfuscateBatch(
                    batch, 2, hiddenMask, opaqueMask, repl, false, null, arbiter, cb, 16, now
                );
            }

            final int iters = 20;
            final long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                final var res = GpuAntiXrayCoordinator.obfuscateBatch(
                    batch, 2, hiddenMask, opaqueMask, repl, false, service, arbiter, cb, 16, now
                );
                assertTrue(res.executedOnGpu());
            }
            final long gpuNs = System.nanoTime() - t0;

            final long t1 = System.nanoTime();
            final int[] outScratch = new int[4096];
            for (int i = 0; i < iters; i++) {
                for (final var sec : batch) {
                    final long mask = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(sec.blockIds4096(), 0);
                    LcaAntiXrayFastPath.obfuscateEngineMode2(
                        sec.blockIds4096(), outScratch, mask, opaqueMask, repl, false
                    );
                }
            }
            final long cpuNs = System.nanoTime() - t1;
            final double speedup = (double) cpuNs / Math.max(1.0, (double) gpuNs);
            System.out.printf(
                "[Gate10-GpuAntiXray] 64sec x %d mode=2: gpu=%.2fms vs c11_simd=%.2fms => speedup=%.2fx (promote=%s)%n",
                iters, gpuNs / 1_000_000.0, cpuNs / 1_000_000.0, speedup, speedup >= 1.15
            );
        }
    }
}
