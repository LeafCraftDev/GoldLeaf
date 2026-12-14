package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class GpuPathTypeBakeParityTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        GpuPathTypeBakeCoordinator.shutdownPool();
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

    private static byte[] buildStaticLut() {
        final byte[] lut = new byte[32];
        lut[0] = ChunkEpochPathTypeCache.CODE_OPEN;
        lut[1] = ChunkEpochPathTypeCache.CODE_BLOCKED;
        lut[2] = ChunkEpochPathTypeCache.CODE_LEAVES;
        lut[3] = ChunkEpochPathTypeCache.CODE_FIRE;
        lut[4] = ChunkEpochPathTypeCache.CODE_DAMAGING;
        lut[5] = ChunkEpochPathTypeCache.CODE_DAMAGE_CAUTIOUS;
        lut[6] = ChunkEpochPathTypeCache.CODE_STICKY_HONEY;
        lut[7] = ChunkEpochPathTypeCache.CODE_POWDER_SNOW;
        lut[8] = ChunkEpochPathTypeCache.CODE_COCOA;
        for (int i = 9; i < lut.length; i++) {
            lut[i] = ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE;
        }
        return lut;
    }

    private static List<int[]> buildSections(final int count, final long seed) {
        final Random rng = new Random(seed);
        final List<int[]> sections = new ArrayList<>(count);
        for (int s = 0; s < count; s++) {
            final int[] ids = new int[4096];
            for (int i = 0; i < 4096; i++) {
                ids[i] = rng.nextInt(36); // includes out-of-LUT dynamic fallback IDs 32..35
            }
            sections.add(ids);
        }
        return sections;
    }

    @Test
    void gpuBakedNibblesMatchCpuBitForBitAndIntegrateWithChunkEpochPathTypeCache() {
        final byte[] lut = buildStaticLut();
        final List<int[]> sections = buildSections(16, 12345L);
        final GoldLeafWorkloadArbiter arbiter = newArbiter();

        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("pathtype-test", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();
            final GpuPathTypeBakeCoordinator.BakeOutcome gpuOut = GpuPathTypeBakeCoordinator.bakeBatch(
                sections, lut, service, arbiter, cb, 8, now
            );
            if (service.isGpuAvailable()) {
                assertTrue(gpuOut.executedOnGpu(), "expected GPU execution for 16-section PathType bake");
            }
            final GpuPathTypeBakeCoordinator.BakeOutcome cpuOut = GpuPathTypeBakeCoordinator.bakeBatch(
                sections, lut, null, arbiter, cb, 8, now
            );
            assertFalse(cpuOut.executedOnGpu());
            for (int s = 0; s < sections.size(); s++) {
                assertArrayEquals(cpuOut.packedNibbles2048()[s], gpuOut.packedNibbles2048()[s]);
            }

            // Verify ChunkEpochPathTypeCache honors pre-baked static codes and still bypasses dynamic blocks.
            final ChunkEpochPathTypeCache cache = new ChunkEpochPathTypeCache();
            cache.installPrebakedNibbles(42, gpuOut.packedNibbles2048()[0]);
            final int[] sec0 = sections.get(0);
            final AtomicInteger liveCalls = new AtomicInteger();
            for (int i = 0; i < 4096; i++) {
                final int id = sec0[i];
                final byte expected = (id >= 0 && id < lut.length)
                    ? lut[id]
                    : ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE;
                final byte actual = cache.getOrComputeNibble(42, i, () -> {
                    liveCalls.incrementAndGet();
                    return ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE;
                });
                assertEquals(expected, actual);
            }
            // Live classifier must ONLY have run for dynamic override blocks, never for static codes.
            int dynamicCount = 0;
            for (final int id : sec0) {
                if (id < 0 || id >= lut.length || lut[id] == ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE) {
                    dynamicCount++;
                }
            }
            assertEquals(dynamicCount, liveCalls.get());
        }
    }

    @Test
    void enforcesThresholdPreemptionAndCircuitBreaker() {
        final byte[] lut = buildStaticLut();
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("pathtype-preempt", 1, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            final var small = GpuPathTypeBakeCoordinator.bakeBatch(
                buildSections(4, 1L), lut, service, arbiter, cb, 8, now
            );
            assertFalse(small.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD, small.spillReason());
            }

            try (GoldLeafWorkloadArbiter.Lease wgLease = arbiter.enterWorldgenWave(4096L, now)) {
                final var preempted = GpuPathTypeBakeCoordinator.bakeBatch(
                    buildSections(16, 2L), lut, service, arbiter, cb, 8, now
                );
                assertFalse(preempted.executedOnGpu());
                if (service.isGpuAvailable()) {
                    assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, preempted.spillReason());
                }
            }

            cb.recordFailure("injected_fault", null);
            final var tripped = GpuPathTypeBakeCoordinator.bakeBatch(
                buildSections(16, 3L), lut, service, arbiter, cb, 8, now + TimeUnit.SECONDS.toNanos(2)
            );
            assertFalse(tripped.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN, tripped.spillReason());
            }
        }
    }

    @Test
    void gate10BenchmarkGpuVsCpuPathTypeBake() {
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            if (!service.isGpuAvailable()) {
                return;
            }
            final byte[] lut = buildStaticLut();
            final List<int[]> batch = buildSections(64, 777L);
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker("pathtype-test", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime);
            final long now = System.nanoTime();

            for (int i = 0; i < 4; i++) {
                assertTrue(GpuPathTypeBakeCoordinator.bakeBatch(batch, lut, service, arbiter, cb, 8, now).executedOnGpu());
                GpuPathTypeBakeCoordinator.bakeBatch(batch, lut, null, arbiter, cb, 8, now);
            }

            final int iters = 40;
            final long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                assertTrue(GpuPathTypeBakeCoordinator.bakeBatch(batch, lut, service, arbiter, cb, 8, now).executedOnGpu());
            }
            final long gpuNs = System.nanoTime() - t0;

            final long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                for (final int[] sec : batch) {
                    GpuPathTypeBakeCoordinator.bakeSingleCpu(sec, lut);
                }
            }
            final long cpuNs = System.nanoTime() - t1;
            final double speedup = (double) cpuNs / Math.max(1.0, (double) gpuNs);
            System.out.printf(
                "[Gate10-GpuPathType] 64sec x %d: gpu=%.2fms vs cpu=%.2fms => speedup=%.2fx (promote=%s)%n",
                iters, gpuNs / 1_000_000.0, cpuNs / 1_000_000.0, speedup, speedup >= 1.15
            );
        }
    }
}
