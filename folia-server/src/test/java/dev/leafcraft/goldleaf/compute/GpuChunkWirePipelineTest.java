package dev.leafcraft.goldleaf.compute;

import com.sun.management.OperatingSystemMXBean;
import dev.leafcraft.goldleaf.network.LcaAntiXrayFastPath;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.compute.ComputeService;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.util.SimpleBitStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 bit-exact MC 26.3 wire parity, fused PathType sidecar parity, fire-and-forget async
 * coalescing, preemption/fail-open, and Gate 10 + CPU-offload benchmarks for
 * {@link GpuChunkWirePipeline} ({@code goldleaf-ADR-027}, {@code goldleaf-ADR-031}).
 */
class GpuChunkWirePipelineTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        GpuChunkWirePipeline.shutdownPool();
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

    private static GoldLeafComputeServiceImpl newService(final Path dir, final GoldLeafWorkloadArbiter arbiter) {
        final GoldLeafComputeServiceImpl.ComputePolicy policy = new GoldLeafComputeServiceImpl.ComputePolicy(
            true,
            false,
            java.util.Set.of(),
            128L * 1024L * 1024L,
            512L * 1024L * 1024L,
            6_000_000L,
            2
        );
        return new GoldLeafComputeServiceImpl(() -> policy, dir.resolve("cl-cache"), false, arbiter);
    }

    private static byte[] sampleBiomeTrailer() {
        // Uniform single-value biome container: bits=0, VarInt(biomeId=1)
        return new byte[] { 0, 1 };
    }

    private static byte[] buildStaticPathTypeLut(final int maxId) {
        final byte[] lut = new byte[maxId];
        Arrays.fill(lut, ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE);
        lut[0] = 1; // AIR -> OPEN
        for (int i = 1; i < maxId; i++) {
            lut[i] = (i % 7 == 0) ? ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE : (byte) (2 + (i % 7));
        }
        return lut;
    }

    private static long[] packOrdinalsToSimpleBitStorage(final int[] localOrdinals4096, final int bitsPerEntry) {
        final SimpleBitStorage storage = new SimpleBitStorage(bitsPerEntry, 4096);
        for (int i = 0; i < 4096; i++) {
            storage.set(i, localOrdinals4096[i]);
        }
        return storage.getRaw();
    }

    private static byte[] buildHalo1536(final Random rng) {
        final byte[] halo = new byte[6 * 256];
        for (int i = 0; i < halo.length; i++) {
            halo[i] = (byte) (rng.nextInt(10) < 7 ? 1 : 0);
        }
        return halo;
    }

    @Test
    void gpuMatchesCpuAndVanillaWireFormatAcrossModesBitWidthsAndHalos() {
        final int maxBlockId = 64;
        final boolean[] opaqueMask = new boolean[maxBlockId];
        final boolean[] hiddenOreMask = new boolean[maxBlockId];
        for (int i = 1; i < maxBlockId; i++) {
            opaqueMask[i] = (i % 5) != 0; // 0, 5, 10, ... non-opaque (air/glass/water)
            hiddenOreMask[i] = opaqueMask[i] && (i % 6 == 3); // ores: 3, 9, 21, 27, ...
        }
        final byte[] pathTypeLut = buildStaticPathTypeLut(maxBlockId);
        final int[] replacementIds = new int[] { 1, 2, 3, 4 }; // 4 replacement states

        final Random rng = new Random(0x263777L);
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> sections = new ArrayList<>();
        final List<int[]> originalGlobalBlocks = new ArrayList<>();
        final List<byte[]> originalHalos1536 = new ArrayList<>();

        // Mix 20 sections covering:
        // - uniform (bits=0)
        // - 4-bit (<= 16 palette, no upgrade)
        // - 4-bit -> 5-bit palette upgrade when replacement IDs are appended!
        // - 5-bit (24 palette) and 6-bit (40 palette)
        // - modes 0 (clean), 1 (hide ores), 2 (deterministic hash)
        // - with and without 192B compact 6-face border halo
        for (int s = 0; s < 20; s++) {
            final int mode = s % 3;
            final boolean useHalo = (s & 1) == 0;
            final boolean assumeOpaque = (s & 2) != 0;
            final boolean emitPt = (s % 4) != 3;

            if (s == 0) {
                // Uniform single-value section
                final int[] globals = new int[4096];
                Arrays.fill(globals, 7);
                originalGlobalBlocks.add(globals);
                originalHalos1536.add(null);
                final var sec = GpuChunkWirePipeline.fromPalettedSection(
                    (short) 4096, (short) 0, new int[] { 7 }, 0, new long[0],
                    sampleBiomeTrailer(), mode, hiddenOreMask, opaqueMask, pathTypeLut,
                    replacementIds, null, assumeOpaque, emitPt
                );
                assertNotNull(sec);
                sections.add(sec);
                continue;
            }

            final int palSize;
            final int inBits;
            if (s == 1 || s == 2) {
                // 15 palette states NOT containing all replacementIds -> forces 4-bit -> 5-bit upgrade!
                palSize = 15;
                inBits = 4;
            } else if (s < 12) {
                palSize = 10;
                inBits = 4;
            } else if (s < 16) {
                palSize = 24;
                inBits = 5;
            } else {
                palSize = 40;
                inBits = 6;
            }

            final int[] palette = new int[palSize];
            final int baseId = (s == 1 || s == 2) ? 10 : 0;
            for (int p = 0; p < palSize; p++) {
                palette[p] = (baseId + p) % maxBlockId;
            }
            // Guarantee at least one hidden ore and one non-opaque block in palette.
            palette[0] = 0;
            palette[Math.min(3, palSize - 1)] = 3;

            final int[] localOrds = new int[4096];
            final int[] globalIds = new int[4096];
            for (int i = 0; i < 4096; i++) {
                final int ord = rng.nextInt(10) < 2 ? 0 : rng.nextInt(palSize);
                localOrds[i] = ord;
                globalIds[i] = palette[ord];
            }
            final long[] packedLongs = packOrdinalsToSimpleBitStorage(localOrds, inBits);
            final byte[] halo1536 = useHalo ? buildHalo1536(rng) : null;
            final byte[] halo192 = halo1536 != null ? GpuChunkWirePipeline.packHalo1536ToBits192(halo1536) : null;

            originalGlobalBlocks.add(globalIds);
            originalHalos1536.add(halo1536);
            final var sec = GpuChunkWirePipeline.fromPalettedSection(
                (short) 3200, (short) 12, palette, inBits, packedLongs,
                sampleBiomeTrailer(), mode, hiddenOreMask, opaqueMask, pathTypeLut,
                replacementIds, halo192, assumeOpaque, emitPt
            );
            assertNotNull(sec);
            sections.add(sec);
        }

        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker(
                "wire-parity", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime
            );
            final long now = System.nanoTime();
            final GpuChunkWirePipeline.BatchOutcome gpuOut = GpuChunkWirePipeline.executeBatch(
                sections, service, arbiter, cb, 16, now
            );
            if (service.isGpuAvailable()) {
                assertTrue(gpuOut.executedOnGpu(), "Expected GPU execution for 20-section fused wire batch");
            }
            final GpuChunkWirePipeline.BatchOutcome cpuOut = GpuChunkWirePipeline.executeBatch(
                sections, null, arbiter, cb, 16, now
            );
            assertFalse(cpuOut.executedOnGpu());

            for (int s = 0; s < sections.size(); s++) {
                // 1. GPU wire bytes must match CPU reference byte-for-byte.
                assertArrayEquals(
                    cpuOut.sectionWireBytes()[s],
                    gpuOut.sectionWireBytes()[s],
                    "GPU vs CPU wire byte mismatch at section " + s
                );

                // 2. Decode the MC 26.3 wire bytes and assert 100% parity with independent
                //    GpuAntiXrayCoordinator / LcaAntiXrayFastPath block-level reference!
                final var sec = sections.get(s);
                final int[] decodedGlobalIds = decodeSectionWireToGlobalBlockIds(gpuOut.sectionWireBytes()[s]);
                final int[] expectedGlobalIds = new int[4096];
                if (sec.engineMode() == GpuChunkWirePipeline.MODE_CLEAN_WIRE || sec.inputBitsPerEntry() == 0) {
                    System.arraycopy(originalGlobalBlocks.get(s), 0, expectedGlobalIds, 0, 4096);
                } else if (originalHalos1536.get(s) != null) {
                    GpuAntiXrayCoordinator.obfuscateSingleCpuWithHalo(
                        originalGlobalBlocks.get(s),
                        expectedGlobalIds,
                        originalHalos1536.get(s),
                        sec.engineMode(),
                        hiddenOreMask,
                        opaqueMask,
                        replacementIds
                    );
                } else {
                    final long octree = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(originalGlobalBlocks.get(s), 0);
                    if (sec.engineMode() == 1) {
                        LcaAntiXrayFastPath.obfuscateEngineMode1(
                            originalGlobalBlocks.get(s), expectedGlobalIds, octree,
                            hiddenOreMask, opaqueMask, replacementIds[0], sec.assumeBoundaryOpaque()
                        );
                    } else {
                        LcaAntiXrayFastPath.obfuscateEngineMode2(
                            originalGlobalBlocks.get(s), expectedGlobalIds, octree,
                            opaqueMask, replacementIds, sec.assumeBoundaryOpaque()
                        );
                    }
                }
                assertArrayEquals(
                    expectedGlobalIds,
                    decodedGlobalIds,
                    "Decoded MC 26.3 wire section did not match Anti-Xray reference at section " + s
                );

                // 3. Fused PathType sidecar must match pre-obfuscation PathType nibbles bit-for-bit!
                if (sec.emitPathType()) {
                    assertNotNull(gpuOut.pathTypeNibbles2048()[s]);
                    final byte[] expectedPt = GpuPathTypeBakeCoordinator.bakeSingleCpu(
                        originalGlobalBlocks.get(s), pathTypeLut
                    );
                    assertArrayEquals(
                        expectedPt,
                        gpuOut.pathTypeNibbles2048()[s],
                        "Fused PathType sidecar mismatch at section " + s
                    );
                } else {
                    assertNull(gpuOut.pathTypeNibbles2048()[s]);
                }
            }
        }
    }

    @Test
    void fireAndForgetAsyncBatcherCoalescesPublishesAndNeverBlocksCaller() throws Exception {
        final boolean[] opaqueMask = new boolean[16];
        final boolean[] hiddenMask = new boolean[16];
        for (int i = 1; i < 16; i++) {
            opaqueMask[i] = true;
        }
        hiddenMask[3] = true;
        hiddenMask[4] = true;
        final byte[] ptLut = buildStaticPathTypeLut(16);
        final int[] repl = new int[] { 1, 2, 3, 4 };

        final List<List<GpuChunkWirePipeline.PalettedWireSectionInput>> chunks = buildSampleChunks(
            8, 16, GpuChunkWirePipeline.MODE_ANTIXRAY_2, hiddenMask, opaqueMask, ptLut, repl, true, 12345L
        );

        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter);
             GpuChunkWirePipeline.AsyncBatcher batcher = new GpuChunkWirePipeline.AsyncBatcher(
                 service,
                 arbiter,
                 new OpenClFailureCircuitBreaker("wire-async", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime),
                 16,
                 TimeUnit.MILLISECONDS.toNanos(2)
             )) {
            final CountDownLatch latch = new CountDownLatch(chunks.size());
            final GpuChunkWirePipeline.ChunkWireResult[] received = new GpuChunkWirePipeline.ChunkWireResult[chunks.size()];
            final AtomicReference<Throwable> firstErr = new AtomicReference<>();
            final AtomicInteger gpuChunks = new AtomicInteger();

            final long submitStart = System.nanoTime();
            for (int c = 0; c < chunks.size(); c++) {
                final int idx = c;
                assertTrue(batcher.submit(new GpuChunkWirePipeline.ChunkWireJob(
                    chunks.get(c),
                    res -> {
                        received[idx] = res;
                        if (res.executedOnGpu()) {
                            gpuChunks.incrementAndGet();
                        }
                        latch.countDown();
                    },
                    err -> {
                        firstErr.compareAndSet(null, err);
                        latch.countDown();
                    },
                    System.nanoTime()
                )));
            }
            final long submitElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submitStart);
            assertTrue(submitElapsedMs < 50, "Fire-and-forget submit blocked caller: " + submitElapsedMs + "ms");

            assertTrue(latch.await(10, TimeUnit.SECONDS), "Timed out waiting for async GPU wire completion");
            assertNull(firstErr.get(), "Unexpected async error: " + firstErr.get());

            // Verify every chunk matches CPU reference byte-for-byte & installs into ChunkEpochPathTypeCache.
            final List<GpuChunkWirePipeline.ChunkWireResult> cpuRef = GpuChunkWirePipeline.executeChunksBatch(
                chunks, null, arbiter, null, 16, System.nanoTime()
            );
            for (int c = 0; c < chunks.size(); c++) {
                assertNotNull(received[c]);
                assertArrayEquals(cpuRef.get(c).chunkWireBytes(), received[c].chunkWireBytes());
                final ChunkEpochPathTypeCache cache = new ChunkEpochPathTypeCache();
                assertNotNull(received[c].sectionPathTypeNibbles()[0]);
                cache.installPrebakedNibbles(7, received[c].sectionPathTypeNibbles()[0]);
                assertEquals(
                    received[c].sectionPathTypeNibbles()[0][0] & 0x0F,
                    cache.getOrComputeNibble(7, 0, () -> 15) & 0x0F
                );
            }
            if (service.isGpuAvailable()) {
                assertTrue(gpuChunks.get() > 0, "Expected at least one coalesced GPU wave");
                assertTrue(batcher.gpuWavesDispatched() > 0);
            }
        }
    }

    @Test
    void enforcesBatchThresholdPreemptionAndCircuitBreakerFailOpen() {
        final boolean[] opaqueMask = new boolean[16];
        final boolean[] hiddenMask = new boolean[16];
        opaqueMask[1] = true;
        opaqueMask[3] = true;
        hiddenMask[3] = true;
        final int[] repl = new int[] { 1 };
        final var small = buildSampleChunks(1, 4, 1, hiddenMask, opaqueMask, null, repl, false, 1L).get(0);
        final var full = buildSampleChunks(1, 16, 1, hiddenMask, opaqueMask, null, repl, false, 2L).get(0);

        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker(
                "wire-preempt", 1, TimeUnit.SECONDS.toNanos(60), System::nanoTime
            );
            final long now = System.nanoTime();

            final var smallRes = GpuChunkWirePipeline.executeBatch(small, service, arbiter, cb, 16, now);
            assertFalse(smallRes.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD, smallRes.spillReason());
            }

            try (GoldLeafWorkloadArbiter.Lease wgLease = arbiter.enterWorldgenWave(4096L, now)) {
                final var preempted = GpuChunkWirePipeline.executeBatch(full, service, arbiter, cb, 16, now);
                assertFalse(preempted.executedOnGpu());
                if (service.isGpuAvailable()) {
                    assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, preempted.spillReason());
                }
            }

            cb.recordFailure("injected_wire_fault", null);
            final var tripped = GpuChunkWirePipeline.executeBatch(
                full, service, arbiter, cb, 16, now + TimeUnit.SECONDS.toNanos(2)
            );
            assertFalse(tripped.executedOnGpu());
            if (service.isGpuAvailable()) {
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN, tripped.spillReason());
            }
        }
    }

    @Test
    void gate10AndCpuOffloadBenchmarkFusedGpuWirePipeline() throws Exception {
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        try (GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter)) {
            if (!service.isGpuAvailable()) {
                return;
            }
            final boolean[] opaqueMask = new boolean[16];
            final boolean[] hiddenMask = new boolean[16];
            for (int i = 1; i < 16; i++) {
                opaqueMask[i] = true;
            }
            hiddenMask[3] = true;
            hiddenMask[4] = true;
            final byte[] ptLut = buildStaticPathTypeLut(16);
            final int[] repl = new int[] { 1, 2, 3, 4 };
            final OpenClFailureCircuitBreaker cb = new OpenClFailureCircuitBreaker(
                "wire-bench", 3, TimeUnit.SECONDS.toNanos(60), System::nanoTime
            );
            final ThreadMXBean tmxb = ManagementFactory.getThreadMXBean();
            final OperatingSystemMXBean osBean =
                ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean sunOs ? sunOs : null;

            for (final int totalSections : new int[] { 64, 256 }) {
                final int chunkCount = totalSections / 16;
                final List<List<GpuChunkWirePipeline.PalettedWireSectionInput>> chunks = buildSampleChunks(
                    chunkCount, 16, GpuChunkWirePipeline.MODE_ANTIXRAY_2, hiddenMask, opaqueMask, ptLut, repl, true, 999L
                );
                final List<GpuChunkWirePipeline.PalettedWireSectionInput> flat = new ArrayList<>(totalSections);
                for (final var ch : chunks) {
                    flat.addAll(ch);
                }

                // Tier 1 C11 AVX2 Anti-Xray + CPU PathType + CPU MC 26.3 big-endian wire pack baseline setup.
                final int[][] rawSecIds = new int[totalSections][4096];
                for (int s = 0; s < totalSections; s++) {
                    final long[] longs = flat.get(s).packedInputLongs();
                    for (int row = 0; row < 256; row++) {
                        long w = longs[row];
                        final int base = row << 4;
                        for (int x = 0; x < 16; x++) {
                            rawSecIds[s][base + x] = (int) (w & 0x0FL);
                            w >>>= 4;
                        }
                    }
                }
                final int[] avxOut = new int[4096];
                final byte[] wireScratch = new byte[flat.get(0).wireByteLength()];

                // Warmup all three paths thoroughly so C2 JIT & OpenCL driver caches settle before timing.
                for (int i = 0; i < 20; i++) {
                    assertTrue(GpuChunkWirePipeline.executeChunksBatch(
                        chunks, service, arbiter, cb, 16, System.nanoTime()
                    ).get(0).executedOnGpu());
                    GpuChunkWirePipeline.executeChunksBatch(chunks, null, arbiter, cb, 16, System.nanoTime());
                    for (int s = 0; s < Math.min(16, totalSections); s++) {
                        final long octW = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(rawSecIds[s], 0);
                        LcaAntiXrayFastPath.obfuscateEngineMode2(rawSecIds[s], avxOut, octW, opaqueMask, repl, false);
                        GpuPathTypeBakeCoordinator.bakeSingleCpu(rawSecIds[s], ptLut);
                    }
                }

                // Use >=250ms timing windows so Linux 10ms getProcessCpuTime() jiffy quantization stays <5%.
                final int iters = totalSections >= 256 ? 120 : 300;
                final long procBeforeGpu = osBean != null ? osBean.getProcessCpuTime() : -1L;
                final long cpuThreadBeforeGpu = tmxb.getCurrentThreadCpuTime();
                final long g0 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    final var res = GpuChunkWirePipeline.executeChunksBatch(
                        chunks, service, arbiter, cb, 16, System.nanoTime()
                    );
                    assertTrue(res.get(0).executedOnGpu());
                }
                final long gpuWallNs = System.nanoTime() - g0;
                final long gpuCallerCpuNs = Math.max(1L, tmxb.getCurrentThreadCpuTime() - cpuThreadBeforeGpu);
                final long gpuProcCpuNs = osBean != null
                    ? Math.max(1L, osBean.getProcessCpuTime() - procBeforeGpu)
                    : gpuCallerCpuNs;

                // Full CPU Java equivalent: Anti-Xray Mode 2 + PathType nibble bake + MC 26.3 big-endian wire pack.
                final long procBeforeJava = osBean != null ? osBean.getProcessCpuTime() : -1L;
                final long cpuThreadBeforeJava = tmxb.getCurrentThreadCpuTime();
                final long c0 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    GpuChunkWirePipeline.executeChunksBatch(chunks, null, arbiter, cb, 16, System.nanoTime());
                }
                final long cpuWallNs = System.nanoTime() - c0;
                final long javaCallerCpuNs = Math.max(1L, tmxb.getCurrentThreadCpuTime() - cpuThreadBeforeJava);
                final long javaProcCpuNs = osBean != null
                    ? Math.max(1L, osBean.getProcessCpuTime() - procBeforeJava)
                    : javaCallerCpuNs;

                final long procBeforeAvx = osBean != null ? osBean.getProcessCpuTime() : -1L;
                final long cpuThreadBeforeAvx = tmxb.getCurrentThreadCpuTime();
                final long a0 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    for (int s = 0; s < totalSections; s++) {
                        final long oct = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(rawSecIds[s], 0);
                        LcaAntiXrayFastPath.obfuscateEngineMode2(rawSecIds[s], avxOut, oct, opaqueMask, repl, false);
                        GpuPathTypeBakeCoordinator.bakeSingleCpu(rawSecIds[s], ptLut);
                        final var sec = flat.get(s);
                        System.arraycopy(sec.wireHeaderBytes(), 0, wireScratch, 0, sec.wireHeaderBytes().length);
                        final int dOff = sec.wireHeaderBytes().length;
                        for (int row = 0; row < 256; row++) {
                            long packed = 0L;
                            final int base = row << 4;
                            for (int x = 0; x < 16; x++) {
                                packed |= ((long) (avxOut[base + x] & 0x0F)) << (x << 2);
                            }
                            final int pos = dOff + (row << 3);
                            wireScratch[pos] = (byte) (packed >>> 56);
                            wireScratch[pos + 1] = (byte) (packed >>> 48);
                            wireScratch[pos + 2] = (byte) (packed >>> 40);
                            wireScratch[pos + 3] = (byte) (packed >>> 32);
                            wireScratch[pos + 4] = (byte) (packed >>> 24);
                            wireScratch[pos + 5] = (byte) (packed >>> 16);
                            wireScratch[pos + 6] = (byte) (packed >>> 8);
                            wireScratch[pos + 7] = (byte) packed;
                        }
                        System.arraycopy(sec.biomeTrailerBytes(), 0, wireScratch, dOff + 2048, sec.biomeTrailerBytes().length);
                    }
                }
                final long avxFullWallNs = System.nanoTime() - a0;
                final long avxCallerCpuNs = Math.max(1L, tmxb.getCurrentThreadCpuTime() - cpuThreadBeforeAvx);
                final long avxProcCpuNs = osBean != null
                    ? Math.max(1L, osBean.getProcessCpuTime() - procBeforeAvx)
                    : avxCallerCpuNs;

                final double wallSpeedup = (double) cpuWallNs / Math.max(1.0, (double) gpuWallNs);
                final double avxWallSpeedup = (double) avxFullWallNs / Math.max(1.0, (double) gpuWallNs);
                final double procCpuRatioVsAvx = (double) avxProcCpuNs / Math.max(1.0, (double) gpuProcCpuNs);
                final double procCpuSavedPctVsAvx = (1.0 - ((double) gpuProcCpuNs / Math.max(1.0, (double) avxProcCpuNs))) * 100.0;
                final double procCpuRatioVsJava = (double) javaProcCpuNs / Math.max(1.0, (double) gpuProcCpuNs);
                final double perWaveGpuMs = (gpuWallNs / (double) iters) / 1_000_000.0;
                System.out.printf(
                    "[Gate10-GpuChunkWirePipeline] %dsec (%d chunks) x %d isolated_stage(AntiXrayM2+Wire+PathType): "
                        + "gpu_wall=%.2fms (%.3fms/wave) vs c11_avx2+wire=%.2fms (%.2fx) vs java_wire=%.2fms (%.2fx) | "
                        + "stage_proc_cpu_ms(all_threads): gpu=%.2fms (caller=%.2fms) vs c11_avx2+wire=%.2fms (%.2fx, %.1f%% stage CPU saved) "
                        + "vs java=%.2fms (%.2fx)%n",
                    totalSections,
                    chunkCount,
                    iters,
                    gpuWallNs / 1_000_000.0,
                    perWaveGpuMs,
                    avxFullWallNs / 1_000_000.0,
                    avxWallSpeedup,
                    cpuWallNs / 1_000_000.0,
                    wallSpeedup,
                    gpuProcCpuNs / 1_000_000.0,
                    gpuCallerCpuNs / 1_000_000.0,
                    avxProcCpuNs / 1_000_000.0,
                    procCpuRatioVsAvx,
                    procCpuSavedPctVsAvx,
                    javaProcCpuNs / 1_000_000.0,
                    procCpuRatioVsJava
                );
            }
        }
    }

    private static List<List<GpuChunkWirePipeline.PalettedWireSectionInput>> buildSampleChunks(
        final int chunkCount,
        final int sectionsPerChunk,
        final int engineMode,
        final boolean[] hiddenMask,
        final boolean[] opaqueMask,
        final byte[] ptLut,
        final int[] repl,
        final boolean emitPt,
        final long seed
    ) {
        final Random rng = new Random(seed);
        final int[] palette = new int[] { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9 };
        final List<List<GpuChunkWirePipeline.PalettedWireSectionInput>> chunks = new ArrayList<>(chunkCount);
        for (int c = 0; c < chunkCount; c++) {
            final List<GpuChunkWirePipeline.PalettedWireSectionInput> secs = new ArrayList<>(sectionsPerChunk);
            for (int s = 0; s < sectionsPerChunk; s++) {
                final int[] ords = new int[4096];
                for (int i = 0; i < 4096; i++) {
                    ords[i] = rng.nextInt(10) == 0 ? 0 : (1 + rng.nextInt(palette.length - 1));
                }
                final long[] longs = packOrdinalsToSimpleBitStorage(ords, 4);
                final var sec = GpuChunkWirePipeline.fromPalettedSection(
                    (short) 3600, (short) 0, palette, 4, longs, sampleBiomeTrailer(),
                    engineMode, hiddenMask, opaqueMask, ptLut, repl, null, false, emitPt
                );
                assertNotNull(sec);
                secs.add(sec);
            }
            chunks.add(secs);
        }
        return chunks;
    }

    /**
     * Independent MC 26.3 wire decoder verifying section header, palette VarInts, and big-endian
     * {@link SimpleBitStorage} {@code long[]} layout.
     */
    private static int[] decodeSectionWireToGlobalBlockIds(final byte[] wire) {
        int pos = 4; // skip short nonEmptyBlockCount + short fluidCount
        final int bits = wire[pos++] & 0xFF;
        if (bits == 0) {
            final int[] varInt = readVarInt(wire, pos);
            final int[] out = new int[4096];
            Arrays.fill(out, varInt[0]);
            return out;
        }
        final int[] palLenRes = readVarInt(wire, pos);
        final int palLen = palLenRes[0];
        pos = palLenRes[1];
        final int[] palette = new int[palLen];
        for (int i = 0; i < palLen; i++) {
            final int[] entry = readVarInt(wire, pos);
            palette[i] = entry[0];
            pos = entry[1];
        }
        final int longCount = GpuChunkWirePipeline.longCountForBits(bits);
        final long[] longs = new long[longCount];
        for (int w = 0; w < longCount; w++) {
            longs[w] = ((wire[pos] & 0xFFL) << 56)
                | ((wire[pos + 1] & 0xFFL) << 48)
                | ((wire[pos + 2] & 0xFFL) << 40)
                | ((wire[pos + 3] & 0xFFL) << 32)
                | ((wire[pos + 4] & 0xFFL) << 24)
                | ((wire[pos + 5] & 0xFFL) << 16)
                | ((wire[pos + 6] & 0xFFL) << 8)
                | (wire[pos + 7] & 0xFFL);
            pos += 8;
        }
        final SimpleBitStorage storage = new SimpleBitStorage(bits, 4096, longs);
        final int[] out = new int[4096];
        for (int i = 0; i < 4096; i++) {
            out[i] = palette[storage.get(i)];
        }
        return out;
    }

    private static int[] readVarInt(final byte[] buf, int pos) {
        int val = 0;
        int shift = 0;
        while (true) {
            final byte b = buf[pos++];
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new int[] { val, pos };
            }
            shift += 7;
        }
    }
}
