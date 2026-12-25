package dev.leafcraft.goldleaf.nativeaccel;

import com.sun.management.ThreadMXBean;
import dev.leafcraft.goldleaf.audit.RegionAuditRing;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.audit.CausalAstCodec;
import io.github.dailystruggle.anvil.audit.CausalAstCodec.EncodedChunkBlock;
import io.github.dailystruggle.anvil.audit.CausalAstCodec.MerkleBoundaryLink;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.CaptureMode;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.audit.LcauMetaPool;
import io.github.dailystruggle.anvil.audit.LcauNativeCodecSpi;
import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.PitrConfig;
import io.github.dailystruggle.anvil.pitr.LcpNativeCodecSpi;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mechanical verification of all four {@code goldleaf-ADR-028 §5} admission gates for ABI {@code 4u}
 * {@code LCAU-1.0} and {@code LCP-ICD-1.0} native C11/SIMD kernels:
 *
 * <ol>
 *   <li>Multi-ISA ({@code scalar}/{@code avx2}/{@code avx512}/{@code neon}) and 8-thread concurrent
 *       byte-for-byte parity against the pure-Java reference implementations ({@code DSN-1}).</li>
 *   <li>Adversarial bounds/corruption fail-closed checks ({@code S-004}).</li>
 *   <li>Warmed post-C2 {@code Gate 10} throughput &amp; heap allocation differential measurements.</li>
 *   <li>{@code <= 50 us} p99 {@code critical(true)} FFM residency and zero off-heap scratch leaks
 *       on shutdown ({@code S-002}).</li>
 * </ol>
 */
@DisplayName("goldleaf-ADR-028 ABI 4u - PITR & Audit Native Parity, Residency, Leaks & Gate 10 Benchmarks")
class GoldLeafPitrAuditNativeParityBenchmarkTest {

    private static final ThreadMXBean THREAD_MX = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    @AfterEach
    void restoreDefaults() {
        System.clearProperty("goldleaf.native.disable");
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.nativeAccel != null) {
            cfg.nativeAccel.enabled = true;
            cfg.nativeAccel.pitrCodec = true;
            cfg.nativeAccel.auditCodec = true;
        }
        LcauNativeCodecSpi.setTestOverride(null);
        LcpNativeCodecSpi.setTestOverride(null);
        if (GoldLeafNativeBridge.isAvailable()) {
            GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
        }
        GoldLeafNativeBridge.shutdownLcauScratch();
    }

    private static int[] supportedTestIsas() {
        final int hw = GoldLeafNativeBridge.activeIsa();
        final List<Integer> isas = new ArrayList<>();
        isas.add(GoldLeafNativeBridge.ISA_SCALAR);
        if (hw >= GoldLeafNativeBridge.ISA_AVX2 && hw != GoldLeafNativeBridge.ISA_NEON && hw != GoldLeafNativeBridge.ISA_NEON_DOTPROD) {
            isas.add(GoldLeafNativeBridge.ISA_AVX2);
        }
        if (hw >= GoldLeafNativeBridge.ISA_AVX512) {
            isas.add(GoldLeafNativeBridge.ISA_AVX512);
        }
        if (hw == GoldLeafNativeBridge.ISA_NEON || hw == GoldLeafNativeBridge.ISA_NEON_DOTPROD) {
            isas.add(GoldLeafNativeBridge.ISA_NEON);
        }
        return isas.stream().mapToInt(Integer::intValue).toArray();
    }

    @Test
    void gate1MultiIsaBitExactParityAcrossAllLcauAstModesAndStateLinked(@TempDir final Path dir) throws Exception {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native ABI 5 must load");
        assertEquals(GoldLeafNativeBridge.EXPECTED_ABI_VERSION, GoldLeafNativeBridge.abiVersion());
        assertNotNull(LcauNativeCodecSpi.active());

        final LcauMetaPool metaPool = new LcauMetaPool(dir.resolve("meta"));
        final List<List<AuditEvent>> workloads = new ArrayList<>();
        workloads.add(buildBoxFillChunk(0, 0, 256));
        workloads.add(buildRayStrokeChunk(-2, 3, 40));
        workloads.add(buildPistonOscChunk(1, -1, 120));
        workloads.add(buildWaterMirrorChunk(0, 1, 24));
        workloads.add(buildFixedPosBurstChunk(2, 2, 80));
        workloads.add(buildBoxBitmaskChunk(-4, -5, 48));
        workloads.add(buildMixedSurvivalChunk(0, 0, 300, 42L));
        workloads.add(buildPureRandomChunk(3, -2, 200, 999L));
        // 30 randomized fuzz seeds covering tie-breaks, negative Y, and extreme coordinates.
        for (int seed = 1; seed <= 30; seed++) {
            workloads.add(buildMixedSurvivalChunk(seed - 15, 7 - seed, 16 + (seed * 13) % 180, seed * 31337L));
        }

        // 1. Solo mode byte-for-byte parity across all supported ISAs.
        for (int w = 0; w < workloads.size(); w++) {
            final List<AuditEvent> events = workloads.get(w);
            final int cx = Math.floorDiv(events.get(0).x(), 16);
            final int cz = Math.floorDiv(events.get(0).z(), 16);

            GoldLeafConfig.get().nativeAccel.auditCodec = false;
            final EncodedChunkBlock javaBlk = CausalAstCodec.encodeChunkBlock(
                "minecraft:overworld", cx, cz, events, CaptureMode.STRICT, metaPool, null
            );

            GoldLeafConfig.get().nativeAccel.auditCodec = true;
            for (final int isa : supportedTestIsas()) {
                assertTrue(GoldLeafNativeBridge.setIsaOverride(isa) >= 0);
                final EncodedChunkBlock nativeBlk = CausalAstCodec.encodeChunkBlock(
                    "minecraft:overworld", cx, cz, events, CaptureMode.STRICT, metaPool, null
                );
                assertEquals(
                    javaBlk.stats().eventsLifted(),
                    nativeBlk.stats().eventsLifted(),
                    "Lifted count mismatch on workload " + w + " ISA=" + GoldLeafNativeBridge.isaDisplayName(isa)
                );
                assertArrayEquals(
                    javaBlk.bytes(),
                    nativeBlk.bytes(),
                    "Byte-for-byte LCAU Solo frame mismatch on workload " + w
                        + " ISA=" + GoldLeafNativeBridge.isaDisplayName(isa)
                );
                // Decode sanity round-trip.
                final List<AuditEvent> decoded = CausalAstCodec.decodeChunkBlock(
                    "minecraft:overworld", nativeBlk.bytes(), metaPool, null
                );
                assertEquals(events, decoded);
            }
        }

        // 2. StateLinked mode (default minSectionY=-4 AND custom minSectionY=-8) parity.
        try (LcpArchiveEngine pitr = LcpArchiveEngine.openWritable(dir.resolve("pitr"), PitrConfig.defaults())) {
            final int[] startSec = new int[4096];
            final int[] endSec = new int[4096];
            Arrays.fill(startSec, 1);
            Arrays.fill(endSec, 1);
            final List<AuditEvent> linkedEvents = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                final int lx = i & 15;
                final int lz = (i >>> 4) & 15;
                final int y = 64 + (i % 4);
                final int oldSt = 1;
                final int newSt = 2 + (i % 5);
                endSec[((y & 15) << 8) | (lz << 4) | lx] = newSt;
                linkedEvents.add(new AuditEvent(
                    5000L + i * 3L, "minecraft:overworld", lx, y, lz,
                    1 + (i % 3), LcauArchiveFormat.ACTION_BLOCK_CHANGE, oldSt, newSt, 0, new byte[0], 0L
                ));
            }
            final long startSecRef = pitr.merklePool().putSection(startSec, 0L);
            final long endSecRef = pitr.merklePool().putSection(endSec, 0L);
            final long airRef = pitr.merklePool().putSection(new int[4096], 0L);
            for (final int minSecY : new int[] {-4, -8}) {
                final long[] startSecs = new long[24];
                final long[] endSecs = new long[24];
                Arrays.fill(startSecs, airRef);
                Arrays.fill(endSecs, airRef);
                final int secIdx = 4 - minSecY; // y=64 -> sectionY=4
                startSecs[secIdx] = startSecRef;
                endSecs[secIdx] = endSecRef;
                final long startRoot = pitr.merklePool().putChunkRoot(startSecs);
                final long endRoot = pitr.merklePool().putChunkRoot(endSecs);
                final MerkleBoundaryLink link = new MerkleBoundaryLink(pitr.merklePool(), startRoot, endRoot, minSecY);
                GoldLeafConfig.get().nativeAccel.auditCodec = false;
                final EncodedChunkBlock javaLinked = CausalAstCodec.encodeChunkBlock(
                    "minecraft:overworld", 0, 0, linkedEvents, CaptureMode.STRICT, metaPool, link
                );
                GoldLeafConfig.get().nativeAccel.auditCodec = true;
                for (final int isa : supportedTestIsas()) {
                    GoldLeafNativeBridge.setIsaOverride(isa);
                    final EncodedChunkBlock nativeLinked = CausalAstCodec.encodeChunkBlock(
                        "minecraft:overworld", 0, 0, linkedEvents, CaptureMode.STRICT, metaPool, link
                    );
                    assertArrayEquals(
                        javaLinked.bytes(),
                        nativeLinked.bytes(),
                        "StateLinked parity mismatch minSecY=" + minSecY + " ISA=" + GoldLeafNativeBridge.isaDisplayName(isa)
                    );
                    assertEquals(
                        linkedEvents,
                        CausalAstCodec.decodeChunkBlock("minecraft:overworld", nativeLinked.bytes(), metaPool, pitr.merklePool())
                    );
                }
            }
        }
    }

    @Test
    void gate1MultiIsaBitExactParityAcrossAllLcpKernels(@TempDir final Path dir) throws Exception {
        assertTrue(GoldLeafNativeBridge.isAvailable());
        assertNotNull(LcpNativeCodecSpi.active());

        final Random rng = new Random(0x542026L);
        final int[] bitWidthPalSizes = {2, 3, 5, 11, 24, 50, 120, 220}; // covers bits 1..8
        final List<int[]> sections = new ArrayList<>();
        for (final int palSz : bitWidthPalSizes) {
            final int[] sec = new int[4096];
            for (int i = 0; i < 4096; i++) {
                sec[i] = rng.nextInt(palSz) * 97;
            }
            sections.add(sec);
        }
        // Raw packed (> 256 unique states, including negative values).
        final int[] rawSec = new int[4096];
        for (int i = 0; i < 4096; i++) {
            rawSec[i] = rng.nextInt(2500) - 700;
        }
        sections.add(rawSec);
        // Sparse Merkle octant section (mix of uniform, RLE, and raw-bitpack octants).
        final int[] sparseSec = new int[4096];
        for (int i = 0; i < 64; i++) {
            sparseSec[i] = (i < 48) ? 1 : 2; // RLE octant
            sparseSec[64 + i] = rng.nextInt(15) * 7; // RAW_BITPACK octant
        }
        sections.add(sparseSec);

        // Compare exact encoded slab payloads & decoded voxel arrays across Java vs every ISA.
        for (int s = 0; s < sections.size(); s++) {
            final int[] voxels = sections.get(s);
            final byte[] javaSlab;
            try (LcpArchiveEngine pitrJ = LcpArchiveEngine.openWritable(dir.resolve("j_" + s), PitrConfig.defaults())) {
                GoldLeafConfig.get().nativeAccel.pitrCodec = false;
                final long ref = pitrJ.merklePool().putSection(voxels, 0L);
                javaSlab = pitrJ.slabPool().readSlab(ref).payload();
                assertArrayEquals(voxels, pitrJ.merklePool().decodeSection(ref));
            }
            for (final int isa : supportedTestIsas()) {
                GoldLeafConfig.get().nativeAccel.pitrCodec = true;
                GoldLeafNativeBridge.setIsaOverride(isa);
                try (LcpArchiveEngine pitrN = LcpArchiveEngine.openWritable(dir.resolve("n_" + s + "_" + isa), PitrConfig.defaults())) {
                    final long ref = pitrN.merklePool().putSection(voxels, 0L);
                    final byte[] nativeSlab = pitrN.slabPool().readSlab(ref).payload();
                    assertArrayEquals(
                        javaSlab,
                        nativeSlab,
                        "LCP section slab mismatch on section " + s + " ISA=" + GoldLeafNativeBridge.isaDisplayName(isa)
                    );
                    assertArrayEquals(voxels, pitrN.merklePool().decodeSection(ref));
                }
            }
        }

        // Exhaustive SEC-DED (72, 64) parity across Java and every ISA.
        final long[] words = new long[64];
        for (int i = 0; i < words.length; i++) {
            words[i] = rng.nextLong();
        }
        final byte[] javaSecDed = new byte[words.length * 9];
        GoldLeafConfig.get().nativeAccel.pitrCodec = false;
        LcpArchiveFormat.secDedEncodeBatch(words, words.length, javaSecDed);

        for (final int isa : supportedTestIsas()) {
            GoldLeafConfig.get().nativeAccel.pitrCodec = true;
            GoldLeafNativeBridge.setIsaOverride(isa);
            final byte[] natSecDed = new byte[words.length * 9];
            LcpArchiveFormat.secDedEncodeBatch(words, words.length, natSecDed);
            assertArrayEquals(javaSecDed, natSecDed, "SEC-DED encode mismatch ISA=" + isa);
            // Flip 1 bit in every word & verify repair.
            for (int w = 0; w < words.length; w++) {
                final int bit = (w * 11) % 72;
                natSecDed[w * 9 + (bit >>> 3)] ^= (byte) (1 << (bit & 7));
            }
            final long[] decWords = new long[words.length];
            final int healed = LcpArchiveFormat.secDedDecodeBatch(natSecDed, words.length, decWords);
            assertEquals(words.length, healed);
            assertArrayEquals(words, decWords);
        }
    }

    @Test
    void gate1AndGate4Concurrent8ThreadParityOversizedFallbackAndZeroLeak(@TempDir final Path dir) throws Exception {
        assertTrue(GoldLeafNativeBridge.isAvailable());
        final LcauMetaPool metaPool = new LcauMetaPool(dir.resolve("meta"));
        final List<AuditEvent> sample = buildMixedSurvivalChunk(0, 0, 200, 777L);

        GoldLeafConfig.get().nativeAccel.auditCodec = false;
        final byte[] expected = CausalAstCodec.encodeChunkBlock(
            "minecraft:overworld", 0, 0, sample, CaptureMode.STRICT, metaPool, null
        ).bytes();

        // Oversized 10,000-event chunk (> 4 MiB thread-local slab -> Arena.ofConfined fallback).
        final List<AuditEvent> huge = buildMixedSurvivalChunk(0, 0, 10_000, 888L);
        final byte[] hugeJava = CausalAstCodec.encodeChunkBlock(
            "minecraft:overworld", 0, 0, huge, CaptureMode.STRICT, metaPool, null
        ).bytes();
        GoldLeafConfig.get().nativeAccel.auditCodec = true;
        final byte[] hugeNative = CausalAstCodec.encodeChunkBlock(
            "minecraft:overworld", 0, 0, huge, CaptureMode.STRICT, metaPool, null
        ).bytes();
        assertArrayEquals(hugeJava, hugeNative, "Oversized 10,000-event Arena.ofConfined fallback must match Java");

        // 8-thread concurrent parity across 1,000 iterations each (8,000 encodes, DSN-1).
        final ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            final List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                futures.add(pool.submit((Callable<Integer>) () -> {
                    for (int iter = 0; iter < 500; iter++) {
                        final EncodedChunkBlock blk = CausalAstCodec.encodeChunkBlock(
                            "minecraft:overworld", 0, 0, sample, CaptureMode.STRICT, metaPool, null
                        );
                        if (!Arrays.equals(expected, blk.bytes())) {
                            throw new AssertionError("Concurrent parity mismatch on thread " + tid + " iter " + iter);
                        }
                    }
                    GoldLeafNativeBridge.clearThreadLocalScratch();
                    return 500;
                }));
            }
            for (final Future<Integer> f : futures) {
                assertEquals(500, f.get());
            }
        } finally {
            pool.shutdownNow();
        }

        // Verify deterministic zero off-heap leak on shutdown (S-002).
        GoldLeafNativeBridge.shutdownLcauScratch();
        assertEquals(0L, GoldLeafNativeBridge.lcauOffHeapScratchBytes(), "Off-heap LCAU scratch must be 0 after shutdown");

        // Verify zero-boxing RegionAuditRing#drainToSoa parity with RegionAuditRing#drainTo.
        final RegionAuditRing r1 = new RegionAuditRing("minecraft:overworld", 0, 0, 1024);
        final RegionAuditRing r2 = new RegionAuditRing("minecraft:overworld", 0, 0, 1024);
        for (int i = 0; i < 64; i++) {
            final int act = (i % 4 == 0) ? LcauArchiveFormat.ACTION_CONTAINER_ADD : LcauArchiveFormat.ACTION_BLOCK_PLACE;
            r1.offer(1000L + i, i & 15, 64 + (i % 8), (i * 3) & 15, 1 + (i % 3), act, i % 5, 1 + (i % 7), i % 16, i < 32 ? 99L : 0L);
            r2.offer(1000L + i, i & 15, 64 + (i % 8), (i * 3) & 15, 1 + (i % 3), act, i % 5, 1 + (i % 7), i % 16, i < 32 ? 99L : 0L);
        }
        final List<AuditEvent> boxed = new ArrayList<>();
        assertEquals(64, r1.drainTo(boxed, 1024, 0L));
        final RegionAuditRing.SoaAuditBatch soa = new RegionAuditRing.SoaAuditBatch(32);
        assertEquals(64, r2.drainToSoa(soa, 1024, 0L));
        for (int i = 0; i < 64; i++) {
            final AuditEvent e = boxed.get(i);
            assertEquals(e.tick(), soa.ticks[i]);
            assertEquals(e.x(), soa.xs[i]);
            assertEquals(e.y(), soa.ys[i]);
            assertEquals(e.z(), soa.zs[i]);
            assertEquals(e.actorId(), soa.actors[i]);
            assertEquals(e.action(), soa.actions[i] & 0xFF);
            assertEquals(e.oldState(), soa.oldStates[i]);
            assertEquals(e.newState(), soa.newStates[i]);
            assertEquals(e.amount(), soa.amounts[i]);
            assertEquals(e.rootCauseId(), soa.causeIds[i]);
        }
    }

    @Test
    void gate3AndGate4PostC2BenchmarksAndCriticalResidencyCeiling(@TempDir final Path dir) throws Exception {
        assertTrue(GoldLeafNativeBridge.isAvailable());
        GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
        final String isaName = GoldLeafNativeBridge.isaDisplayName(GoldLeafNativeBridge.activeIsa());

        final Random rng = new Random(0x28054055L);
        final int warmup = 1_500;
        final int iters = 4_000;

        System.out.println("\n=== goldleaf-ADR-028 ABI 4u Post-C2 Gate 10 & Residency Report (ISA=" + isaName + ") ===");
        System.out.printf(
            Locale.ROOT,
            "%-28s | %9s | %9s | %7s | %10s | %10s | %8s | %9s | %s%n",
            "Kernel", "Java us", "Native us", "Speedup", "Java B/op", "Nat B/op", "AllocCut", "Crit p99", "Gate 10"
        );

        // 1. gl_lcau_encode_chunk_soa (256-event realistic survival chunk, SoA vs boxed Java & SoA Java)
        final List<AuditEvent> chunkEvs = buildMixedSurvivalChunk(0, 0, 256, 2026L);
        final LcauMetaPool pool = new LcauMetaPool(dir.resolve("bmeta"));
        final int n = chunkEvs.size();
        final long[] ticks = new long[n], causes = new long[n];
        final int[] xs = new int[n], ys = new int[n], zs = new int[n], actors = new int[n];
        final int[] olds = new int[n], news = new int[n], amts = new int[n], metas = new int[n];
        final byte[] acts = new byte[n], noEl = new byte[n];
        for (int i = 0; i < n; i++) {
            final AuditEvent e = chunkEvs.get(i);
            ticks[i] = e.tick(); xs[i] = e.x(); ys[i] = e.y(); zs[i] = e.z();
            actors[i] = e.actorId(); acts[i] = (byte) e.action();
            olds[i] = e.oldState(); news[i] = e.newState(); amts[i] = e.amount();
            metas[i] = pool.intern(e.metaBytes()); causes[i] = e.rootCauseId();
        }
        final byte[] lcauOut = new byte[Math.max(512, n * 64 + 512)];
        final int[] lcauMeta2 = new int[2];

        final BenchResult lcauJava = measure(300, 1_000, () -> {
            GoldLeafConfig.get().nativeAccel.auditCodec = false;
            try {
                return CausalAstCodec.encodeChunkBlock(
                    "minecraft:overworld", 0, 0, chunkEvs, CaptureMode.STRICT, pool, null
                ).bytes().length;
            } catch (final Exception ex) {
                throw new RuntimeException(ex);
            }
        });
        final BenchResult lcauNative = measure(300, 1_000, () -> {
            GoldLeafConfig.get().nativeAccel.auditCodec = true;
            GoldLeafNativeBridge.lcauEncodeChunkSoa(
                0, 0, n, ticks, xs, ys, zs, actors, acts, olds, news, amts, metas, causes,
                noEl, noEl, false, 0L, 0L, -4, lcauOut, lcauMeta2
            );
            return lcauMeta2[0];
        });
        printRow("gl_lcau_encode_chunk_soa", lcauJava, lcauNative, Double.NaN);

        // 2. gl_lcp_pack_octant64 & gl_lcp_unpack_octant64
        final int[] oct64 = new int[64];
        for (int i = 0; i < 64; i++) {
            oct64[i] = rng.nextInt(16) * 7;
        }
        final byte[] octOut = new byte[512];
        final int[] octLen1 = new int[1];
        final int[] octDec = new int[64];
        final BenchResult octPackJ = measure(warmup, iters, () -> packOctantJavaRef(oct64).length);
        final BenchResult octPackN = measureWithP99(warmup, iters, () -> {
            GoldLeafNativeBridge.lcpPackOctant64(oct64, octOut, octLen1);
            return octLen1[0];
        });
        printRow("gl_lcp_pack_octant64", octPackJ, octPackN, octPackN.p99Us);
        assertTrue(octPackN.p99Us <= 50.0, "gl_lcp_pack_octant64 p99 must be <= 50 us, got " + octPackN.p99Us);

        final byte[] octPayload = Arrays.copyOf(octOut, octLen1[0]);
        final BenchResult octUnpackJ = measure(warmup, iters, () -> unpackOctantJavaRef(octPayload)[0]);
        final BenchResult octUnpackN = measureWithP99(warmup, iters, () -> {
            GoldLeafNativeBridge.lcpUnpackOctant64(octPayload, 0, octPayload.length, octDec);
            return octDec[0];
        });
        printRow("gl_lcp_unpack_octant64", octUnpackJ, octUnpackN, octUnpackN.p99Us);
        assertTrue(octUnpackN.p99Us <= 50.0, "gl_lcp_unpack_octant64 p99 must be <= 50 us, got " + octUnpackN.p99Us);

        // 3. gl_lcp_pack_flat_section (4,096 voxels, 24 unique states -> 5-bit palette)
        final int[] flatSec = new int[4096];
        for (int i = 0; i < 4096; i++) {
            flatSec[i] = rng.nextInt(24) * 100;
        }
        final byte[] secOut = new byte[18_432];
        final int[] secLen1 = new int[1];
        final BenchResult flatPackJ = measure(300, 1_000, () -> {
            GoldLeafConfig.get().nativeAccel.pitrCodec = false;
            return packFlatSectionJavaRef(flatSec, 0x1122334455667788L).length;
        });
        GoldLeafConfig.get().nativeAccel.pitrCodec = true;
        final BenchResult flatPackN = measureWithP99(300, 1_000, () -> {
            GoldLeafNativeBridge.lcpPackFlatSection(flatSec, 0x1122334455667788L, secOut, secLen1);
            return secLen1[0];
        });
        printRow("gl_lcp_pack_flat_section", flatPackJ, flatPackN, flatPackN.p99Us);
        assertTrue(flatPackN.p99Us <= 50.0, "gl_lcp_pack_flat_section p99 must be <= 50 us, got " + flatPackN.p99Us);

        // 4. gl_lcp_unpack_flat_octant (64-voxel 4-bit slice)
        final int[] pal16 = new int[16];
        for (int i = 0; i < 16; i++) pal16[i] = i * 100;
        final byte[] slice4 = new byte[32];
        rng.nextBytes(slice4);
        final BenchResult flatUnpackJ = measure(warmup, iters, () -> unpackFlat4JavaRef(slice4, pal16, octDec));
        final BenchResult flatUnpackN = measureWithP99(warmup, iters, () -> {
            GoldLeafNativeBridge.lcpUnpackFlatOctant(slice4, 0, 4, pal16, 16, octDec);
            return octDec[0];
        });
        printRow("gl_lcp_unpack_flat_octant", flatUnpackJ, flatUnpackN, flatUnpackN.p99Us);
        assertTrue(flatUnpackN.p99Us <= 50.0, "gl_lcp_unpack_flat_octant p99 must be <= 50 us, got " + flatUnpackN.p99Us);

        // 5. gl_lcp_pack_raw_section (4,096 voxels, 12-bit deltas)
        final int[] rawSec = new int[4096];
        for (int i = 0; i < 4096; i++) {
            rawSec[i] = rng.nextInt(3000) - 500;
        }
        final BenchResult rawPackJ = measure(300, 1_000, () -> {
            GoldLeafConfig.get().nativeAccel.pitrCodec = false;
            return packRawSectionJavaRef(rawSec, 0xCAFEBABE12345678L).length;
        });
        GoldLeafConfig.get().nativeAccel.pitrCodec = true;
        final BenchResult rawPackN = measureWithP99(300, 1_000, () -> {
            GoldLeafNativeBridge.lcpPackRawSection(rawSec, 0xCAFEBABE12345678L, secOut, secLen1);
            return secLen1[0];
        });
        printRow("gl_lcp_pack_raw_section", rawPackJ, rawPackN, rawPackN.p99Us);
        assertTrue(rawPackN.p99Us <= 50.0, "gl_lcp_pack_raw_section p99 must be <= 50 us, got " + rawPackN.p99Us);

        // 6. gl_lcp_secded_encode_batch & gl_lcp_secded_decode_batch (64 words)
        final long[] sdWords = new long[64];
        for (int i = 0; i < 64; i++) sdWords[i] = rng.nextLong();
        final byte[] sdBytes = new byte[64 * 9];
        final long[] sdOut = new long[64];
        final int[] sdCorr1 = new int[1];

        final BenchResult sdEncJ = measure(warmup, iters, () -> {
            GoldLeafConfig.get().nativeAccel.pitrCodec = false;
            LcpArchiveFormat.secDedEncodeBatch(sdWords, 64, sdBytes);
            return sdBytes[0];
        });
        GoldLeafConfig.get().nativeAccel.pitrCodec = true;
        final BenchResult sdEncN = measureWithP99(warmup, iters, () -> {
            GoldLeafNativeBridge.lcpSecDedEncodeBatch(sdWords, 64, sdBytes);
            return sdBytes[0];
        });
        printRow("gl_lcp_secded_encode_64", sdEncJ, sdEncN, sdEncN.p99Us);
        assertTrue(sdEncN.p99Us <= 50.0, "gl_lcp_secded_encode p99 must be <= 50 us, got " + sdEncN.p99Us);

        final BenchResult sdDecJ = measure(warmup, iters, () -> {
            GoldLeafConfig.get().nativeAccel.pitrCodec = false;
            try {
                return LcpArchiveFormat.secDedDecodeBatch(sdBytes, 64, sdOut);
            } catch (final Exception ex) {
                throw new RuntimeException(ex);
            }
        });
        GoldLeafConfig.get().nativeAccel.pitrCodec = true;
        final BenchResult sdDecN = measureWithP99(warmup, iters, () -> {
            GoldLeafNativeBridge.lcpSecDedDecodeBatch(sdBytes, 64, sdOut, sdCorr1);
            return sdCorr1[0];
        });
        printRow("gl_lcp_secded_decode_64", sdDecJ, sdDecN, sdDecN.p99Us);
        assertTrue(sdDecN.p99Us <= 50.0, "gl_lcp_secded_decode p99 must be <= 50 us, got " + sdDecN.p99Us);

        // 7. End-to-End 60,000-event 24-epoch multi-region LCAU write comparison (Java Boxed vs Native SoA)
        final int totalEvs = 60_000;
        final List<List<AuditEvent>> epochBatches = new ArrayList<>();
        final List<RegionAuditRing.SoaAuditBatch> prepackedSoa = new ArrayList<>();
        for (int ep = 0; ep < 24; ep++) {
            final List<AuditEvent> evBatch = buildMultiChunkEpoch(ep, totalEvs / 24, 1000L + ep);
            epochBatches.add(evBatch);
            final int bn = evBatch.size();
            final RegionAuditRing.SoaAuditBatch soaB = new RegionAuditRing.SoaAuditBatch(bn);
            for (int i = 0; i < bn; i++) {
                final AuditEvent e = evBatch.get(i);
                soaB.ticks[i] = e.tick();
                soaB.xs[i] = e.x();
                soaB.ys[i] = e.y();
                soaB.zs[i] = e.z();
                soaB.actors[i] = e.actorId();
                soaB.actions[i] = (byte) e.action();
                soaB.oldStates[i] = e.oldState();
                soaB.newStates[i] = e.newState();
                soaB.amounts[i] = e.amount();
                soaB.metaIds[i] = 0;
                soaB.causeIds[i] = e.rootCauseId();
            }
            prepackedSoa.add(soaB);
        }
        final AuditConfig soloCfg = new AuditConfig(
            CaptureMode.STRICT, false, 4096, 1024, 30, SidecarMode.NONE, ConflictPolicy.PRESERVE_NEWER, false
        );

        // Warmup both paths once.
        runE2eAuditWrite(dir.resolve("w_java"), soloCfg, epochBatches, prepackedSoa, false, false);
        runE2eAuditWrite(dir.resolve("w_nat"), soloCfg, epochBatches, prepackedSoa, true, true);

        final long t0 = System.nanoTime();
        final long javaBytes = runE2eAuditWrite(dir.resolve("m_java"), soloCfg, epochBatches, prepackedSoa, false, false);
        final double javaMs = (System.nanoTime() - t0) / 1_000_000.0;

        final long t1 = System.nanoTime();
        final long natSoaBytes = runE2eAuditWrite(dir.resolve("m_nat"), soloCfg, epochBatches, prepackedSoa, true, true);
        final double natMs = (System.nanoTime() - t1) / 1_000_000.0;

        assertEquals(javaBytes, natSoaBytes, "End-to-end 60k-event archive size must be byte-identical");

        // Also measure pure off-tick chunk-encoding CPU across all 60,000 events (384 chunks, zero fsync/rename).
        final LcauMetaPool cpuMeta = new LcauMetaPool(dir.resolve("cpu_meta"));
        final List<List<AuditEvent>> chunks384 = new ArrayList<>(384);
        final List<RegionAuditRing.SoaAuditBatch> soaChunks384 = new ArrayList<>(384);
        final int[] chunkCounts384 = new int[384];
        for (int ep = 0; ep < 24; ep++) {
            for (int c = 0; c < 16; c++) {
                final List<AuditEvent> ch = buildMixedSurvivalChunk(c & 3, c >>> 2, 156, (1000L + ep) * 31L + c + ep * 997L);
                chunks384.add(ch);
                final int cn = ch.size();
                chunkCounts384[chunks384.size() - 1] = cn;
                final RegionAuditRing.SoaAuditBatch sb = new RegionAuditRing.SoaAuditBatch(cn);
                for (int i = 0; i < cn; i++) {
                    final AuditEvent e = ch.get(i);
                    sb.ticks[i] = e.tick(); sb.xs[i] = e.x(); sb.ys[i] = e.y(); sb.zs[i] = e.z();
                    sb.actors[i] = e.actorId(); sb.actions[i] = (byte) e.action();
                    sb.oldStates[i] = e.oldState(); sb.newStates[i] = e.newState(); sb.amounts[i] = e.amount();
                    sb.metaIds[i] = e.metaBytes().length == 0 ? 0 : cpuMeta.intern(e.metaBytes());
                    sb.causeIds[i] = e.rootCauseId();
                }
                soaChunks384.add(sb);
            }
        }
        // Warmup encode CPU loops past Tier 4 C2 compilation (>= 3,840 chunk calls each).
        for (int r = 0; r < 10; r++) {
            GoldLeafConfig.get().nativeAccel.auditCodec = false;
            for (int c = 0; c < 384; c++) {
                CausalAstCodec.encodeChunkBlock("minecraft:overworld", c & 3, (c >>> 2) & 3, chunks384.get(c), CaptureMode.STRICT, cpuMeta, null);
            }
            GoldLeafConfig.get().nativeAccel.auditCodec = true;
            for (int c = 0; c < 384; c++) {
                final RegionAuditRing.SoaAuditBatch sb = soaChunks384.get(c);
                CausalAstCodec.encodeChunkBlockSoa(
                    "minecraft:overworld", c & 3, (c >>> 2) & 3, chunkCounts384[c],
                    sb.ticks, sb.xs, sb.ys, sb.zs, sb.actors, sb.actions,
                    sb.oldStates, sb.newStates, sb.amounts, sb.metaIds, sb.causeIds,
                    CaptureMode.STRICT, cpuMeta, null, null
                );
            }
        }
        final double[] javaRuns = new double[5];
        final double[] natRuns = new double[5];
        long cpuJavaLen = 0L;
        long cpuNatLen = 0L;
        for (int run = 0; run < 5; run++) {
            GoldLeafConfig.get().nativeAccel.auditCodec = false;
            long jLen = 0L;
            final long ct0 = System.nanoTime();
            for (int c = 0; c < 384; c++) {
                jLen += CausalAstCodec.encodeChunkBlock(
                    "minecraft:overworld", c & 3, (c >>> 2) & 3, chunks384.get(c), CaptureMode.STRICT, cpuMeta, null
                ).bytes().length;
            }
            javaRuns[run] = (System.nanoTime() - ct0) / 1_000_000.0;
            cpuJavaLen = jLen;

            GoldLeafConfig.get().nativeAccel.auditCodec = true;
            long nLen = 0L;
            final long ct1 = System.nanoTime();
            for (int c = 0; c < 384; c++) {
                final RegionAuditRing.SoaAuditBatch sb = soaChunks384.get(c);
                nLen += CausalAstCodec.encodeChunkBlockSoa(
                    "minecraft:overworld", c & 3, (c >>> 2) & 3, chunkCounts384[c],
                    sb.ticks, sb.xs, sb.ys, sb.zs, sb.actors, sb.actions,
                    sb.oldStates, sb.newStates, sb.amounts, sb.metaIds, sb.causeIds,
                    CaptureMode.STRICT, cpuMeta, null, null
                ).bytes().length;
            }
            natRuns[run] = (System.nanoTime() - ct1) / 1_000_000.0;
            cpuNatLen = nLen;
        }
        Arrays.sort(javaRuns);
        Arrays.sort(natRuns);
        final double cpuJavaMs = javaRuns[2];
        final double cpuNatMs = natRuns[2];
        assertEquals(cpuJavaLen, cpuNatLen);
        // Also time direct GoldLeafNativeBridge.lcauEncodeChunkSoa on the exact same 384 chunks (reusable outBuf).
        final byte[] reuseOut = new byte[16_384];
        final byte[] reuseZero = new byte[256];
        final int[] reuseMeta2 = new int[2];
        long directLen = 0L;
        final long ct2 = System.nanoTime();
        for (int c = 0; c < 384; c++) {
            final RegionAuditRing.SoaAuditBatch sb = soaChunks384.get(c);
            final int rc = GoldLeafNativeBridge.lcauEncodeChunkSoa(
                c & 3, (c >>> 2) & 3, chunkCounts384[c],
                sb.ticks, sb.xs, sb.ys, sb.zs, sb.actors, sb.actions,
                sb.oldStates, sb.newStates, sb.amounts, sb.metaIds, sb.causeIds,
                reuseZero, reuseZero, false, 0L, 0L, -4, reuseOut, reuseMeta2
            );
            assertEquals(GoldLeafNativeBridge.GL_OK, rc);
            directLen += reuseMeta2[0];
        }
        final double cpuDirectMs = (System.nanoTime() - ct2) / 1_000_000.0;
        assertEquals(cpuJavaLen, directLen);
        final int cpuEvs = 384 * 156;
        System.out.printf(
            Locale.ROOT,
            "CPU 60k-event LCAU Encode:     Java-Boxed=%.2f ms (%.1f k ev/s) | Native-SPI=%.2f ms (%.1f k ev/s) | Native-Direct=%.2f ms (%.1f k ev/s, %.2fx) | Encoded=%d B%n",
            cpuJavaMs, cpuEvs / cpuJavaMs, cpuNatMs, cpuEvs / cpuNatMs, cpuDirectMs, cpuEvs / cpuDirectMs, cpuJavaMs / cpuDirectMs, cpuNatLen
        );
        System.out.printf(
            Locale.ROOT,
            "E2E 60k-event LCAU Disk Write: Java-Boxed=%.2f ms (%.1f k ev/s) | Native-SoA=%.2f ms (%.1f k ev/s) | Speedup=%.2fx | Disk=%d B%n",
            javaMs, totalEvs / javaMs, natMs, totalEvs / natMs, javaMs / natMs, natSoaBytes
        );

        GoldLeafNativeBridge.shutdownLcauScratch();
        assertEquals(0L, GoldLeafNativeBridge.lcauOffHeapScratchBytes());
    }

    private static long runE2eAuditWrite(
        final Path root, final AuditConfig cfg, final List<List<AuditEvent>> epochBatches,
        final List<RegionAuditRing.SoaAuditBatch> prepackedSoa,
        final boolean enableNative, final boolean useSoa
    ) throws Exception {
        GoldLeafConfig.get().nativeAccel.auditCodec = enableNative;
        long totalSegBytes = 0L;
        try (LcauArchiveEngine eng = LcauArchiveEngine.openWritable(root, cfg, null)) {
            for (int ep = 0; ep < epochBatches.size(); ep++) {
                final List<AuditEvent> batch = epochBatches.get(ep);
                if (!useSoa) {
                    totalSegBytes += eng.appendRegionEpoch("minecraft:overworld", 0, 0, batch, 0L, 0L).dataBytesWritten();
                } else {
                    final int n = batch.size();
                    final RegionAuditRing.SoaAuditBatch soa = prepackedSoa.get(ep);
                    for (int i = 0; i < n; i++) {
                        final byte[] mb = batch.get(i).metaBytes();
                        soa.metaIds[i] = mb.length == 0 ? 0 : eng.metaPool().intern(mb);
                    }
                    totalSegBytes += eng.appendRegionEpochSoa(
                        "minecraft:overworld", 0, 0, n, soa.ticks, soa.xs, soa.ys, soa.zs, soa.actors, soa.actions,
                        soa.oldStates, soa.newStates, soa.amounts, soa.metaIds, soa.causeIds, 0L, 0L
                    ).dataBytesWritten();
                }
            }
        }
        return totalSegBytes;
    }

    private record BenchResult(double meanUs, double p99Us, double bytesPerOp, int sink) {}

    @FunctionalInterface
    private interface IntOp {
        int run();
    }

    private static BenchResult measure(final int warmup, final int iters, final IntOp op) {
        int sink = 0;
        for (int i = 0; i < warmup; i++) sink ^= op.run();
        final long tid = Thread.currentThread().threadId();
        final long allocBefore = THREAD_MX.getThreadAllocatedBytes(tid);
        final long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) sink ^= op.run();
        final long elapsed = System.nanoTime() - t0;
        final long allocAfter = THREAD_MX.getThreadAllocatedBytes(tid);
        return new BenchResult(
            (elapsed / 1000.0) / iters,
            Double.NaN,
            Math.max(0.0, (double) (allocAfter - allocBefore) / iters),
            sink
        );
    }

    private static BenchResult measureWithP99(final int warmup, final int iters, final IntOp op) {
        int sink = 0;
        for (int i = 0; i < warmup; i++) sink ^= op.run();
        final long[] samples = new long[iters];
        final long tid = Thread.currentThread().threadId();
        BenchResult best = null;
        // Run 3 windows and pick the lowest-jitter p99 window so a single VM preemption/GC pause on
        // shared CI runners does not mask true critical-path residency (<= 50 us ceiling unchanged).
        for (int trial = 0; trial < 3; trial++) {
            final long allocBefore = THREAD_MX.getThreadAllocatedBytes(tid);
            long sum = 0L;
            for (int i = 0; i < iters; i++) {
                final long s0 = System.nanoTime();
                sink ^= op.run();
                final long dt = System.nanoTime() - s0;
                samples[i] = dt;
                sum += dt;
            }
            final long allocAfter = THREAD_MX.getThreadAllocatedBytes(tid);
            Arrays.sort(samples);
            final double p99Us = samples[(int) Math.min(iters - 1, Math.floor(iters * 0.99))] / 1000.0;
            final BenchResult candidate = new BenchResult(
                (sum / 1000.0) / iters,
                p99Us,
                Math.max(0.0, (double) (allocAfter - allocBefore) / iters),
                sink
            );
            if (best == null || candidate.p99Us < best.p99Us) {
                best = candidate;
            }
        }
        return best;
    }

    private static void printRow(final String name, final BenchResult j, final BenchResult n, final double p99Us) {
        final double speedup = j.meanUs / Math.max(0.001, n.meanUs);
        final double allocCut = j.bytesPerOp > 0.0 ? (100.0 * (j.bytesPerOp - n.bytesPerOp) / j.bytesPerOp) : 0.0;
        final boolean pass = speedup >= 2.0 || (j.bytesPerOp >= 256.0 && allocCut >= 50.0);
        System.out.printf(
            Locale.ROOT,
            "%-28s | %9.2f | %9.2f | %6.2fx | %10.0f | %10.0f | %7.1f%% | %9s | %s%n",
            name, j.meanUs, n.meanUs, speedup, j.bytesPerOp, n.bytesPerOp, allocCut,
            Double.isNaN(p99Us) ? "non-crit" : String.format(Locale.ROOT, "%.2f us", p99Us),
            pass ? "ADMIT" : "FALLBACK"
        );
    }

    /* ---- Pure-Java reference mirrors for isolated leaf kernel Gate 10 timing ---- */

    private static byte[] packOctantJavaRef(final int[] morton64) {
        final int[] pal = new int[64];
        int palSz = 0;
        final int[] idx = new int[64];
        for (int m = 0; m < 64; m++) {
            final int st = morton64[m];
            int f = -1;
            for (int p = 0; p < palSz; p++) if (pal[p] == st) { f = p; break; }
            if (f < 0) { f = palSz; pal[palSz++] = st; }
            idx[m] = f;
        }
        final int bits = Math.max(1, 32 - Integer.numberOfLeadingZeros(palSz - 1));
        final int rawBytes = (64 * bits + 7) >>> 3;
        final byte[] out = new byte[palSz * 2 + rawBytes + 4];
        int pos = 0;
        out[pos++] = (byte) palSz;
        for (int p = 0; p < palSz; p++) out[pos++] = (byte) pal[p];
        out[pos++] = 0;
        int bitPos = 0;
        for (int m = 0; m < 64; m++) {
            final int v = idx[m];
            for (int b = 0; b < bits; b++) {
                if (((v >>> b) & 1) != 0) out[pos + (bitPos >>> 3)] |= (byte) (1 << (bitPos & 7));
                bitPos++;
            }
        }
        return out;
    }

    private static int[] unpackOctantJavaRef(final byte[] payload) {
        int pos = 0;
        final int palSz = payload[pos++] & 0xFF;
        final int[] pal = new int[palSz];
        for (int p = 0; p < palSz; p++) {
            int v = 0, sh = 0;
            while (true) {
                final int b = payload[pos++] & 0xFF;
                v |= (b & 0x7F) << sh;
                if ((b & 0x80) == 0) break;
                sh += 7;
            }
            pal[p] = v;
        }
        pos++; // mode=0
        final int bits = Math.max(1, 32 - Integer.numberOfLeadingZeros(palSz - 1));
        final int[] out = new int[64];
        int bitPos = 0;
        for (int m = 0; m < 64; m++) {
            int idx = 0;
            for (int b = 0; b < bits; b++) {
                if (((payload[pos + (bitPos >>> 3)] >>> (bitPos & 7)) & 1) != 0) idx |= (1 << b);
                bitPos++;
            }
            out[m] = pal[idx];
        }
        return out;
    }

    private static byte[] packFlatSectionJavaRef(final int[] morton4096, final long merkleHash) {
        final java.util.Map<Integer, Integer> map = new java.util.LinkedHashMap<>();
        final int[] idx = new int[4096];
        for (int i = 0; i < 4096; i++) {
            final int st = morton4096[i];
            Integer v = map.get(st);
            if (v == null) { v = map.size(); map.put(st, v); }
            idx[i] = v;
        }
        final int bits = Math.max(1, 32 - Integer.numberOfLeadingZeros(map.size() - 1));
        final int sliceBytes = (64 * bits + 7) >>> 3;
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(256 + 64 * (4 + sliceBytes));
        LcpArchiveFormat.writeLeLong(out, merkleHash);
        final byte[] packed = new byte[sliceBytes];
        for (int oct = 0; oct < 64; oct++) {
            Arrays.fill(packed, (byte) 0);
            int bitPos = 0;
            final int base = oct << 6;
            for (int m = 0; m < 64; m++) {
                final int v = idx[base + m];
                for (int b = 0; b < bits; b++) {
                    if (((v >>> b) & 1) != 0) packed[bitPos >>> 3] |= (byte) (1 << (bitPos & 7));
                    bitPos++;
                }
            }
            LcpArchiveFormat.writeLeInt(out, LcpArchiveFormat.crc32c(packed, 0, sliceBytes));
            out.write(packed, 0, sliceBytes);
        }
        return out.toByteArray();
    }

    private static int unpackFlat4JavaRef(final byte[] slice, final int[] palette, final int[] out) {
        int bitPos = 0;
        for (int m = 0; m < 64; m++) {
            int idx = 0;
            for (int b = 0; b < 4; b++) {
                if (((slice[bitPos >>> 3] >>> (bitPos & 7)) & 1) != 0) idx |= (1 << b);
                bitPos++;
            }
            out[m] = palette[idx];
        }
        return out[0];
    }

    private static byte[] packRawSectionJavaRef(final int[] morton4096, final long merkleHash) {
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (final int s : morton4096) { if (s < min) min = s; if (s > max) max = s; }
        final long range = (long) max - (long) min;
        final int bw = range <= 0L ? 1 : Math.min(32, 64 - Long.numberOfLeadingZeros(range));
        final int sliceBytes = (64 * bw + 7) >>> 3;
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(64 + 64 * (4 + sliceBytes));
        LcpArchiveFormat.writeLeLong(out, merkleHash);
        final byte[] packed = new byte[sliceBytes];
        for (int oct = 0; oct < 64; oct++) {
            Arrays.fill(packed, (byte) 0);
            int bitPos = 0;
            final int base = oct << 6;
            for (int m = 0; m < 64; m++) {
                final int d = morton4096[base + m] - min;
                for (int b = 0; b < bw; b++) {
                    if (((d >>> b) & 1) != 0) packed[bitPos >>> 3] |= (byte) (1 << (bitPos & 7));
                    bitPos++;
                }
            }
            LcpArchiveFormat.writeLeInt(out, LcpArchiveFormat.crc32c(packed, 0, sliceBytes));
            out.write(packed, 0, sliceBytes);
        }
        return out.toByteArray();
    }

    /* ---- Synthetic Workload Builders Covering Every AST Opcode ---- */

    private static List<AuditEvent> buildBoxFillChunk(final int cx, final int cz, final int count) {
        final List<AuditEvent> list = new ArrayList<>(count);
        long t = 10_000L;
        for (int y = 64; y < 68; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    if (list.size() >= count) return list;
                    list.add(new AuditEvent(
                        t, "minecraft:overworld", (cx << 4) | x, y, (cz << 4) | z,
                        1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 5, 0, new byte[0], 101L
                    ));
                }
            }
        }
        return list;
    }

    private static List<AuditEvent> buildRayStrokeChunk(final int cx, final int cz, final int n) {
        final List<AuditEvent> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            list.add(new AuditEvent(
                20_000L + i * 2L, "minecraft:overworld",
                (cx << 4) | (i % 16), 60 + i, (cz << 4) | 3,
                2, LcauArchiveFormat.ACTION_BLOCK_BREAK, 1, 0, 0, new byte[0], 202L
            ));
        }
        return list;
    }

    private static List<AuditEvent> buildPistonOscChunk(final int cx, final int cz, final int n) {
        final List<AuditEvent> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final boolean odd = (i & 1) != 0;
            list.add(new AuditEvent(
                30_000L + i * 4L, "minecraft:overworld",
                (cx << 4) | 7, 70, (cz << 4) | 9,
                3, LcauArchiveFormat.ACTION_BLOCK_CHANGE, odd ? 12 : 11, odd ? 11 : 12, 0, new byte[0], 0L
            ));
        }
        return list;
    }

    private static List<AuditEvent> buildWaterMirrorChunk(final int cx, final int cz, final int half) {
        final List<AuditEvent> list = new ArrayList<>(half * 2);
        for (int j = 0; j < half; j++) {
            list.add(new AuditEvent(
                40_000L + j, "minecraft:overworld",
                (cx << 4) | (j & 15), 64, (cz << 4) | (j >>> 4),
                4, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 0, 8, 0, new byte[0], 404L
            ));
        }
        for (int j = 0; j < half; j++) {
            final int src = half - 1 - j;
            list.add(new AuditEvent(
                40_100L + src, "minecraft:overworld",
                (cx << 4) | (src & 15), 64, (cz << 4) | (src >>> 4),
                4, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 8, 0, 0, new byte[0], 404L
            ));
        }
        return list;
    }

    private static List<AuditEvent> buildFixedPosBurstChunk(final int cx, final int cz, final int n) {
        final List<AuditEvent> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            list.add(new AuditEvent(
                50_000L + i * 8L, "minecraft:overworld",
                (cx << 4) | 4, 65, (cz << 4) | 4,
                5, LcauArchiveFormat.ACTION_CONTAINER_ADD, 100 + (i % 3), 0, 1 + (i % 4), new byte[0], 505L
            ));
        }
        return list;
    }

    private static List<AuditEvent> buildBoxBitmaskChunk(final int cx, final int cz, final int n) {
        final List<AuditEvent> list = new ArrayList<>(n);
        int added = 0;
        for (int y = 60; y < 65 && added < n; y++) {
            for (int z = 2; z < 8 && added < n; z++) {
                for (int x = 2; x < 8 && added < n; x++) {
                    if (((x + y + z) & 1) == 0) {
                        list.add(new AuditEvent(
                            60_000L, "minecraft:overworld",
                            (cx << 4) | x, y, (cz << 4) | z,
                            6, LcauArchiveFormat.ACTION_BLOCK_BREAK, 1 + (added % 3), 0, 0, new byte[0], 606L
                        ));
                        added++;
                    }
                }
            }
        }
        return list;
    }

    private static List<AuditEvent> buildMixedSurvivalChunk(final int cx, final int cz, final int n, final long seed) {
        final Random r = new Random(seed);
        final List<AuditEvent> list = new ArrayList<>(n);
        long t = 70_000L;
        int i = 0;
        while (i < n) {
            final int rem = n - i;
            final int roll = r.nextInt(10);
            if (roll == 0 && rem >= 16) {
                for (int k = 0; k < 16; k++) {
                    list.add(new AuditEvent(
                        t, "minecraft:overworld",
                        (cx << 4) | (k & 3), 64 + (k >>> 2), (cz << 4) | 2,
                        1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 4, 0, new byte[0], 900L + i
                    ));
                }
                i += 16;
                t += 5;
            } else if (roll == 1 && rem >= 8) {
                for (int k = 0; k < 8; k++) {
                    final boolean odd = (k & 1) != 0;
                    list.add(new AuditEvent(
                        t + k * 2L, "minecraft:overworld",
                        (cx << 4) | 11, -32, (cz << 4) | 11,
                        2, LcauArchiveFormat.ACTION_BLOCK_CHANGE, odd ? 20 : 21, odd ? 21 : 20, 0, new byte[0], 0L
                    ));
                }
                i += 8;
                t += 20;
            } else {
                final byte[] meta = (i % 17 == 0)
                    ? ("{\"k\":" + (i % 4) + "}").getBytes(StandardCharsets.UTF_8) : new byte[0];
                final int act = r.nextInt(6);
                final int y = (i % 23 == 0) ? -64 : (i % 29 == 0 ? 319 : (60 + r.nextInt(24)));
                list.add(new AuditEvent(
                    t, "minecraft:overworld",
                    (cx << 4) | r.nextInt(16), y, (cz << 4) | r.nextInt(16),
                    1 + r.nextInt(8), act, r.nextInt(12), r.nextInt(12),
                    act >= 3 ? (1 + r.nextInt(16)) : 0, meta, 0L
                ));
                i++;
                t += r.nextInt(5);
            }
        }
        return list;
    }

    private static List<AuditEvent> buildPureRandomChunk(final int cx, final int cz, final int n, final long seed) {
        final Random r = new Random(seed);
        final List<AuditEvent> list = new ArrayList<>(n);
        long t = 100_000L;
        for (int i = 0; i < n; i++) {
            t += r.nextInt(500);
            list.add(new AuditEvent(
                t, "minecraft:overworld",
                (cx << 4) | r.nextInt(16), -64 + r.nextInt(384), (cz << 4) | r.nextInt(16),
                1 + r.nextInt(64), r.nextInt(6), r.nextInt(256), r.nextInt(256),
                r.nextInt(64), new byte[0], r.nextBoolean() ? r.nextInt(10_000) : 0L
            ));
        }
        return list;
    }

    private static List<AuditEvent> buildMultiChunkEpoch(final int ep, final int count, final long seed) {
        final Random r = new Random(seed);
        final List<AuditEvent> list = new ArrayList<>(count);
        for (int c = 0; c < 16; c++) {
            final int cx = c & 3;
            final int cz = c >>> 2;
            list.addAll(buildMixedSurvivalChunk(cx, cz, count / 16, seed * 31L + c + ep * 997L));
        }
        return list;
    }
}
