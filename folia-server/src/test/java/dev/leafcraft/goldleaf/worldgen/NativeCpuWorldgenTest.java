package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapSlabPool;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.BinaryOperator;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptFunction;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptKernel3D;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptModule;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptStmt;
import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.EmitOptions;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.TranspiledArtifact;
import io.github.dailystruggle.bytecode.transpile.CpuSimdCBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.OpenClBackendEmitter;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification suite for Milestone 3 ({@code goldleaf-ADR-029}): config bounds, non-critical FFM
 * Vanilla native CPU worldgen 3-way parity, hybrid CPU/GPU dispatch, and hardened datapack AOT
 * compilation with SHA-256 verification and LRU {@code Arena} eviction.
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-027, goldleaf-ADR-028
 * @trace S-002, S-004, S-005
 */
@org.bukkit.support.environment.VanillaFeature
@DisplayName("Native CPU Worldgen Backend & Hybrid Dispatcher (goldleaf-ADR-029)")
public final class NativeCpuWorldgenTest {

    @Test
    @DisplayName("GoldLeafConfig validates ADR-029 worldgen.* defaults and bounds fail-closed (S-004)")
    void configValidatesAdr029Bounds() throws Exception {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        defaults.validate();
        assertTrue(defaults.worldgen.nativeCpuEnabled);
        assertEquals(4, defaults.worldgen.gpuMinWaveSize);
        assertEquals(2, defaults.worldgen.igpuMinWaveSize);
        assertFalse(defaults.worldgen.hybridCpuSpillover);
        assertFalse(defaults.worldgen.nativeCpuAotCompile);
        assertEquals(30, defaults.worldgen.nativeCpuAotTimeoutSec);
        assertEquals(512, defaults.worldgen.nativeCpuAotMaxMemMb);
        assertEquals(8, defaults.worldgen.nativeCpuAotMaxLoadedLibs);

        final GoldLeafConfig badGpuWave = GoldLeafConfig.defaults();
        badGpuWave.worldgen.gpuMinWaveSize = 0;
        assertThrows(ConfigurateException.class, badGpuWave::validate);

        final GoldLeafConfig badIgpuWave = GoldLeafConfig.defaults();
        badIgpuWave.worldgen.igpuMinWaveSize = 0;
        assertThrows(ConfigurateException.class, badIgpuWave::validate);

        final GoldLeafConfig badTimeoutLow = GoldLeafConfig.defaults();
        badTimeoutLow.worldgen.nativeCpuAotTimeoutSec = 4;
        assertThrows(ConfigurateException.class, badTimeoutLow::validate);

        final GoldLeafConfig badTimeoutHigh = GoldLeafConfig.defaults();
        badTimeoutHigh.worldgen.nativeCpuAotTimeoutSec = 121;
        assertThrows(ConfigurateException.class, badTimeoutHigh::validate);

        final GoldLeafConfig badMem = GoldLeafConfig.defaults();
        badMem.worldgen.nativeCpuAotMaxMemMb = 64;
        assertThrows(ConfigurateException.class, badMem::validate);

        final GoldLeafConfig badLibs = GoldLeafConfig.defaults();
        badLibs.worldgen.nativeCpuAotMaxLoadedLibs = 33;
        assertThrows(ConfigurateException.class, badLibs::validate);
    }

    @Test
    @DisplayName("NativeCpuWorldgenBridge passes ABI handshake, kill-switch, slab close, and 3-way Vanilla parity")
    void bundledVanillaBridgeThreeWayParityAndKillSwitch() {
        assertTrue(NativeCpuWorldgenBridge.isAvailable(), "Bundled libgoldleaf_worldgen_vanilla.so must load");
        assertEquals(NativeCpuWorldgenBridge.EXPECTED_ABI_VERSION, NativeCpuWorldgenBridge.abiVersion());

        try (NativeOffHeapSlabPool pool = new NativeOffHeapSlabPool(2L * NativeCpuWorldgenBridge.DEFAULT_SLAB_BYTES, NativeCpuWorldgenBridge.DEFAULT_SLAB_BYTES)) {
            final int[] dims = {
                NativeCpuWorldgenBridge.DIM_OVERWORLD,
                NativeCpuWorldgenBridge.DIM_NETHER,
                NativeCpuWorldgenBridge.DIM_END
            };
            for (final int dim : dims) {
                final float[] javaCorners = new float[125];
                final float[] scalarCorners = new float[125];
                final float[] autoCorners = new float[125];

                NativeCpuWorldgenBridge.evalDensityGridJava(dim, 0x123456789ABCDEF0L, -64, 48, 128, 4, 4, 5, 5, 5, javaCorners);

                NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_SCALAR);
                assertTrue(NativeCpuWorldgenBridge.evalDensityGrid(dim, 0x123456789ABCDEF0L, -64, 48, 128, 4, 4, 5, 5, 5, scalarCorners, pool));
                final NativeCpuWorldgenBridge.SectionFillResult scalarRes =
                    NativeCpuWorldgenBridge.fillAndPackSection(scalarCorners, 48, 63, 4, pool);

                NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
                assertTrue(NativeCpuWorldgenBridge.evalDensityGrid(dim, 0x123456789ABCDEF0L, -64, 48, 128, 4, 4, 5, 5, 5, autoCorners, pool));
                final NativeCpuWorldgenBridge.SectionFillResult autoRes =
                    NativeCpuWorldgenBridge.fillAndPackSection(autoCorners, 48, 63, 4, pool);

                final NativeCpuWorldgenBridge.SectionFillResult javaRes =
                    NativeCpuWorldgenBridge.fillAndPackSectionJava(javaCorners, 48, 63, 4);

                assertTrue(scalarRes.executedNative());
                assertTrue(autoRes.executedNative());
                assertFalse(javaRes.executedNative());

                for (int i = 0; i < 125; i++) {
                    assertEquals(javaCorners[i], scalarCorners[i], 1e-6f, "Java vs scalar density parity dim=" + dim);
                    assertEquals(scalarCorners[i], autoCorners[i], 0.0f, "Scalar vs AVX2 density parity dim=" + dim);
                }
                assertEquals(javaRes.nonAirCount(), scalarRes.nonAirCount());
                assertEquals(scalarRes.nonAirCount(), autoRes.nonAirCount());
                assertArrayEquals(javaRes.ordinals(), scalarRes.ordinals());
                assertArrayEquals(scalarRes.ordinals(), autoRes.ordinals());
                assertArrayEquals(javaRes.packedLcaBytes(), scalarRes.packedLcaBytes());
                assertArrayEquals(scalarRes.packedLcaBytes(), autoRes.packedLcaBytes());
            }

            // Kill-switch verification
            System.setProperty("goldleaf.native.disable", "true");
            try {
                assertFalse(NativeCpuWorldgenBridge.isAvailable());
                final float[] out = new float[125];
                assertFalse(NativeCpuWorldgenBridge.evalDensityGrid(
                    NativeCpuWorldgenBridge.DIM_OVERWORLD, 1L, 0, 0, 0, 4, 4, 5, 5, 5, out, pool
                ));
            } finally {
                System.clearProperty("goldleaf.native.disable");
            }
        }
    }

    @Test
    @DisplayName("HybridWorldgenDispatcher routes CPU-only, sparse GPU/iGPU, burst GPU, and spillover waves")
    void hybridWorldgenDispatcherRoutingMatrix() {
        final HybridWorldgenDispatcher.Policy policy = new HybridWorldgenDispatcher.Policy(true, 4, 2, false);

        // CPU-only host
        final var cpuOnly = HybridWorldgenDispatcher.decide(policy, 16, false, false, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU, cpuOnly.tier());
        assertTrue(cpuOnly.bypassCoalescerWait());

        final var cpuOnlyNoNative = HybridWorldgenDispatcher.decide(policy, 16, false, false, false, false);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_0_JAVA, cpuOnlyNoNative.tier());
        assertTrue(cpuOnlyNoNative.bypassCoalescerWait());

        // Discrete GPU: sparse (< 4) executes inline on native CPU; burst (>= 4) uses GPU
        final var dgpuSparse = HybridWorldgenDispatcher.decide(policy, 3, true, false, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU, dgpuSparse.tier());
        assertTrue(dgpuSparse.bypassCoalescerWait());

        final var dgpuBurst = HybridWorldgenDispatcher.decide(policy, 4, true, false, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_2_GPU, dgpuBurst.tier());
        assertFalse(dgpuBurst.bypassCoalescerWait());

        // Unified-memory iGPU: lower threshold (2)
        final var igpuSparse = HybridWorldgenDispatcher.decide(policy, 1, true, true, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU, igpuSparse.tier());
        final var igpuBurst = HybridWorldgenDispatcher.decide(policy, 2, true, true, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_2_GPU, igpuBurst.tier());

        // Hybrid CPU spillover when GPU saturated
        final HybridWorldgenDispatcher.Policy spilloverPolicy = new HybridWorldgenDispatcher.Policy(true, 4, 2, true);
        final var spillover = HybridWorldgenDispatcher.decide(spilloverPolicy, 16, true, false, true, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU, spillover.tier());
        assertTrue(spillover.bypassCoalescerWait());
    }

    @Test
    @DisplayName("NativeCpuAotCompiler compiles IR off-tick, rejects corrupt SHA-256, and enforces LRU Arena cap")
    void aotCompilerCompileParityFaultInjectionAndLruEviction(@TempDir final Path tempDir) throws Exception {
        // 1. Disabled config fails soft immediately
        try (NativeCpuAotCompiler disabled = new NativeCpuAotCompiler(
            tempDir.resolve("disabled"),
            new NativeCpuAotCompiler.AotConfig(false, 10, 512, 4, null)
        )) {
            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> res =
                disabled.compileOrLoadAsync(buildSyntheticSeededModule("eval_a", 1.0), EmitOptions.gpuFp64())
                    .get(5, TimeUnit.SECONDS);
            assertTrue(res.isEmpty());
        }

        // 2. Missing compiler fails soft cleanly (S-004)
        try (NativeCpuAotCompiler noCc = new NativeCpuAotCompiler(
            tempDir.resolve("no_cc"),
            new NativeCpuAotCompiler.AotConfig(true, 10, 512, 4, "/nonexistent/goldleaf-cc")
        )) {
            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> res =
                noCc.compileOrLoadAsync(buildSyntheticSeededModule("eval_b", 2.0), EmitOptions.gpuFp64())
                    .get(5, TimeUnit.SECONDS);
            assertTrue(res.isEmpty());
        }

        // 3. End-to-end compile, non-critical FFM execution, LRU eviction cap=1, and corrupt SHA-256 rejection
        final Path cacheDir = tempDir.resolve("live_cache");
        final ConceptModule mod1 = buildSyntheticSeededModule("eval_mod1", 1.5);
        final ConceptModule mod2 = buildSyntheticSeededModule("eval_mod2", 2.5);

        String mod1Key;
        try (NativeCpuAotCompiler compiler = new NativeCpuAotCompiler(
                cacheDir,
                new NativeCpuAotCompiler.AotConfig(true, 30, 512, 1, null)
            );
             NativeOffHeapSlabPool pool = new NativeOffHeapSlabPool(2L * 65536L, 65536L)) {

            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> opt1 =
                compiler.compileOrLoadAsync(mod1, EmitOptions.gpuFp64()).get(30, TimeUnit.SECONDS);
            assertTrue(opt1.isPresent(), "Live AOT compile should succeed when gcc/clang is installed");
            final NativeCpuAotCompiler.LoadedAotLibrary lib1 = opt1.get();
            mod1Key = lib1.cacheKey();

            final double[] out = new double[8];
            assertTrue(lib1.tryInvokeGrid3DFp64Seeded(out, 2, 2, 2, 10.0, 20.0, 30.0, 1.0, 7L, pool));
            int idx = 0;
            for (int gy = 0; gy < 2; gy++) {
                for (int gz = 0; gz < 2; gz++) {
                    for (int gx = 0; gx < 2; gx++) {
                        final double expected = (10.0 + gx) + (20.0 + gy) + (30.0 + gz) + 7.0 + 1.5;
                        assertEquals(expected, out[idx++], 1e-12);
                    }
                }
            }

            // Loading a second module with maxLoadedLibs=1 must evict & close lib1 cleanly ([DSN-1], S-002)
            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> opt2 =
                compiler.compileOrLoadAsync(mod2, EmitOptions.gpuFp64()).get(30, TimeUnit.SECONDS);
            assertTrue(opt2.isPresent());
            assertEquals(1, compiler.loadedLibraryCount());
            assertEquals(1, compiler.evictedCount());
            assertTrue(lib1.isClosed(), "Evicted library Arena must be closed");
            assertFalse(lib1.tryInvokeGrid3DFp64Seeded(out, 2, 2, 2, 0, 0, 0, 1.0, 0L, pool),
                "Retired library must reject subsequent invocations cleanly");
        }

        // 4. Tamper with cached .so digest -> fresh compiler instance must reject on SHA-256 mismatch (S-004)
        final Path shaFile = cacheDir.resolve(mod1Key + ".sha256");
        assertTrue(Files.isRegularFile(shaFile));
        Files.writeString(shaFile, "0".repeat(64), StandardCharsets.UTF_8);

        try (NativeCpuAotCompiler verifier = new NativeCpuAotCompiler(
            cacheDir,
            new NativeCpuAotCompiler.AotConfig(true, 30, 512, 4, null)
        )) {
            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> tampered =
                verifier.compileOrLoadAsync(mod1, EmitOptions.gpuFp64()).get(10, TimeUnit.SECONDS);
            assertTrue(tampered.isEmpty(), "Tampered cached .so must be rejected by SHA-256 verification");
        }
    }

    @Test
    @DisplayName("NativeCpuAotCompiler executes biome climate6 and section palette fill into CompactSectionWritebackBuffer via FFM")
    void biomeClimate6AndSectionPaletteFillFfmParity(@TempDir final Path tempDir) throws Exception {
        final CpuSimdCBackendEmitter emitter = new CpuSimdCBackendEmitter();

        final ConceptFunction biomeEntry = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestBiome",
            "evalBiomeClimate6",
            "(IIIFFFFFF)V",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2),
                new ConceptParam("out_ch0", ConceptType.F32, 3),
                new ConceptParam("out_ch1", ConceptType.F32, 4),
                new ConceptParam("out_ch2", ConceptType.F32, 5),
                new ConceptParam("out_ch3", ConceptType.F32, 6),
                new ConceptParam("out_ch4", ConceptType.F32, 7),
                new ConceptParam("out_ch5", ConceptType.F32, 8)
            ),
            ConceptType.VOID,
            Map.of(),
            List.of(
                new ConceptStmt.Assign("out_ch0", ConceptType.F32, new ConceptExpr.Cast(ConceptType.F32, new ConceptExpr.Var("bx", ConceptType.I32))),
                new ConceptStmt.Assign("out_ch1", ConceptType.F32, new ConceptExpr.Cast(ConceptType.F32, new ConceptExpr.Var("by", ConceptType.I32))),
                new ConceptStmt.Assign("out_ch2", ConceptType.F32, new ConceptExpr.Cast(ConceptType.F32, new ConceptExpr.Var("bz", ConceptType.I32))),
                new ConceptStmt.Assign("out_ch3", ConceptType.F32, new ConceptExpr.FloatConst(0.125f)),
                new ConceptStmt.Assign("out_ch4", ConceptType.F32, new ConceptExpr.FloatConst(-0.25f)),
                new ConceptStmt.Assign("out_ch5", ConceptType.F32, new ConceptExpr.FloatConst(0.5f))
            ),
            true
        );
        final TranspiledArtifact biomeArtifact = emitter.emitFusedBiomeClimate6Module(
            new ConceptModule("test_biome", List.of(), List.of(), biomeEntry, null),
            EmitOptions.gpuFp64()
        );

        final ConceptFunction coarseFn = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestTerrain",
            "gl_coarse_0",
            "(III)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2)
            ),
            ConceptType.F32,
            Map.of(),
            List.of(new ConceptStmt.Return(
                new ConceptExpr.BinaryOp(
                    BinaryOperator.SUB,
                    new ConceptExpr.FloatConst(5.5f),
                    new ConceptExpr.Cast(ConceptType.F32, new ConceptExpr.Var("by", ConceptType.I32)),
                    ConceptType.F32
                )
            )),
            false
        );
        final ConceptFunction terrainEntry = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestTerrain",
            "evalDensity",
            "(IIIF)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2),
                new ConceptParam("c0", ConceptType.F32, 3)
            ),
            ConceptType.F32,
            Map.of(),
            List.of(new ConceptStmt.Return(new ConceptExpr.Var("c0", ConceptType.F32))),
            true
        );
        final TranspiledArtifact terrainArtifact = emitter.emitSectionPaletteFillModule(
            new ConceptModule("test_terrain", List.of(), List.of(coarseFn), terrainEntry, null),
            new OpenClBackendEmitter.CoarseInterpSpec(4, 8, List.of("gl_coarse_0")),
            EmitOptions.gpuFp64()
        );

        try (NativeCpuAotCompiler compiler = new NativeCpuAotCompiler(
            tempDir.resolve("live_worldgen_cache"),
            new NativeCpuAotCompiler.AotConfig(true, 30, 1024, 4, null)
        )) {
            final NativeCpuAotCompiler.LoadedAotLibrary biomeLib =
                compiler.compileArtifactAsync(biomeArtifact).get(30, TimeUnit.SECONDS).orElseThrow();
            final ByteBuffer bb = ByteBuffer.allocateDirect(4 * 4 * 4 * 6 * Float.BYTES).order(ByteOrder.nativeOrder());
            assertTrue(biomeLib.tryInvokeBiomeClimate6Chunk(16, -64, 32, 4, MemorySegment.ofBuffer(bb)));
            final FloatBuffer fb = bb.asFloatBuffer();
            final int off = ((2 + 3 * 4) * 4 + 1) * 6;
            assertEquals(24.0f, fb.get(off), 1e-6f);
            assertEquals(-60.0f, fb.get(off + 1), 1e-6f);
            assertEquals(44.0f, fb.get(off + 2), 1e-6f);
            assertEquals(0.125f, fb.get(off + 3), 1e-6f);

            final NativeCpuAotCompiler.LoadedAotLibrary terrainLib =
                compiler.compileArtifactAsync(terrainArtifact).get(30, TimeUnit.SECONDS).orElseThrow();
            final CompactSectionWritebackBuffer writeback = new CompactSectionWritebackBuffer(1);
            assertTrue(terrainLib.tryInvokeSectionPaletteFillChunk(
                0, 0, 0, 1, 10, -54,
                MemorySegment.ofBuffer(writeback.wordsDirectBuffer()),
                MemorySegment.ofBuffer(writeback.metaDirectBuffer())
            ));
            // y=0..5 solid (6*256=1536), y=6..9 water (4*256=1024), y=10..15 air (6*256=1536)
            assertEquals(2560, writeback.nonEmptyCount(0));
            assertEquals(1024, writeback.fluidCount(0));
            assertEquals(7, writeback.codeMask(0));
            assertEquals(CompactSectionWritebackBuffer.CODE_DEFAULT_BLOCK, writeback.voxelCode(0, 7, 5, 3));
            assertEquals(CompactSectionWritebackBuffer.CODE_DEFAULT_FLUID, writeback.voxelCode(0, 7, 6, 3));
            assertEquals(CompactSectionWritebackBuffer.CODE_AIR, writeback.voxelCode(0, 7, 10, 3));
        }
    }

    @Test
    @DisplayName("NativeCpuAotCompiler AVX2 divergent RangeChoice-style If matches Java reference bit-for-bit via FFM")
    void avx2DivergentRangeChoiceFfmParity(@TempDir final Path tempDir) throws Exception {
        final CpuSimdCBackendEmitter emitter = new CpuSimdCBackendEmitter();
        final ConceptFunction coarseFn = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestRangeChoice",
            "gl_coarse_0",
            "(III)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2)
            ),
            ConceptType.F32,
            Map.of(),
            List.of(new ConceptStmt.Return(
                new ConceptExpr.BinaryOp(
                    BinaryOperator.SUB,
                    new ConceptExpr.FloatConst(12.5f),
                    new ConceptExpr.Cast(ConceptType.F32, new ConceptExpr.Var("by", ConceptType.I32)),
                    ConceptType.F32
                )
            )),
            false
        );
        final ConceptExpr c0 = new ConceptExpr.Var("c0", ConceptType.F32);
        final ConceptExpr cond = new ConceptExpr.BinaryOp(
            BinaryOperator.LOGICAL_AND,
            new ConceptExpr.BinaryOp(BinaryOperator.GE, c0, new ConceptExpr.FloatConst(-4.0f), ConceptType.BOOL),
            new ConceptExpr.BinaryOp(BinaryOperator.LT, c0, new ConceptExpr.FloatConst(4.0f), ConceptType.BOOL),
            ConceptType.BOOL
        );
        final ConceptExpr laneTest = new ConceptExpr.BinaryOp(
            BinaryOperator.LT,
            new ConceptExpr.BinaryOp(
                BinaryOperator.BIT_AND,
                new ConceptExpr.Var("bx", ConceptType.I32),
                new ConceptExpr.IntConst(7),
                ConceptType.I32
            ),
            new ConceptExpr.IntConst(4),
            ConceptType.BOOL
        );
        final ConceptStmt ifStmt = new ConceptStmt.If(
            cond,
            List.of(new ConceptStmt.Assign("rc_res", ConceptType.F32,
                new ConceptExpr.Ternary(laneTest, new ConceptExpr.FloatConst(1.0f), new ConceptExpr.FloatConst(-1.0f), ConceptType.F32))),
            List.of(new ConceptStmt.Assign("rc_res", ConceptType.F32, c0))
        );
        final ConceptFunction terrainEntry = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestRangeChoice",
            "evalDensity",
            "(IIIF)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2),
                new ConceptParam("c0", ConceptType.F32, 3)
            ),
            ConceptType.F32,
            Map.of("rc_res", ConceptType.F32),
            List.of(ifStmt, new ConceptStmt.Return(new ConceptExpr.Var("rc_res", ConceptType.F32))),
            true
        );
        final TranspiledArtifact artifact = emitter.emitSectionPaletteFillModule(
            new ConceptModule("test_avx2_rc", List.of(), List.of(coarseFn), terrainEntry, null),
            new OpenClBackendEmitter.CoarseInterpSpec(4, 8, List.of("gl_coarse_0")),
            EmitOptions.gpuFp64()
        );
        assertTrue(artifact.sourceCode().contains("_mm256_movemask_ps"));

        try (NativeCpuAotCompiler compiler = new NativeCpuAotCompiler(
            tempDir.resolve("avx2_rc_cache"),
            new NativeCpuAotCompiler.AotConfig(true, 30, 1024, 4, null)
        )) {
            final NativeCpuAotCompiler.LoadedAotLibrary lib =
                compiler.compileArtifactAsync(artifact).get(30, TimeUnit.SECONDS).orElseThrow();
            final CompactSectionWritebackBuffer wb = new CompactSectionWritebackBuffer(2);
            assertTrue(lib.tryInvokeSectionPaletteFillChunk(
                0, 0, 0, 2, 16, 4,
                MemorySegment.ofBuffer(wb.wordsDirectBuffer()),
                MemorySegment.ofBuffer(wb.metaDirectBuffer())
            ));
            for (int s = 0; s < 2; s++) {
                for (int ly = 0; ly < 16; ly++) {
                    final int by = s * 16 + ly;
                    final float cVal = 12.5f - by;
                    for (int lz = 0; lz < 16; lz++) {
                        for (int lx = 0; lx < 16; lx++) {
                            final float d = (cVal >= -4.0f && cVal < 4.0f) ? ((lx & 7) < 4 ? 1.0f : -1.0f) : cVal;
                            final int expected = d > 0.0f
                                ? CompactSectionWritebackBuffer.CODE_DEFAULT_BLOCK
                                : (by < 4 ? CompactSectionWritebackBuffer.CODE_DEEP_FLUID
                                    : (by < 16 ? CompactSectionWritebackBuffer.CODE_DEFAULT_FLUID
                                        : CompactSectionWritebackBuffer.CODE_AIR));
                            assertEquals(expected, wb.voxelCode(s, lx, ly, lz),
                                "Mismatch at s=" + s + " lx=" + lx + " ly=" + ly + " lz=" + lz);
                        }
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("OpenClToCpuC11Adapter compiles depth-grouped R-Tree biomes and OpenCL-style surface helpers under -O3 via FFM")
    void openClToCpuC11AdapterBiomeRTreeAndSurfaceFfmParity(@TempDir final Path tempDir) throws Exception {
        final CpuSimdCBackendEmitter emitter = new CpuSimdCBackendEmitter();

        // 1. Depth-grouped 6D R-Tree biome test: 2 leaves (depth 0 -> biome 0, depth 10000 -> biome 1)
        final ConceptFunction biomeEntry = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestRTreeBiome",
            "evalClimate6",
            "(IIIFFFFFF)V",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2),
                new ConceptParam("o0", ConceptType.F32, 3),
                new ConceptParam("o1", ConceptType.F32, 4),
                new ConceptParam("o2", ConceptType.F32, 5),
                new ConceptParam("o3", ConceptType.F32, 6),
                new ConceptParam("o4", ConceptType.F32, 7),
                new ConceptParam("o5", ConceptType.F32, 8)
            ),
            ConceptType.VOID,
            Map.of(),
            List.of(
                new ConceptStmt.Assign("o0", ConceptType.F32, new ConceptExpr.FloatConst(0.0f)),
                new ConceptStmt.Assign("o1", ConceptType.F32, new ConceptExpr.FloatConst(0.0f)),
                new ConceptStmt.Assign("o2", ConceptType.F32, new ConceptExpr.FloatConst(0.0f)),
                new ConceptStmt.Assign("o3", ConceptType.F32, new ConceptExpr.FloatConst(0.0f)),
                new ConceptStmt.Assign("o4", ConceptType.F32,
                    new ConceptExpr.Ternary(
                        new ConceptExpr.BinaryOp(BinaryOperator.LT, new ConceptExpr.Var("by", ConceptType.I32), new ConceptExpr.IntConst(8), ConceptType.BOOL),
                        new ConceptExpr.FloatConst(1.0f),
                        new ConceptExpr.FloatConst(0.0f),
                        ConceptType.F32)),
                new ConceptStmt.Assign("o5", ConceptType.F32, new ConceptExpr.FloatConst(0.0f))
            ),
            true
        );
        final TranspiledArtifact climate6Art = emitter.emitFusedBiomeClimate6Module(
            new ConceptModule("test_rtree_climate6", List.of(), List.of(), biomeEntry, null),
            EmitOptions.gpuFp64()
        );
        // 3 nodes: root (firstChild=1, childCount=2), leaf0 (depth [0..0], biome 0), leaf1 (depth [10000..10000], biome 1)
        final int[] flatNodes = new int[3 * GpuBiomeRTree.WORDS_PER_NODE];
        // root
        flatNodes[4] = 0; flatNodes[11] = 10000; flatNodes[14] = 1; flatNodes[15] = 2; flatNodes[16] = -1;
        // leaf 0 -> biome 0 (depth 0)
        final int b1 = GpuBiomeRTree.WORDS_PER_NODE;
        flatNodes[b1 + 4] = 0; flatNodes[b1 + 11] = 0; flatNodes[b1 + 14] = 0; flatNodes[b1 + 15] = 0; flatNodes[b1 + 16] = 0;
        // leaf 1 -> biome 1 (depth 10000)
        final int b2 = 2 * GpuBiomeRTree.WORDS_PER_NODE;
        flatNodes[b2 + 4] = 10000; flatNodes[b2 + 11] = 10000; flatNodes[b2 + 14] = 0; flatNodes[b2 + 15] = 0; flatNodes[b2 + 16] = 1;
        @SuppressWarnings("unchecked")
        final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>[] dummyPalette =
            new net.minecraft.core.Holder[2];
        final GpuBiomeRTree.FlattenedRTree flattened =
            new GpuBiomeRTree.FlattenedRTree(flatNodes, 3, dummyPalette, 2, "test_digest");
        final String biomeRTreeSrc = OpenClToCpuC11Adapter.wrapBiomeRTree(climate6Art, flattened);

        // 2. Direct Java -> IR -> C multi-entry helper + surface host entry smoke test under -O3 -Wall -Wextra -Werror
        final ConceptFunction auxFn = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestAux",
            "gl_aux_0",
            "(III)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2)
            ),
            ConceptType.F32,
            Map.of(),
            List.of(new ConceptStmt.Return(new ConceptExpr.FloatConst(4.0f))),
            false
        );
        final CpuSimdCBackendEmitter.MultiEntryHelpersC multiC = emitter.emitMultiEntryHelpers(
            new ConceptModule("test_aux_c", List.of(), List.of(auxFn), auxFn, null),
            List.of("gl_aux_0"),
            EmitOptions.gpuFp64()
        );
        final String surfSrc = multiC.helpersSource() + """
            GL_EXPORT int32_t gl_cpu_apply_vanilla_surface_chunk(
                uint8_t* __restrict__ out_voxels,
                uint16_t* __restrict__ out_meta,
                uint8_t* __restrict__ out_chunk_flag,
                int32_t origin_bx,
                int32_t origin_by,
                int32_t origin_bz,
                const uint8_t* __restrict__ chunk_biomes,
                const float* __restrict__ prelim_corners4,
                int32_t section_count,
                int32_t min_block_y,
                int64_t biome_zoom_seed,
                uint16_t* __restrict__ out_heightmaps
            ) {
                (void)chunk_biomes; (void)prelim_corners4; (void)min_block_y; (void)biome_zoom_seed; (void)out_heightmaps;
                const int bx = origin_bx, by = origin_by, bz = origin_bz;
                const uint8_t val = (uint8_t)(int)""" + multiC.entryCallExprs().get(0) + """
            ;
                for (int s = 0; s < section_count; ++s) {
                    uint8_t* sv = out_voxels + ((size_t)s << 12);
                    sv[0] = val;
                    out_meta[s * 4 + 0] = 1u;
                    out_meta[s * 4 + 1] = 0u;
                    out_meta[s * 4 + 2] = sv[0];
                    out_meta[s * 4 + 3] = 0u;
                }
                *out_chunk_flag = 0u;
                return 0;
            }
            """;

        try (NativeCpuAotCompiler compiler = new NativeCpuAotCompiler(
            tempDir.resolve("adapter_cache"),
            new NativeCpuAotCompiler.AotConfig(true, 30, 1024, 4, null)
        )) {
            final NativeCpuAotCompiler.LoadedAotLibrary biomeLib =
                compiler.compileSourceAsync(biomeRTreeSrc, OpenClToCpuC11Adapter.BIOME_RTREE_KERNEL_NAME)
                    .get(30, TimeUnit.SECONDS).orElseThrow();
            final java.nio.ByteBuffer biomeOut = java.nio.ByteBuffer.allocateDirect(4 * 4 * 4);
            assertTrue(biomeLib.tryInvokeBiomeRTreeChunk(0, 0, 0, 4, MemorySegment.ofBuffer(biomeOut)));
            for (int col = 0; col < 16; col++) {
                // ly=0 (by=0 < 8 -> depth 1.0 -> biome 1), ly=1 (by=4 < 8 -> biome 1), ly=2,3 (by=8,12 -> biome 0)
                assertEquals(1, biomeOut.get(col * 4) & 0xFF);
                assertEquals(1, biomeOut.get(col * 4 + 1) & 0xFF);
                assertEquals(0, biomeOut.get(col * 4 + 2) & 0xFF);
                assertEquals(0, biomeOut.get(col * 4 + 3) & 0xFF);
            }

            final NativeCpuAotCompiler.LoadedAotLibrary surfLib =
                compiler.compileSourceAsync(surfSrc, OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME)
                    .get(30, TimeUnit.SECONDS).orElseThrow();
            final CompactVanillaSurfaceWritebackBuffer wb = new CompactVanillaSurfaceWritebackBuffer(1);
            final java.nio.ByteBuffer flagBuf = java.nio.ByteBuffer.allocateDirect(4);
            final java.nio.ByteBuffer haloBuf = java.nio.ByteBuffer.allocateDirect(36 * 4);
            final java.nio.ByteBuffer prelimBuf = java.nio.ByteBuffer.allocateDirect(16);
            assertTrue(surfLib.tryInvokeApplyVanillaSurfaceChunk(
                MemorySegment.ofBuffer(wb.voxelsDirectBuffer()),
                MemorySegment.ofBuffer(wb.metaDirectBuffer()),
                MemorySegment.ofBuffer(flagBuf),
                0, 0, 0,
                MemorySegment.ofBuffer(haloBuf),
                MemorySegment.ofBuffer(prelimBuf),
                1, 0, 12345L,
                MemorySegment.ofBuffer(wb.heightmapsDirectBuffer())
            ));
            assertEquals(4, wb.voxelsDirectBuffer().get(0) & 0xFF);
            assertEquals(1, wb.readNonEmptyCount(0));
            assertEquals(0, flagBuf.get(0));
        }

        // 3. Verify isSurfaceAlreadyApplied single-consume marker lifecycle
        try (NativeCpuTerrainAccelerator accel = new NativeCpuTerrainAccelerator(tempDir.resolve("accel_cache"))) {
            assertFalse(accel.isSurfaceAlreadyApplied(null));
        }
    }

    @Test
    @DisplayName("Precompiled Vanilla 26.3 bundle matches scalar/AVX2 bit-for-bit across distinct seeds with zero compiler")
    void precompiledVanillaBundleMultiSeedParityAndHashCheck() {
        assertTrue(NativeCpuWorldgenBridge.isAvailable(), "Precompiled libgoldleaf_worldgen_vanilla must load");
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_BIOME) != 0L);
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_TERRAIN) != 0L);
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_SURFACE) != 0L);
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_NETHER, NativeCpuWorldgenBridge.STAGE_BIOME) != 0L);
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_NETHER, NativeCpuWorldgenBridge.STAGE_TERRAIN) != 0L);
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_NETHER, NativeCpuWorldgenBridge.STAGE_SURFACE) != 0L);
        assertEquals(0L, NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_END, NativeCpuWorldgenBridge.STAGE_BIOME));
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_END, NativeCpuWorldgenBridge.STAGE_TERRAIN) != 0L);
        assertTrue(NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_END, NativeCpuWorldgenBridge.STAGE_SURFACE) != 0L);

        final var registries = org.bukkit.support.RegistryHelper.registryAccess();
        final var noiseGetter = registries.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE);
        final var biomeLookup = registries.lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
        final var owSettings = registries.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE_SETTINGS)
            .getOrThrow(net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD).value();
        final var owBiomes = net.minecraft.world.level.biome.MultiNoiseBiomeSource.createFromList(
            new net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList(
                net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD, biomeLookup
            ).parameters()
        );
        final var dummyBiome = biomeLookup.getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
        final var wgCtx = new net.minecraft.world.level.levelgen.WorldGenerationContext(
            new net.minecraft.world.level.levelgen.FlatLevelSource(
                new net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings(Optional.empty(), dummyBiome, List.of())
            ),
            net.minecraft.world.level.LevelHeightAccessor.create(-64, 384)
        ) {
            @Override public int getMinGenY() { return -64; }
            @Override public int getGenDepth() { return 384; }
            @Override public int seaLevel() { return owSettings.seaLevel(); }
        };

        final long[] testSeeds = { 1001L, 9876543210123L };
        final byte[][] biomeBySeed = new byte[2][];
        final byte[][] terrainBySeed = new byte[2][];
        final CpuSimdCBackendEmitter cEmitter = new CpuSimdCBackendEmitter();
        final CpuSimdCBackendEmitter.DynamicSeedConfig dynCfg = new CpuSimdCBackendEmitter.DynamicSeedConfig(true, "gl_v_ow_");
        final var optCfg = new io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass.OptimizationConfig(false, true, true, false, true);

        try {
            for (int si = 0; si < testSeeds.length; si++) {
                final var rs = net.minecraft.world.level.levelgen.RandomState.create(noiseGetter, testSeeds[si], owSettings);
                final var compileCtx = rs.paper$compileContext();
                final var router = owSettings.noiseRouter();

                // 1. Biome R-Tree structural hash + scalar vs AVX2 parity
                final var flattened = GpuBiomeRTree.flatten(owBiomes);
                final var biomeLowered = DensityFunctionIrLowerer.lowerSharedBiomeClimate6(
                    List.of(router.temperature(), router.vegetation(), router.continents(), router.erosion(), router.depth(), router.ridges()),
                    compileCtx, "gl_cpu_biome_minecraft_overworld", true, true
                );
                assertTrue(biomeLowered.isSupported());
                final var biomeSeeds = DensityFunctionIrLowerer.SeedTables.extract(biomeLowered.module());
                final var biomeOpt = io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass.optimize(
                    DensityFunctionIrLowerer.withoutDynamicSeedLuts(biomeLowered.module()), optCfg
                );
                final String biomeSrc = OpenClToCpuC11Adapter.wrapBiomeRTree(
                    cEmitter.emitFusedBiomeClimate6Module(biomeOpt, EmitOptions.gpuFp64(), dynCfg), flattened, dynCfg
                );
                assertEquals(
                    NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_BIOME),
                    NativeCpuWorldgenBridge.structuralHash64(biomeSrc),
                    "Overworld biome structural hash must match precompiled bundle"
                );

                // 2. Terrain u8 structural hash + scalar vs AVX2 parity
                final var terrainLowered = DensityFunctionIrLowerer.lowerSplitForSectionFill(
                    router.finalDensity(), compileCtx, "gl_cpu_terrain_minecraft_overworld", false, true
                );
                assertTrue(terrainLowered.isSupported());
                final var terrainSeeds = DensityFunctionIrLowerer.SeedTables.extract(terrainLowered.module());
                final var terrainOpt = io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass.optimize(
                    DensityFunctionIrLowerer.withoutDynamicSeedLuts(terrainLowered.module()), optCfg
                );
                final var terrainArt = cEmitter.emitTerrainU8Module(terrainOpt, terrainLowered.coarseSpec(), EmitOptions.gpuFp64(), dynCfg);
                assertEquals(
                    NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_TERRAIN),
                    NativeCpuWorldgenBridge.structuralHash64(terrainArt.sourceCode()),
                    "Overworld terrain structural hash must match precompiled bundle"
                );

                // 3b. Aquifer structural hash
                final var aqProg = GpuCarverAquiferCompiler.compileForCpu(
                    owSettings, rs, cEmitter, EmitOptions.gpuFp64(), "gl_cpu_aq_minecraft_overworld", dynCfg
                );
                assertTrue(aqProg != null && aqProg.seedTables() != null);
                assertEquals(
                    NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_AQUIFER),
                    NativeCpuWorldgenBridge.structuralHash64(aqProg.c11Source()),
                    "Overworld aquifer structural hash must match precompiled bundle"
                );

                // 3. Surface structural hash
                final var surfProg = GpuVanillaSurfaceCompiler.compileForCpu(
                    owSettings, rs, wgCtx, false, owBiomes.possibleBiomes(),
                    cEmitter, EmitOptions.gpuFp64(), "gl_cpu_surf_minecraft_overworld", dynCfg
                );
                assertTrue(surfProg != null && surfProg.seedTables() != null);
                assertEquals(
                    NativeCpuWorldgenBridge.vanillaStructuralHash(NativeCpuWorldgenBridge.DIM_OVERWORLD, NativeCpuWorldgenBridge.STAGE_SURFACE),
                    NativeCpuWorldgenBridge.structuralHash64(surfProg.c11Source()),
                    "Overworld surface structural hash must match precompiled bundle"
                );

                try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
                    final MemorySegment bPadj = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, biomeSeeds.perlinPAdj());
                    final MemorySegment bOrig = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, biomeSeeds.perlinOrigins());
                    final MemorySegment bOutScalar = arena.allocate(4L * 96L * 4L);
                    final MemorySegment bOutAuto = arena.allocate(4L * 96L * 4L);

                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_SCALAR);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaBiomeRTreeChunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, 160, -64, -128, 96, bOutScalar, bPadj, bOrig
                    ));
                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaBiomeRTreeChunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, 160, -64, -128, 96, bOutAuto, bPadj, bOrig
                    ));
                    final byte[] bs = bOutScalar.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
                    final byte[] ba = bOutAuto.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
                    assertArrayEquals(bs, ba, "Scalar vs AVX2 Overworld biome R-Tree must be bit-exact");
                    biomeBySeed[si] = bs;

                    final MemorySegment tPadj = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, terrainSeeds.perlinPAdj());
                    final MemorySegment tOrig = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, terrainSeeds.perlinOrigins());
                    final MemorySegment tOutScalar = arena.allocate(24L * 4096L);
                    final MemorySegment tOutAuto = arena.allocate(24L * 4096L);

                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_SCALAR);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaTerrainU8Chunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, 160, -64, -128, 24, 63, -54,
                        CpuSimdCBackendEmitter.TERRAIN_U8_FLAG_USE_AQUIFER, tOutScalar, tPadj, tOrig
                    ));
                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaTerrainU8Chunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, 160, -64, -128, 24, 63, -54,
                        CpuSimdCBackendEmitter.TERRAIN_U8_FLAG_USE_AQUIFER, tOutAuto, tPadj, tOrig
                    ));
                    final MemorySegment aqPadj = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, aqProg.seedTables().perlinPAdj());
                    final MemorySegment aqOrig = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, aqProg.seedTables().perlinOrigins());
                    final MemorySegment evScalar = arena.allocate(GpuCarverAquiferCompiler.MAX_CARVER_EVENTS * 4L);
                    final MemorySegment evAuto = arena.allocate(GpuCarverAquiferCompiler.MAX_CARVER_EVENTS * 4L);
                    final MemorySegment cntScalar = arena.allocate(4L);
                    final MemorySegment cntAuto = arena.allocate(4L);

                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_SCALAR);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaApplyAquiferChunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, tOutScalar, 160, -64, -128, 24, 63, -54, 0,
                        aqProg.aqSeedLo(), aqProg.aqSeedHi(), evScalar, GpuCarverAquiferCompiler.MAX_CARVER_EVENTS, cntScalar, aqPadj, aqOrig
                    ));
                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaApplyAquiferChunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, tOutAuto, 160, -64, -128, 24, 63, -54, 0,
                        aqProg.aqSeedLo(), aqProg.aqSeedHi(), evAuto, GpuCarverAquiferCompiler.MAX_CARVER_EVENTS, cntAuto, aqPadj, aqOrig
                    ));
                    final byte[] ts = tOutScalar.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
                    final byte[] ta = tOutAuto.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
                    assertArrayEquals(ts, ta, "Scalar vs AVX2 Overworld terrain+aquifer u8 must be bit-exact");
                    assertEquals(
                        cntScalar.get(java.lang.foreign.ValueLayout.JAVA_INT, 0L),
                        cntAuto.get(java.lang.foreign.ValueLayout.JAVA_INT, 0L),
                        "Scalar vs AVX2 Overworld aquifer fluid event count must match"
                    );
                    for (final byte b : ts) {
                        assertTrue((b & 0xFF) < 128, "Aquifer pass must resolve every quantized density sentinel");
                    }
                    terrainBySeed[si] = ts;

                    // 4. Surface scalar vs AVX2 parity on the generated terrain buffer
                    final byte[] clayBands192 = surfProg.clayBands192();
                    assertEquals(192, clayBands192.length, "Overworld surface program must carry all 192 vanilla clay bands");
                    final var vanillaClayBands = rs.surfaceSystem().goldleaf$clayBands();
                    assertEquals(192, vanillaClayBands.length);
                    final var surfPalette = surfProg.blockPalette();
                    for (int bi = 0; bi < 192; bi++) {
                        assertEquals(
                            vanillaClayBands[bi],
                            surfPalette[Byte.toUnsignedInt(clayBands192[bi])],
                            "Clay band mismatch at index " + bi
                        );
                    }
                    final MemorySegment sPadj = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, surfProg.seedTables().perlinPAdj());
                    final MemorySegment sOrig = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, surfProg.seedTables().perlinOrigins());
                    final MemorySegment sClay = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, clayBands192);
                    final MemorySegment sRng = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_LONG, surfProg.rngSeeds());
                    final MemorySegment metaScalar = arena.allocate(24L * 4L * 2L);
                    final MemorySegment metaAuto = arena.allocate(24L * 4L * 2L);
                    final MemorySegment flagScalar = arena.allocate(8L);
                    final MemorySegment flagAuto = arena.allocate(8L);
                    final MemorySegment halo = arena.allocate(36L * 96L);
                    final MemorySegment prelim = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_FLOAT, 64.0f, 64.0f, 64.0f, 64.0f);
                    final MemorySegment hmScalar = arena.allocate(512L * 2L);
                    final MemorySegment hmAuto = arena.allocate(512L * 2L);

                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_SCALAR);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaApplySurfaceChunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, tOutScalar, metaScalar, flagScalar,
                        160, -64, -128, halo, prelim, 24, -64, testSeeds[si], hmScalar,
                        sPadj, sOrig, sClay, sRng, false
                    ));
                    NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
                    assertTrue(NativeCpuWorldgenBridge.invokeVanillaApplySurfaceChunk(
                        NativeCpuWorldgenBridge.DIM_OVERWORLD, tOutAuto, metaAuto, flagAuto,
                        160, -64, -128, halo, prelim, 24, -64, testSeeds[si], hmAuto,
                        sPadj, sOrig, sClay, sRng, false
                    ));
                    assertArrayEquals(
                        tOutScalar.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                        tOutAuto.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                        "Scalar vs AVX2 Overworld surface voxels must be bit-exact"
                    );
                    assertArrayEquals(
                        hmScalar.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                        hmAuto.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                        "Scalar vs AVX2 Overworld heightmaps must be bit-exact"
                    );
                }
            }
        } finally {
            NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
        }

        assertFalse(java.util.Arrays.equals(terrainBySeed[0], terrainBySeed[1]),
            "Distinct world seeds must produce distinct terrain from the single precompiled Vanilla bundle");
        assertFalse(java.util.Arrays.equals(biomeBySeed[0], biomeBySeed[1]),
            "Distinct world seeds must produce distinct biomes from the single precompiled Vanilla bundle");
    }

    @Test
    @DisplayName("Windows/Linux/arm64/riscv64 resource-path resolution and gcc/clang source-compile fallback")
    void crossPlatformResourceResolutionAndSourceFallbackCompiler(@TempDir final Path tempDir) throws Exception {
        assertEquals(
            "/META-INF/native/linux-x86_64/libgoldleaf_native.so",
            dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.resolveBundledResourcePath("Linux", "amd64")
        );
        assertEquals(
            "/META-INF/native/windows-x86_64/goldleaf_native.dll",
            dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.resolveBundledResourcePath("Windows 11", "amd64")
        );
        assertEquals(
            "/META-INF/native/linux-aarch64/libgoldleaf_native.so",
            dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.resolveBundledResourcePath("Linux", "arm64")
        );
        assertEquals(
            "/META-INF/native/linux-riscv64/libgoldleaf_native.so",
            dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.resolveBundledResourcePath("Linux", "riscv64")
        );
        assertEquals(
            "/META-INF/native/windows-x86_64/goldleaf_worldgen_vanilla.dll",
            NativeCpuWorldgenBridge.resolveBundledResourcePath("Windows Server 2022", "x86_64")
        );
        assertEquals(
            "/META-INF/native/linux-riscv64/libgoldleaf_worldgen_vanilla.so",
            NativeCpuWorldgenBridge.resolveBundledResourcePath("Linux", "riscv")
        );

        // Exercise actual gcc/clang source-compile fallback from bundled META-INF/native/src/goldleaf_native/
        final String hostOs = System.getProperty("os.name", "");
        final String hostArch = System.getProperty("os.arch", "");
        if (dev.leafcraft.goldleaf.nativeaccel.NativeLibraryFallbackCompiler.resolveHostCompiler(hostOs) != null) {
            final Path cacheRoot = tempDir.resolve("fallback-cache");
            final Path compiled1 = dev.leafcraft.goldleaf.nativeaccel.NativeLibraryFallbackCompiler.compileFromBundledSources(
                "goldleaf_native",
                dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.class,
                hostOs,
                hostArch,
                cacheRoot
            );
            assertTrue(compiled1 != null && Files.isRegularFile(compiled1) && Files.size(compiled1) > 0L,
                "Source-compile fallback must build a loadable shared library from META-INF/native/src");

            // Second call must hit the SHA-256 deterministic cache immediately
            final Path compiled2 = dev.leafcraft.goldleaf.nativeaccel.NativeLibraryFallbackCompiler.compileFromBundledSources(
                "goldleaf_native",
                dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.class,
                hostOs,
                hostArch,
                cacheRoot
            );
            assertEquals(compiled1, compiled2, "Fallback compiler must reuse SHA-256 cached binary");

            // Verify FFM can load the fallback-compiled library and call goldleaf_native_abi_version()
            try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
                final java.lang.foreign.SymbolLookup lookup = java.lang.foreign.SymbolLookup.libraryLookup(compiled1, arena);
                final var abiHandle = java.lang.foreign.Linker.nativeLinker().downcallHandle(
                    lookup.findOrThrow("goldleaf_native_abi_version"),
                    java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT)
                );
                assertEquals(
                    dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.EXPECTED_ABI_VERSION,
                    (int) abiHandle.invokeExact()
                );
            } catch (final Throwable t) {
                throw new AssertionError("Failed FFM ABI call on fallback-compiled library", t);
            }
        }
    }

    @Test
    @DisplayName("Native C11 Cave+Canyon CARVER_MASK matches Mojang Java CarvingMask bit-for-bit across 64 chunks and fails closed on unsupported carvers")
    void nativeCarverMaskMatchesVanillaJavaBitExactly() {
        assertTrue(NativeCpuWorldgenBridge.isAvailable(), "NativeCpuWorldgenBridge must be available");

        final net.minecraft.world.level.chunk.ChunkGenerator mockGen =
            org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkGenerator.class);
        org.mockito.Mockito.when(mockGen.getMinY()).thenReturn(-64);
        org.mockito.Mockito.when(mockGen.getGenDepth()).thenReturn(384);
        org.mockito.Mockito.when(mockGen.getSeaLevel()).thenReturn(63);
        final net.minecraft.world.level.levelgen.WorldGenerationContext wgCtx =
            new net.minecraft.world.level.levelgen.WorldGenerationContext(
                mockGen,
                new net.minecraft.world.level.LevelHeightAccessor() {
                    @Override public int getHeight() { return 384; }
                    @Override public int getMinY() { return -64; }
                }
            );
        final net.minecraft.world.level.levelgen.carver.CaveWorldCarver overworldCave =
            new net.minecraft.world.level.levelgen.carver.CaveWorldCarver(
                0.15f,
                net.minecraft.world.level.levelgen.heightproviders.UniformHeight.of(
                    net.minecraft.world.level.levelgen.VerticalAnchor.aboveBottom(8),
                    net.minecraft.world.level.levelgen.VerticalAnchor.absolute(180)
                ),
                net.minecraft.util.valueproviders.VeryBiasedToBottomInt.of(1, 15),
                net.minecraft.util.valueproviders.TrapezoidFloat.of(0.0f, 2.0f, 0.5f),
                true,
                net.minecraft.util.valueproviders.ConstantFloat.of(0.5f),
                net.minecraft.util.valueproviders.UniformFloat.of(0.7f, 1.4f),
                net.minecraft.util.valueproviders.UniformFloat.of(0.8f, 1.3f),
                net.minecraft.util.valueproviders.ConstantFloat.of(1.0f),
                net.minecraft.util.valueproviders.UniformFloat.of(-1.0f, -0.4f)
            );
        final net.minecraft.world.level.levelgen.carver.CanyonWorldCarver overworldCanyon =
            new net.minecraft.world.level.levelgen.carver.CanyonWorldCarver(
                0.08f,
                net.minecraft.world.level.levelgen.heightproviders.UniformHeight.of(
                    net.minecraft.world.level.levelgen.VerticalAnchor.absolute(10),
                    net.minecraft.world.level.levelgen.VerticalAnchor.absolute(67)
                ),
                net.minecraft.util.valueproviders.UniformFloat.of(-0.125f, 0.125f),
                new net.minecraft.world.level.levelgen.carver.CanyonWorldCarver.Shape(
                    net.minecraft.util.valueproviders.UniformFloat.of(0.75f, 1.25f),
                    net.minecraft.util.valueproviders.TrapezoidFloat.of(0.0f, 6.0f, 2.0f),
                    3,
                    net.minecraft.util.valueproviders.ClampedNormalFloat.of(1.0f, 0.1f, 0.75f, 1.25f),
                    1.0f,
                    0.0f,
                    net.minecraft.util.valueproviders.ConstantFloat.of(3.0f)
                )
            );
        final List<net.minecraft.world.level.levelgen.carver.WorldCarver> carvers = List.of(overworldCave, overworldCanyon);
        final long baseSeed = 42424242L;
        final int minY = -63;
        final int maxY = 312;
        final int wordsPerCol = 12;
        int nonEmptyCount = 0;

        final net.minecraft.world.level.levelgen.WorldgenRandom random =
            new net.minecraft.world.level.levelgen.WorldgenRandom(
                new net.minecraft.world.level.levelgen.LegacyRandomSource(0L)
            );

        for (int cx = -4; cx < 4; cx++) {
            for (int cz = -4; cz < 4; cz++) {
                final net.minecraft.world.level.ChunkPos pos = new net.minecraft.world.level.ChunkPos(cx, cz);
                final net.minecraft.world.level.chunk.CarvingMask expected =
                    new net.minecraft.world.level.chunk.CarvingMask(minY, maxY);
                for (int dx = -8; dx <= 8; dx++) {
                    for (int dz = -8; dz <= 8; dz++) {
                        final net.minecraft.world.level.ChunkPos src =
                            new net.minecraft.world.level.ChunkPos(cx + dx, cz + dz);
                        for (int idx = 0; idx < carvers.size(); idx++) {
                            final net.minecraft.world.level.levelgen.carver.WorldCarver carver = carvers.get(idx);
                            random.setLargeFeatureSeed(baseSeed + idx, src.x(), src.z());
                            if (carver.isStartChunk(random)) {
                                carver.carve(wgCtx, random, pos, src, expected);
                            }
                        }
                    }
                }

                final net.minecraft.world.level.chunk.CarvingMask actual =
                    new net.minecraft.world.level.chunk.CarvingMask(minY, maxY);
                assertTrue(
                    NativeCpuCarverAccelerator.tryComputeCarverMask(carvers, wgCtx, baseSeed, cx, cz, actual),
                    "Native C11 carver mask must handle vanilla Cave + Canyon carvers"
                );
                assertEquals(expected.isEmpty(), actual.isEmpty(), "Empty parity mismatch at (" + cx + "," + cz + ")");
                if (!expected.isEmpty()) {
                    nonEmptyCount++;
                    assertArrayEquals(
                        expected.goldleaf$packColumnMasks(-64, wordsPerCol),
                        actual.goldleaf$packColumnMasks(-64, wordsPerCol),
                        "Bit-exact CarvingMask mismatch at (" + cx + "," + cz + ")"
                    );
                }
            }
        }
        assertTrue(nonEmptyCount > 10, "Expected at least 10 carved chunks across 64-chunk sweep, got " + nonEmptyCount);

        // Fail-closed check on unsupported custom WorldCarver (S-004)
        final net.minecraft.world.level.levelgen.carver.WorldCarver unsupported =
            new net.minecraft.world.level.levelgen.carver.WorldCarver() {
                @Override public boolean carve(
                    final net.minecraft.world.level.levelgen.WorldGenerationContext c,
                    final net.minecraft.util.RandomSource r,
                    final net.minecraft.world.level.ChunkPos p,
                    final net.minecraft.world.level.ChunkPos s,
                    final net.minecraft.world.level.chunk.CarverOutput o
                ) { return false; }
                @Override public boolean isStartChunk(final net.minecraft.util.RandomSource r) { return false; }
                @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.carver.WorldCarver> codec() { return null; }
            };
        assertFalse(
            NativeCpuCarverAccelerator.tryComputeCarverMask(
                List.of(unsupported), wgCtx, baseSeed, 0, 0, new net.minecraft.world.level.chunk.CarvingMask(minY, maxY)
            ),
            "Unsupported custom WorldCarver must fail closed to Java"
        );
    }

    @Test
    @DisplayName("Native C11 Beardifier terrain entrypoint matches scalar == SIMD bit-for-bit across all 5 adjustment modes")
    void nativeBeardifierTerrainMatchesScalarAndModifiesVoxels() {
        assertTrue(NativeCpuWorldgenBridge.isAvailable(), "NativeCpuWorldgenBridge must be available");
        final int sections = 4;
        final int voxBytes = sections * 4096;
        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            final int[] padj = new int[512 * 256];
            final double[] origins = new double[512 * 3];
            for (int p = 0; p < 512; p++) {
                for (int i = 0; i < 256; i++) {
                    final int p0 = (i + p * 7) & 255;
                    final int p1 = (p0 + 1) & 255;
                    padj[p * 256 + i] = p0 | (p1 << 8);
                }
                origins[p * 3] = (p & 31) * 0.25;
                origins[p * 3 + 1] = ((p >>> 2) & 31) * 0.125;
                origins[p * 3 + 2] = ((p >>> 4) & 31) * 0.5;
            }
            final java.lang.foreign.MemorySegment padjSeg = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, padj);
            final java.lang.foreign.MemorySegment origSeg = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, origins);
            final java.lang.foreign.MemorySegment voxBase = arena.allocate(voxBytes);
            final java.lang.foreign.MemorySegment voxScalar = arena.allocate(voxBytes);
            final java.lang.foreign.MemorySegment voxSimd = arena.allocate(voxBytes);
            final int[] items = new int[] {
                18, 44, -30,  24, 52, -24,  46, 1,
                20, 50, -28,  26, 58, -22,  52, 2,
                16, 56, -26,  22, 64, -20,  58, 3,
                22, 40, -32,  28, 48, -26,  40, 4,
                21, 54, -25,   0,  0,   0,   0, 5
            };
            final java.lang.foreign.MemorySegment itemsSeg = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, items);

            try {
                NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_SCALAR);
                assertTrue(NativeCpuWorldgenBridge.invokeVanillaTerrainU8Chunk(
                    NativeCpuWorldgenBridge.DIM_OVERWORLD, 16, 32, -32, sections, 63, -54, 0, voxBase, padjSeg, origSeg
                ));
                assertTrue(NativeCpuWorldgenBridge.invokeVanillaTerrainU8ChunkBeard(
                    NativeCpuWorldgenBridge.DIM_OVERWORLD, 16, 32, -32, sections, 63, -54, 0, voxScalar, itemsSeg, 5, padjSeg, origSeg
                ));
                NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
                assertTrue(NativeCpuWorldgenBridge.invokeVanillaTerrainU8ChunkBeard(
                    NativeCpuWorldgenBridge.DIM_OVERWORLD, 16, 32, -32, sections, 63, -54, 0, voxSimd, itemsSeg, 5, padjSeg, origSeg
                ));
            } finally {
                NativeCpuWorldgenBridge.setIsaOverride(NativeCpuWorldgenBridge.ISA_AUTO);
            }

            final byte[] baseArr = voxBase.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
            final byte[] scalarArr = voxScalar.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
            final byte[] simdArr = voxSimd.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
            assertArrayEquals(scalarArr, simdArr, "Scalar vs SIMD Beardifier terrain must be bit-exact");
            assertFalse(java.util.Arrays.equals(baseArr, scalarArr), "Beardifier items must alter terrain voxels");
        }
    }

    @Test
    @DisplayName("Precompiled Vanilla Overworld C11 terrain+aquifer matches Mojang Java NoiseBasedAquifer >= 99.95% across chunks")
    void precompiledVanillaOverworldAquiferMatchesMojangJava() {
        assertTrue(NativeCpuWorldgenBridge.isAvailable(), "Bundled libgoldleaf_worldgen_vanilla.so must load");
        final var registries = org.bukkit.support.RegistryHelper.registryAccess();
        final var noiseGetter = registries.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE);
        final var settingsLookup = registries.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE_SETTINGS);
        final var owSettings = settingsLookup.getOrThrow(net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD).value();
        final long worldSeed = 42424242L;
        final var rs = net.minecraft.world.level.levelgen.RandomState.create(noiseGetter, worldSeed, owSettings);
        final var compileCtx = rs.paper$compileContext();
        final var optCfg = new io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass.OptimizationConfig(false, true, true, false, true);
        final var cEmitter = new CpuSimdCBackendEmitter();
        final var dynCfg = new CpuSimdCBackendEmitter.DynamicSeedConfig(true, "gl_v_ow_");

        final var terrainLowered = DensityFunctionIrLowerer.lowerSplitForSectionFill(
            owSettings.noiseRouter().finalDensity(), compileCtx, "gl_cpu_terrain_minecraft_overworld", false, true
        );
        assertTrue(terrainLowered.isSupported());
        final var terrainSeeds = DensityFunctionIrLowerer.SeedTables.extract(terrainLowered.module());
        final var aqProg = GpuCarverAquiferCompiler.compileForCpu(
            owSettings, rs, cEmitter, EmitOptions.gpuFp64(), "gl_cpu_aq_minecraft_overworld", dynCfg
        );
        assertTrue(aqProg != null && aqProg.seedTables() != null);

        final net.minecraft.world.level.levelgen.Aquifer.FluidStatus lavaStatus =
            new net.minecraft.world.level.levelgen.Aquifer.FluidStatus(-54, net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState());
        final net.minecraft.world.level.levelgen.Aquifer.FluidStatus seaStatus =
            new net.minecraft.world.level.levelgen.Aquifer.FluidStatus(owSettings.seaLevel(), owSettings.defaultFluid());
        final net.minecraft.world.level.levelgen.Aquifer.FluidPicker fluidPicker =
            (x, y, z) -> y < Math.min(-54, owSettings.seaLevel()) ? lavaStatus : seaStatus;

        final int[][] chunks = { {0, 0}, {5, -3}, {-8, 12}, {17, 9} };
        long totalVoxels = 0L;
        long mismatches = 0L;
        long undergroundCaveAir = 0L;
        long undergroundWater = 0L;
        long undergroundLava = 0L;

        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            final MemorySegment tPadj = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, terrainSeeds.perlinPAdj());
            final MemorySegment tOrig = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, terrainSeeds.perlinOrigins());
            final MemorySegment aqPadj = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_INT, aqProg.seedTables().perlinPAdj());
            final MemorySegment aqOrig = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, aqProg.seedTables().perlinOrigins());
            final MemorySegment vox = arena.allocate(24L * 4096L);
            final MemorySegment events = arena.allocate(GpuCarverAquiferCompiler.MAX_CARVER_EVENTS * 4L);
            final MemorySegment evCnt = arena.allocate(4L);

            for (final int[] cc : chunks) {
                final int minX = cc[0] << 4;
                final int minZ = cc[1] << 4;
                final int minY = -64;
                assertTrue(NativeCpuWorldgenBridge.invokeVanillaTerrainU8Chunk(
                    NativeCpuWorldgenBridge.DIM_OVERWORLD, minX, minY, minZ, 24, owSettings.seaLevel(), Math.min(-54, owSettings.seaLevel()),
                    CpuSimdCBackendEmitter.TERRAIN_U8_FLAG_USE_AQUIFER, vox, tPadj, tOrig
                ));
                assertTrue(NativeCpuWorldgenBridge.invokeVanillaApplyAquiferChunk(
                    NativeCpuWorldgenBridge.DIM_OVERWORLD, vox, minX, minY, minZ, 24, owSettings.seaLevel(), Math.min(-54, owSettings.seaLevel()), 0,
                    aqProg.aqSeedLo(), aqProg.aqSeedHi(), events, GpuCarverAquiferCompiler.MAX_CARVER_EVENTS, evCnt, aqPadj, aqOrig
                ));
                final byte[] nativeVoxels = vox.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);

                final var volume = new net.minecraft.world.level.levelgen.densityfunction.DensityVolume(16, 384, 16, minX, minY, minZ);
                try (var nc = new net.minecraft.world.level.levelgen.NoiseChunk(
                    rs, net.minecraft.world.level.levelgen.Beardifier.EMPTY, owSettings, fluidPicker,
                    net.minecraft.world.level.levelgen.blending.Blender.empty(), volume
                )) {
                    final var finalDensity = nc.cachingSamplers().get(owSettings.noiseRouter().finalDensity());
                    final var aquifer = nc.aquifer();
                    try (var densityBuf = finalDensity.sampleVolume(volume)) {
                        for (int lz = 0; lz < 16; lz++) {
                            final int bx = minX;
                            final int bz = minZ + lz;
                            for (int lx = 0; lx < 16; lx++) {
                                for (int ry = 383; ry >= 0; ry--) {
                                    final int by = minY + ry;
                                    final float d = densityBuf.get(volume.indexUnchecked(lx, ry, lz));
                                    final var javaState = aquifer.computeSubstance(bx + lx, by, bz, d);
                                    final int expectedCode;
                                    if (javaState == null || javaState.equals(owSettings.defaultBlock())) {
                                        expectedCode = 1;
                                    } else if (javaState.isAir()) {
                                        expectedCode = 0;
                                    } else if (javaState.equals(owSettings.defaultFluid())) {
                                        expectedCode = 2;
                                    } else if (javaState.is(net.minecraft.world.level.block.Blocks.LAVA)) {
                                        expectedCode = 3;
                                    } else {
                                        expectedCode = 1;
                                    }
                                    final int idx = ((ry >> 4) << 12) | ((ry & 15) << 8) | (lz << 4) | lx;
                                    final int actualCode = nativeVoxels[idx] & 0xFF;
                                    totalVoxels++;
                                    if (actualCode != expectedCode) {
                                        mismatches++;
                                    }
                                    if (by < 40 && by > -54) {
                                        if (actualCode == 0) undergroundCaveAir++;
                                        else if (actualCode == 2) undergroundWater++;
                                        else if (actualCode == 3) undergroundLava++;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        final double matchPct = 100.0 * (1.0 - (double) mismatches / (double) totalVoxels);
        assertTrue(undergroundCaveAir > 500, "Native CPU C11 aquifers must preserve underground cave air (got " + undergroundCaveAir + ")");
        assertTrue(matchPct >= 99.95,
            "Native CPU C11 Overworld terrain+aquifer parity vs Mojang Java must be >= 99.95% (got "
                + String.format(java.util.Locale.ROOT, "%.4f%%", matchPct) + ", mismatches=" + mismatches + "/" + totalVoxels
                + ", caveAir=" + undergroundCaveAir + ", water=" + undergroundWater + ", lava=" + undergroundLava + ")");
    }

    @Test
    @DisplayName("Worldgen prebuilt UnsatisfiedLinkError retries bundled C11 source compile without -lpthread")
    void worldgenPrebuiltUnsatisfiedLinkErrorRetriesBundledSourceCompile(@TempDir final Path tempDir) throws Throwable {
        final String osName = System.getProperty("os.name", "");
        final String osArch = System.getProperty("os.arch", "");
        if (dev.leafcraft.goldleaf.nativeaccel.NativeLibraryFallbackCompiler.resolveHostCompiler(osName) == null) {
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        try (var arena = java.lang.foreign.Arena.ofConfined()) {
            final var loaded = dev.leafcraft.goldleaf.nativeaccel.NativeLibraryFallbackCompiler.loadWithSourceFallback(
                "goldleaf_worldgen_vanilla",
                NativeCpuWorldgenBridge.class,
                osName,
                osArch,
                tempDir,
                path -> {
                    if (attempts.getAndIncrement() == 0) {
                        throw new UnsatisfiedLinkError("simulated GLIBC_2.38 not found for " + path);
                    }
                    return java.lang.foreign.SymbolLookup.libraryLookup(path, arena);
                }
            );
            assertTrue(loaded != null && loaded.compiledFromSource(), "Worldgen fallback must compile bundled C11 sources after UnsatisfiedLinkError");
            assertEquals(2, attempts.get());
            final var abiFn = java.lang.foreign.Linker.nativeLinker().downcallHandle(
                loaded.handle().findOrThrow("goldleaf_worldgen_abi_version"),
                java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT)
            );
            assertEquals(NativeCpuWorldgenBridge.EXPECTED_ABI_VERSION, (int) abiFn.invokeExact());
            assertTrue(loaded.handle().find("gl_wg_vanilla_apply_aquifer_chunk").isPresent(),
                "Source-compiled worldgen library must export gl_wg_vanilla_apply_aquifer_chunk");
        }
    }

    @Test
    @DisplayName("NativeCpuAotCompiler compiles generated double-parenthesized equality checks under clang and gcc")
    void aotCompilerAcceptsParenthesizedEqualityInGeneratedC11(@TempDir final Path tempDir) throws Exception {
        final ConceptExpr bx = new ConceptExpr.Var("bx", ConceptType.I32);
        final ConceptExpr by = new ConceptExpr.Var("by", ConceptType.I32);
        final ConceptExpr eqCond = new ConceptExpr.BinaryOp(BinaryOperator.EQ, bx, new ConceptExpr.IntConst(0), ConceptType.BOOL);
        final ConceptStmt ifEq = new ConceptStmt.If(
            eqCond,
            List.of(new ConceptStmt.Return(new ConceptExpr.FloatConst(1.0f))),
            List.of(new ConceptStmt.Return(new ConceptExpr.Cast(ConceptType.F32, by)))
        );
        final ConceptFunction coarseFn = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestParenEq",
            "gl_coarse_0",
            "(III)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2)
            ),
            ConceptType.F32,
            Map.of(),
            List.of(ifEq),
            false
        );
        final ConceptFunction entryFn = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/TestParenEq",
            "evalDensity",
            "(IIIF)F",
            List.of(
                new ConceptParam("bx", ConceptType.I32, 0),
                new ConceptParam("by", ConceptType.I32, 1),
                new ConceptParam("bz", ConceptType.I32, 2),
                new ConceptParam("c0", ConceptType.F32, 3)
            ),
            ConceptType.F32,
            Map.of(),
            List.of(new ConceptStmt.Return(new ConceptExpr.Var("c0", ConceptType.F32))),
            true
        );
        final CpuSimdCBackendEmitter emitter = new CpuSimdCBackendEmitter();
        final TranspiledArtifact irArt = emitter.emitSectionPaletteFillModule(
            new ConceptModule("test_paren_eq", List.of(), List.of(coarseFn), entryFn, null),
            new OpenClBackendEmitter.CoarseInterpSpec(4, 8, List.of("gl_coarse_0")),
            EmitOptions.gpuFp64()
        );
        assertTrue(irArt.sourceCode().contains("if ((bx == 0))"), "Expected double-parenthesized equality from emitter");

        final String surfaceLikeSrc = """
            #include <stdint.h>
            #include <stddef.h>
            #if defined(_WIN32)
            #define GL_EXPORT __declspec(dllexport)
            #else
            #define GL_EXPORT __attribute__((visibility("default")))
            #endif
            GL_EXPORT int32_t goldleaf_worldgen_abi_version(void) {
                return 1;
            }
            GL_EXPORT int32_t gl_cpu_apply_vanilla_surface_chunk(
                uint8_t* __restrict__ out_voxels,
                uint16_t* __restrict__ out_meta,
                uint8_t* __restrict__ out_chunk_flag,
                int32_t origin_bx,
                int32_t origin_by,
                int32_t origin_bz,
                const uint8_t* __restrict__ chunk_biomes,
                const float* __restrict__ prelim_corners4,
                int32_t section_count,
                int32_t min_block_y,
                int64_t biome_zoom_seed,
                uint16_t* __restrict__ out_heightmaps
            ) {
                (void)origin_by; (void)origin_bz; (void)chunk_biomes; (void)prelim_corners4;
                (void)min_block_y; (void)biome_zoom_seed; (void)out_heightmaps;
                uint8_t code = 1u;
                if ((origin_bx == 0)) {
                    code = 5u;
                }
                for (int s = 0; s < section_count; ++s) {
                    out_voxels[(size_t)s << 12] = code;
                    out_meta[s * 4 + 0] = 1u;
                    out_meta[s * 4 + 1] = 0u;
                    out_meta[s * 4 + 2] = code;
                    out_meta[s * 4 + 3] = 0u;
                }
                *out_chunk_flag = 0u;
                return 0;
            }
            """;

        try (NativeCpuAotCompiler compiler = new NativeCpuAotCompiler(
            tempDir.resolve("paren_eq_cache"),
            new NativeCpuAotCompiler.AotConfig(true, 30, 512, 4, null)
        )) {
            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> irLib =
                compiler.compileArtifactAsync(irArt).get(30, TimeUnit.SECONDS);
            assertTrue(irLib.isPresent(), "IR module with if ((bx == 0)) must compile cleanly under host C11 compiler");

            final Optional<NativeCpuAotCompiler.LoadedAotLibrary> surfLib =
                compiler.compileSourceAsync(surfaceLikeSrc, OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME)
                    .get(30, TimeUnit.SECONDS);
            assertTrue(surfLib.isPresent(), "Surface C11 with if ((origin_bx == 0)) must compile cleanly under host C11 compiler");

            final CompactVanillaSurfaceWritebackBuffer wb = new CompactVanillaSurfaceWritebackBuffer(1);
            final ByteBuffer flagBuf = ByteBuffer.allocateDirect(4);
            final ByteBuffer haloBuf = ByteBuffer.allocateDirect(36 * 4);
            final ByteBuffer prelimBuf = ByteBuffer.allocateDirect(16);
            assertTrue(surfLib.get().tryInvokeApplyVanillaSurfaceChunk(
                MemorySegment.ofBuffer(wb.voxelsDirectBuffer()),
                MemorySegment.ofBuffer(wb.metaDirectBuffer()),
                MemorySegment.ofBuffer(flagBuf),
                0, 0, 0,
                MemorySegment.ofBuffer(haloBuf),
                MemorySegment.ofBuffer(prelimBuf),
                1, 0, 12345L,
                MemorySegment.ofBuffer(wb.heightmapsDirectBuffer())
            ));
            assertEquals(5, wb.voxelsDirectBuffer().get(0) & 0xFF);
        }
    }

    private static ConceptModule buildSyntheticSeededModule(final String fnName, final double bias) {
        final ConceptExpr x = new ConceptExpr.Var("x", ConceptType.F64);
        final ConceptExpr y = new ConceptExpr.Var("y", ConceptType.F64);
        final ConceptExpr z = new ConceptExpr.Var("z", ConceptType.F64);
        final ConceptExpr seed = new ConceptExpr.Cast(ConceptType.F64, new ConceptExpr.Var("seed", ConceptType.I64));
        final ConceptExpr sumXy = new ConceptExpr.BinaryOp(BinaryOperator.ADD, x, y, ConceptType.F64);
        final ConceptExpr sumXyz = new ConceptExpr.BinaryOp(BinaryOperator.ADD, sumXy, z, ConceptType.F64);
        final ConceptExpr sumSeed = new ConceptExpr.BinaryOp(BinaryOperator.ADD, sumXyz, seed, ConceptType.F64);
        final ConceptExpr result = new ConceptExpr.BinaryOp(BinaryOperator.ADD, sumSeed, new ConceptExpr.DoubleConst(bias), ConceptType.F64);

        final ConceptFunction fn = new ConceptFunction(
            "dev/leafcraft/goldleaf/worldgen/Synthetic",
            fnName,
            "(DDDJ)D",
            List.of(
                new ConceptParam("x", ConceptType.F64, 0),
                new ConceptParam("y", ConceptType.F64, 2),
                new ConceptParam("z", ConceptType.F64, 4),
                new ConceptParam("seed", ConceptType.I64, 6)
            ),
            ConceptType.F64,
            Map.of(),
            List.of(new ConceptStmt.Return(result)),
            false
        );
        final ConceptKernel3D kernel3D = new ConceptKernel3D(
            fnName + "_grid3d",
            fn,
            "out_buf",
            "origin_x",
            "origin_y",
            "origin_z",
            "step_scale",
            List.of(new ConceptParam("seed", ConceptType.I64, 6))
        );
        return new ConceptModule("synthetic:" + fnName, List.of(), List.of(), fn, kernel3D);
    }
}
