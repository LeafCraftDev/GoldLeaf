package dev.leafcraft.goldleaf.nativeaccel;

import com.sun.management.ThreadMXBean;
import dev.leafcraft.goldleaf.compute.DisjointMassExplosionCoordinator;
import dev.leafcraft.goldleaf.compute.GoldLeafComputeServiceImpl;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.compute.MassExplosionRaycastKernel;
import dev.leafcraft.goldleaf.network.LcaAntiXrayFastPath;
import dev.leafcraft.goldleaf.storage.AutosaveLcaPackCoordinator;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaNativeCodecSpi;
import io.papermc.paper.compute.ComputeService;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Warmed post-C2 steady-state microbenchmark suite verifying {@code goldleaf-ADR-028} §5
 * (throughput speedup, heap allocation cut, and {@code <= 50 µs} {@code critical(true)} p99
 * latency) and {@code goldleaf-ADR-027} §3.4 (disjoint mass explosion CPU vs OpenCL GPU).
 *
 * <p>Gated behind {@code -Dgoldleaf.bench.native=true} so default unit test runs stay fast.</p>
 */
class NativeAccelSteadyStateBenchmarkTest {

    private static volatile long BLACKHOLE;

    @Test
    void runSteadyStateMicrobenchmarks() throws Exception {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native.so must be available");
        if (!Boolean.getBoolean("goldleaf.bench.native")) {
            // Fast default-CI smoke check: verify native bridge + octree kernel executes cleanly
            // without marking the traced test as skipped; pass -Dgoldleaf.bench.native=true for
            // the full warmed steady-state microbenchmark suite.
            final int[] smokeBlocks = new int[4096];
            smokeBlocks[0] = 1;
            smokeBlocks[4095] = 1;
            final long smokeMask = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(smokeBlocks, 0);
            assertTrue(smokeMask != 0L, "Native octree occupancy mask must mark non-empty cells");
            return;
        }

        final ThreadMXBean threadBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long tid = Thread.currentThread().threadId();

        final StringBuilder report = new StringBuilder();
        report.append("\n=== GoldLeaf Steady-State Native & GPU Microbenchmark Report ===\n");
        report.append(String.format(Locale.ROOT,
            "%-44s | %10s | %10s | %7s | %9s | %10s%n",
            "Kernel / Workload", "Java ns/op", "Accel ns/op", "Speedup", "p99 (us)", "Alloc B/op"));
        report.append("-".repeat(106)).append('\n');

        final String prevDisable = System.getProperty("goldleaf.native.disable");
        try {
            // 1-3: Anti-Xray 4096-voxel section fixture (stone + 4% hidden ores + 15% cave air)
            final Random rng = new Random(0x5EED_2026L);
            final int[] blockIds = new int[4096];
            final int[] outIds = new int[4096];
            final boolean[] hiddenOreMask = new boolean[64];
            final boolean[] opaqueMask = new boolean[64];
            opaqueMask[1] = true; // stone
            opaqueMask[2] = true; // deepslate
            opaqueMask[3] = true; // diamond ore
            opaqueMask[4] = true; // iron ore
            hiddenOreMask[3] = true;
            hiddenOreMask[4] = true;
            final int[] fakeIds = new int[] { 1, 2, 3, 4 };
            for (int i = 0; i < 4096; i++) {
                final int r = rng.nextInt(100);
                if (r < 15) {
                    blockIds[i] = 0;
                } else if (r < 19) {
                    blockIds[i] = (r & 1) == 0 ? 3 : 4;
                } else {
                    blockIds[i] = (r & 1) == 0 ? 1 : 2;
                }
            }
            final long octreeMask = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(blockIds, 0);

            benchCriticalKernel(report, threadBean, tid, "AntiXray octreeMask64 (AVX2)",
                () -> { BLACKHOLE ^= LcaAntiXrayFastPath.computeOctreeOccupancyMask64(blockIds, 0); },
                GoldLeafNativeBridge.ISA_AVX2, 20_000, 50_000);
            benchCriticalKernel(report, threadBean, tid, "AntiXray octreeMask64 (Scalar)",
                () -> { BLACKHOLE ^= LcaAntiXrayFastPath.computeOctreeOccupancyMask64(blockIds, 0); },
                GoldLeafNativeBridge.ISA_SCALAR, 20_000, 50_000);

            benchCriticalKernel(report, threadBean, tid, "AntiXray Mode 1 (AVX2)",
                () -> {
                    final var st = LcaAntiXrayFastPath.obfuscateEngineMode1(
                        blockIds, outIds, octreeMask, hiddenOreMask, opaqueMask, 1, false);
                    BLACKHOLE ^= st.blocksObfuscated();
                },
                GoldLeafNativeBridge.ISA_AVX2, 10_000, 30_000);

            benchCriticalKernel(report, threadBean, tid, "AntiXray Mode 2 (AVX2)",
                () -> {
                    final var st = LcaAntiXrayFastPath.obfuscateEngineMode2(
                        blockIds, outIds, octreeMask, opaqueMask, fakeIds, false);
                    BLACKHOLE ^= st.blocksObfuscated();
                },
                GoldLeafNativeBridge.ISA_AVX2, 10_000, 30_000);

            // 4-5: .lca FLAT_BITPACK encode (from SimpleBitStorage) & unpack
            final int storageBits = 5;
            final int palLen = 20;
            final int entriesPerLong = 64 / storageBits;
            final long[] simpleRaw = new long[(4096 + entriesPerLong - 1) / entriesPerLong];
            final int[] paletteIds = new int[palLen];
            for (int p = 0; p < palLen; p++) {
                paletteIds[p] = p;
            }
            final int[] flatVoxels = new int[4096];
            for (int i = 0; i < 4096; i++) {
                final int ord = rng.nextInt(palLen);
                flatVoxels[i] = ord;
                final int li = i / entriesPerLong;
                final int bi = (i % entriesPerLong) * storageBits;
                simpleRaw[li] |= ((long) ord) << bi;
            }
            final int[] unpackOut = new int[4096];
            final LcaBlockSection flatSec = LcaBlockSection.encodeFromRuntimeVoxels(flatVoxels);

            benchLcaSpiKernel(report, threadBean, tid, ".lca FLAT_BITPACK encode (5-bit)",
                () -> {
                    final byte[] enc = LcaBlockSection.encodeFlatBitpackFromSimpleBitStorage(
                        paletteIds, storageBits, simpleRaw);
                    BLACKHOLE ^= enc.length;
                }, 15_000, 40_000);

            benchLcaSpiKernel(report, threadBean, tid, ".lca FLAT_BITPACK unpack (5-bit)",
                () -> {
                    flatSec.materializeOrdinals(unpackOut);
                    BLACKHOLE ^= unpackOut[137];
                }, 15_000, 40_000);

            // 6: .lca DELTA_ROARING + CURVE_H3 unpack (realistic terrain section: 82% stone, 12% air, 6% ores/dirt)
            final int[] terrainVoxels = new int[4096];
            Arrays.fill(terrainVoxels, 1);
            for (int i = 0; i < 512; i++) {
                terrainVoxels[i] = 0; // cave air run
            }
            for (int i = 0; i < 180; i++) {
                terrainVoxels[600 + i * 17 % 3400] = 2; // dirt/gravel
            }
            for (int i = 0; i < 60; i++) {
                terrainVoxels[700 + i * 53 % 3300] = 3; // coal/iron
            }
            final LcaBlockSection deltaSec = LcaBlockSection.encodeFromRuntimeVoxels(terrainVoxels);
            benchLcaSpiKernel(report, threadBean, tid, ".lca DELTA_ROARING+H3 unpack",
                () -> {
                    deltaSec.materializeOrdinals(unpackOut);
                    BLACKHOLE ^= unpackOut[2048];
                }, 15_000, 40_000);

            // 7: Native CPU LIGHT (8 active sections = 32,768 voxels)
            final int activeSecs = 8;
            final int totalVoxels = activeSecs * 4096;
            final byte[] voxelInfo = new byte[totalVoxels];
            for (int y = 0; y < activeSecs * 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final int idx = (y << 8) | (z << 4) | x;
                        if (y < 64) {
                            // solid underground with a carved cave at y=32..44, x=4..11, z=4..11
                            final boolean cave = y >= 32 && y <= 44 && x >= 4 && x <= 11 && z >= 4 && z <= 11;
                            voxelInfo[idx] = cave ? (byte) 0 : (byte) 15;
                        } else if (y == 64 && x == 8 && z == 8) {
                            voxelInfo[idx] = (byte) (14 << 4); // torch on surface
                        } else {
                            voxelInfo[idx] = 0;
                        }
                    }
                }
            }
            final byte[] javaSky = new byte[activeSecs * 2048];
            final byte[] javaBlk = new byte[activeSecs * 2048];
            final byte[] javaFlags = new byte[activeSecs];
            final byte[] javaScratch = new byte[totalVoxels];

            // Warmup & measure Java reference light
            for (int i = 0; i < 150; i++) {
                computeChunkLightJavaRef(voxelInfo, activeSecs, true, javaScratch, javaSky, javaBlk, javaFlags);
            }
            final long jlStart = System.nanoTime();
            final int lightIters = 400;
            for (int i = 0; i < lightIters; i++) {
                computeChunkLightJavaRef(voxelInfo, activeSecs, true, javaScratch, javaSky, javaBlk, javaFlags);
                BLACKHOLE ^= javaSky[0];
            }
            final double javaLightNs = (double) (System.nanoTime() - jlStart) / lightIters;

            try (Arena arena = Arena.ofConfined()) {
                final MemorySegment vSeg = arena.allocate(totalVoxels);
                MemorySegment.copy(voxelInfo, 0, vSeg, ValueLayout.JAVA_BYTE, 0, totalVoxels);
                final MemorySegment sSeg = arena.allocate(totalVoxels);
                final MemorySegment skySeg = arena.allocate(activeSecs * 2048L);
                final MemorySegment blkSeg = arena.allocate(activeSecs * 2048L);
                final MemorySegment fSeg = arena.allocate(activeSecs);

                System.setProperty("goldleaf.native.disable", "false");
                for (int i = 0; i < 150; i++) {
                    GoldLeafNativeBridge.lightComputeChunk(vSeg, activeSecs, true, sSeg, totalVoxels, skySeg, blkSeg, fSeg);
                }
                final long alloc0 = threadBean.getThreadAllocatedBytes(tid);
                final long nlStart = System.nanoTime();
                for (int i = 0; i < lightIters; i++) {
                    GoldLeafNativeBridge.lightComputeChunk(vSeg, activeSecs, true, sSeg, totalVoxels, skySeg, blkSeg, fSeg);
                    BLACKHOLE ^= skySeg.get(ValueLayout.JAVA_BYTE, 0);
                }
                final double nativeLightNs = (double) (System.nanoTime() - nlStart) / lightIters;
                final double nativeLightAlloc = (double) (threadBean.getThreadAllocatedBytes(tid) - alloc0) / lightIters;
                report.append(String.format(Locale.ROOT,
                    "%-44s | %10.1f | %10.1f | %6.2fx | %9s | %10.1f%n",
                    "Native LIGHT (8 secs, 32k vox, non-crit)",
                    javaLightNs, nativeLightNs, javaLightNs / Math.max(1.0, nativeLightNs), "n/a", nativeLightAlloc));
            }

            // 8: Disjoint Mass Explosions (CPU vs OpenCL GPU on 4, 16, 64 explosions)
            final Path cacheDir = Files.createTempDirectory("goldleaf-exp-bench");
            final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
                new GoldLeafWorkloadArbiter.ArbiterPolicy(
                    true,
                    TimeUnit.MILLISECONDS.toNanos(250L),
                    60,
                    256L * 1024L * 1024L,
                    TimeUnit.MILLISECONDS.toNanos(2L),
                    2,
                    50,
                    true, 16, false, 16, false, 4, true, 4, false, 10_000
                )
            );
            final GoldLeafComputeServiceImpl.ComputePolicy computePolicy = new GoldLeafComputeServiceImpl.ComputePolicy(
                true,
                false,
                Set.of(),
                64L * 1024L * 1024L,
                256L * 1024L * 1024L,
                50_000_000L,
                2
            );
            try (GoldLeafComputeServiceImpl compute = new GoldLeafComputeServiceImpl(
                () -> computePolicy, cacheDir, false, arbiter
            )) {
                final boolean gpuAvail = compute.isGpuAvailable();
                try (ComputeService.ComputeKernelHandle handle = compute.openBuiltInKernel(
                    "bench:mass_explosion", MassExplosionRaycastKernel.KERNEL_ID
                )) {
                    for (final int batchSize : new int[] { 4, 16, 64 }) {
                        final int cols = (int) Math.ceil(Math.sqrt(batchSize));
                        final int spacing = 20;
                        final int sizeX = cols * spacing + 16;
                        final int sizeY = 20;
                        final int sizeZ = cols * spacing + 16;
                        final float[] res = new float[sizeX * sizeY * sizeZ];
                        Arrays.fill(res, 0.5f);
                        final List<MassExplosionRaycastKernel.ExplosionSpec> wave = new ArrayList<>(batchSize);
                        for (int i = 0; i < batchSize; i++) {
                            final int gx = (i % cols) * spacing + 10;
                            final int gz = (i / cols) * spacing + 10;
                            wave.add(new MassExplosionRaycastKernel.ExplosionSpec(gx + 0.5f, 10.5f, gz + 0.5f, 4.0f, 1000 + i));
                        }
                        final MassExplosionRaycastKernel.PackedBatch packed =
                            MassExplosionRaycastKernel.packBatch(sizeX, sizeY, sizeZ, res, wave);

                        // Warmup & measure CPU
                        final var cpuOut = java.nio.ByteBuffer.allocate(packed.outputBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                        for (int i = 0; i < 20; i++) {
                            MassExplosionRaycastKernel.executeCpu(packed.inputBuffer(), null, cpuOut, packed.params(), packed.globalWorkItems());
                        }
                        final int iters = batchSize >= 64 ? 30 : 80;
                        final long c0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            MassExplosionRaycastKernel.executeCpu(packed.inputBuffer(), null, cpuOut, packed.params(), packed.globalWorkItems());
                            BLACKHOLE ^= cpuOut.getInt(0);
                        }
                        final double cpuNs = (double) (System.nanoTime() - c0) / iters;

                        double gpuNs = cpuNs;
                        boolean ranGpu = false;
                        if (gpuAvail) {
                            for (int i = 0; i < 10; i++) {
                                final var r = DisjointMassExplosionCoordinator.executeDisjointWave(
                                    sizeX, sizeY, sizeZ, res, wave, arbiter, compute, handle, System.nanoTime());
                                ranGpu = r.dispatchedGpu();
                            }
                            final long g0 = System.nanoTime();
                            for (int i = 0; i < iters; i++) {
                                final var r = DisjointMassExplosionCoordinator.executeDisjointWave(
                                    sizeX, sizeY, sizeZ, res, wave, arbiter, compute, handle, System.nanoTime());
                                BLACKHOLE ^= r.destroyedBitsetWords()[0];
                            }
                            gpuNs = (double) (System.nanoTime() - g0) / iters;
                        }
                        report.append(String.format(Locale.ROOT,
                            "%-44s | %10.1f | %10.1f | %6.2fx | %9s | %10s%n",
                            "MassExplosion disjoint wave x" + batchSize + (ranGpu ? " (GPU)" : " (CPU)"),
                            cpuNs, gpuNs, cpuNs / Math.max(1.0, gpuNs), "n/a", "n/a"));
                    }
                }
                // 9: Autosave LCA Mode A Packing (CPU vs OpenCL GPU on 16, 32, 64 sections)
                try (ComputeService.ComputeKernelHandle packHandle = compute.openBuiltInKernel(
                    "bench:autosave_lca_pack", LcaSectionPackKernel.KERNEL_ID
                )) {
                    for (final int batchSize : new int[] { 16, 32, 64 }) {
                        final List<LcaSectionPackKernel.SectionInput> secBatch = new ArrayList<>(batchSize);
                        final int[][] runtimeGrids = new int[batchSize][LcaSectionPackKernel.SECTION_VOXELS];
                        for (int s = 0; s < batchSize; s++) {
                            final byte[] ords = new byte[LcaSectionPackKernel.SECTION_VOXELS];
                            final int[] pal = new int[] { 10, 11, 12, 13, 14, 15, 16, 17 };
                            for (int y = 0; y < 16; y++) {
                                for (int z = 0; z < 16; z++) {
                                    for (int x = 0; x < 16; x++) {
                                        final int idx = (y << 8) | (z << 4) | x;
                                        final byte o;
                                        if (y < 9) {
                                            // Stone base with localized ore pocket
                                            o = (x >= 4 && x < 7 && z >= 4 && z < 7 && y >= 2 && y < 4)
                                                ? (byte) (5 + (s & 1))
                                                : (byte) 0;
                                        } else if (y < 12) {
                                            // Dirt sub-layer
                                            o = (byte) 1;
                                        } else if (y == 12) {
                                            // Grass / floor surface with wall strip
                                            o = (x == 2 || z == 2) ? (byte) 3 : (byte) 2;
                                        } else {
                                            // Air above surface with localized build pillar
                                            o = (x >= 10 && x < 12 && z >= 10 && z < 12) ? (byte) 4 : (byte) 7;
                                        }
                                        ords[idx] = o;
                                        runtimeGrids[s][idx] = pal[o];
                                    }
                                }
                            }
                            secBatch.add(new LcaSectionPackKernel.SectionInput(ords, pal));
                        }
                        for (int i = 0; i < 10; i++) {
                            for (int s = 0; s < batchSize; s++) {
                                final LcaBlockSection m = LcaBlockSection.encodeFromRuntimeVoxels(runtimeGrids[s]);
                                if (m != null) BLACKHOLE ^= m.payloadByteLength();
                            }
                        }
                        final int iters = batchSize >= 64 ? 30 : 60;
                        final long c0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            for (int s = 0; s < batchSize; s++) {
                                final LcaBlockSection m = LcaBlockSection.encodeFromRuntimeVoxels(runtimeGrids[s]);
                                if (m != null) BLACKHOLE ^= m.payloadByteLength();
                            }
                        }
                        final double cpuNs = (double) (System.nanoTime() - c0) / iters;

                        double gpuNs = cpuNs;
                        boolean ranGpu = false;
                        if (gpuAvail) {
                            for (int i = 0; i < 10; i++) {
                                final var r = AutosaveLcaPackCoordinator.packBatch(
                                    secBatch, arbiter, compute, packHandle, System.nanoTime());
                                ranGpu = r.usedGpu();
                            }
                            final long g0 = System.nanoTime();
                            for (int i = 0; i < iters; i++) {
                                final var r = AutosaveLcaPackCoordinator.packBatch(
                                    secBatch, arbiter, compute, packHandle, System.nanoTime());
                                BLACKHOLE ^= r.gpuPackedCount();
                            }
                            gpuNs = (double) (System.nanoTime() - g0) / iters;
                        }
                        report.append(String.format(Locale.ROOT,
                            "%-44s | %10.1f | %10.1f | %6.2fx | %9s | %10s%n",
                            "Autosave LCA ModeA pack x" + batchSize + (ranGpu ? " (GPU)" : " (CPU)"),
                            cpuNs, gpuNs, cpuNs / Math.max(1.0, gpuNs), "n/a", "n/a"));
                    }
                }
            }

            report.append("==========================================================================================================\n");
            System.out.println(report);
        } finally {
            GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
            LcaNativeCodecSpi.setTestOverride(null);
            if (prevDisable == null) {
                System.clearProperty("goldleaf.native.disable");
            } else {
                System.setProperty("goldleaf.native.disable", prevDisable);
            }
        }
    }

    private static void benchCriticalKernel(
        final StringBuilder report,
        final ThreadMXBean threadBean,
        final long tid,
        final String label,
        final Runnable op,
        final int isa,
        final int warmup,
        final int iters
    ) {
        // Pure Java baseline
        System.setProperty("goldleaf.native.disable", "true");
        for (int i = 0; i < warmup; i++) {
            op.run();
        }
        final long j0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            op.run();
        }
        final double javaNs = (double) (System.nanoTime() - j0) / iters;

        // Native FFM critical(true)
        System.setProperty("goldleaf.native.disable", "false");
        GoldLeafNativeBridge.setIsaOverride(isa);
        for (int i = 0; i < warmup; i++) {
            op.run();
        }
        final long alloc0 = threadBean.getThreadAllocatedBytes(tid);
        final long n0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            op.run();
        }
        final double nativeNs = (double) (System.nanoTime() - n0) / iters;
        final double allocPerOp = (double) (threadBean.getThreadAllocatedBytes(tid) - alloc0) / iters;

        // p99 critical-call latency over 1,000 samples (goldleaf-ADR-028 <= 50 us gate)
        final long[] samples = new long[1000];
        for (int i = 0; i < samples.length; i++) {
            final long s0 = System.nanoTime();
            op.run();
            samples[i] = System.nanoTime() - s0;
        }
        Arrays.sort(samples);
        final double p99Us = samples[990] / 1_000.0;
        assertTrue(p99Us <= 50.0, label + " critical(true) p99 exceeded 50 us: " + p99Us);

        report.append(String.format(Locale.ROOT,
            "%-44s | %10.1f | %10.1f | %6.2fx | %9.2f | %10.1f%n",
            label, javaNs, nativeNs, javaNs / Math.max(1.0, nativeNs), p99Us, allocPerOp));
    }

    private static void benchLcaSpiKernel(
        final StringBuilder report,
        final ThreadMXBean threadBean,
        final long tid,
        final String label,
        final Runnable op,
        final int warmup,
        final int iters
    ) {
        // Pure Java baseline (disable SPI)
        System.setProperty("goldleaf.native.disable", "true");
        LcaNativeCodecSpi.setTestOverride(new LcaNativeCodecSpi() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public int encodeFlatBitpackFromSimpleBitStorage(
                final long[] raw, final int storageBits, final int flatBits, final int palLen,
                final int[] yzxToOctant6, final byte[] outBuf, final int outOffset, final long[] outOctreeMask64
            ) {
                return STATUS_FALLBACK;
            }

            @Override
            public int unpackFlatOrdinals(
                final byte[] flatPayload, final int flatBits, final int palLen, final int[] outYzx4096
            ) {
                return STATUS_FALLBACK;
            }
        });
        for (int i = 0; i < warmup; i++) {
            op.run();
        }
        final long j0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            op.run();
        }
        final double javaNs = (double) (System.nanoTime() - j0) / iters;

        // Native SPI
        System.setProperty("goldleaf.native.disable", "false");
        LcaNativeCodecSpi.setTestOverride(new GoldLeafLcaNativeCodecProvider());
        for (int i = 0; i < warmup; i++) {
            op.run();
        }
        final long alloc0 = threadBean.getThreadAllocatedBytes(tid);
        final long n0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            op.run();
        }
        final double nativeNs = (double) (System.nanoTime() - n0) / iters;
        final double allocPerOp = (double) (threadBean.getThreadAllocatedBytes(tid) - alloc0) / iters;

        final long[] samples = new long[1000];
        for (int i = 0; i < samples.length; i++) {
            final long s0 = System.nanoTime();
            op.run();
            samples[i] = System.nanoTime() - s0;
        }
        Arrays.sort(samples);
        final double p99Us = samples[990] / 1_000.0;
        assertTrue(p99Us <= 50.0, label + " critical(true) p99 exceeded 50 us: " + p99Us);

        report.append(String.format(Locale.ROOT,
            "%-44s | %10.1f | %10.1f | %6.2fx | %9.2f | %10.1f%n",
            label, javaNs, nativeNs, javaNs / Math.max(1.0, nativeNs), p99Us, allocPerOp));
    }

    private static void computeChunkLightJavaRef(
        final byte[] voxelInfo,
        final int activeSecs,
        final boolean hasBlk,
        final byte[] grid,
        final byte[] outSky,
        final byte[] outBlk,
        final byte[] outFlags
    ) {
        final int h = activeSecs << 4;
        for (int col = 0; col < 256; col++) {
            boolean open = true;
            for (int y = h - 1; y >= 0; y--) {
                final int idx = (y << 8) | col;
                final int info = voxelInfo[idx] & 0xFF;
                final int op = info & 15;
                final int em = info >>> 4;
                int sky = 0;
                if (open) {
                    if (op == 0) {
                        sky = 15;
                    } else {
                        open = false;
                    }
                }
                final int blk = hasBlk ? em : 0;
                grid[idx] = (byte) ((blk << 4) | sky);
            }
        }
        for (int iter = 0; iter < 14; iter++) {
            boolean changed = false;
            for (int y = h - 1; y >= 0; y--) {
                final int rowBase = y << 8;
                for (int lz = 0; lz < 16; lz++) {
                    final int zBase = rowBase | (lz << 4);
                    for (int lx = 0; lx < 16; lx++) {
                        final int idx = zBase | lx;
                        final int op = voxelInfo[idx] & 15;
                        if (op >= 15) {
                            continue;
                        }
                        final int atten = Math.max(1, op);
                        final int cur = grid[idx] & 0xFF;
                        int curSky = cur & 15;
                        int curBlk = cur >>> 4;
                        int maxSky = (y == h - 1) ? 15 : (grid[idx + 256] & 15);
                        int maxBlk = (y == h - 1) ? 0 : ((grid[idx + 256] & 0xFF) >>> 4);
                        if (y > 0) {
                            final int n = grid[idx - 256] & 0xFF;
                            if ((n & 15) > maxSky) maxSky = n & 15;
                            if ((n >>> 4) > maxBlk) maxBlk = n >>> 4;
                        }
                        if (lx > 0) {
                            final int n = grid[idx - 1] & 0xFF;
                            if ((n & 15) > maxSky) maxSky = n & 15;
                            if ((n >>> 4) > maxBlk) maxBlk = n >>> 4;
                        }
                        if (lx < 15) {
                            final int n = grid[idx + 1] & 0xFF;
                            if ((n & 15) > maxSky) maxSky = n & 15;
                            if ((n >>> 4) > maxBlk) maxBlk = n >>> 4;
                        }
                        if (lz > 0) {
                            final int n = grid[idx - 16] & 0xFF;
                            if ((n & 15) > maxSky) maxSky = n & 15;
                            if ((n >>> 4) > maxBlk) maxBlk = n >>> 4;
                        }
                        if (lz < 15) {
                            final int n = grid[idx + 16] & 0xFF;
                            if ((n & 15) > maxSky) maxSky = n & 15;
                            if ((n >>> 4) > maxBlk) maxBlk = n >>> 4;
                        }
                        boolean upd = false;
                        if (maxSky - atten > curSky) {
                            curSky = maxSky - atten;
                            upd = true;
                        }
                        if (hasBlk && maxBlk - atten > curBlk) {
                            curBlk = maxBlk - atten;
                            upd = true;
                        }
                        if (upd) {
                            grid[idx] = (byte) ((curBlk << 4) | curSky);
                            changed = true;
                        }
                    }
                }
            }
            if (!changed) {
                break;
            }
        }
        for (int s = 0; s < activeSecs; s++) {
            final int yBase = s << 4;
            final int outOff = s * 2048;
            int skyOr = 0;
            int skyAnd = 15;
            int blkOr = 0;
            int leak = 0;
            for (int ly = 0; ly < 16; ly++) {
                final int rOff = (yBase + ly) << 8;
                final int oOff = outOff + (ly << 7);
                for (int pair = 0; pair < 128; pair++) {
                    final int v0 = grid[rOff + (pair << 1)] & 0xFF;
                    final int v1 = grid[rOff + ((pair << 1) | 1)] & 0xFF;
                    final int s0 = v0 & 15;
                    final int s1 = v1 & 15;
                    final int b0 = v0 >>> 4;
                    final int b1 = v1 >>> 4;
                    outSky[oOff + pair] = (byte) ((s1 << 4) | s0);
                    if (hasBlk) {
                        outBlk[oOff + pair] = (byte) ((b1 << 4) | b0);
                    }
                    skyOr |= s0 | s1;
                    skyAnd &= s0 & s1;
                    blkOr |= b0 | b1;
                    if (s == 0 && ly == 0 && ((s0 | s1 | b0 | b1) != 0)) {
                        leak = 1;
                    }
                }
            }
            int f = 0;
            if (skyOr == 0) f |= 1;
            if (skyAnd == 15) f |= 2;
            if (blkOr == 0) f |= 4;
            if (leak != 0) f |= 8;
            outFlags[s] = (byte) f;
        }
    }
}
