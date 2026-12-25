package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.compute.K4PathMlpModel;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.BatchLayout;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.EmitOptions;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.GpuExactArithmeticMode;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter.TranspiledArtifact;
import io.github.dailystruggle.bytecode.transpile.VulkanSpirvBackendEmitter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live hardware parity tests for the Vulkan Compute ({@code SPIR-V}) IR backend
 * ({@link VulkanSpirvBackendEmitter} + {@link GoldLeafVulkanBridge}, {@code goldleaf-ADR-029} §3).
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-035
 * @trace S-001, S-002, S-004, S-005
 */
public final class VulkanComputeParityTest {

    public static final class SampleNoiseFixture {
        public static double hashNoise(final long x, final long y, final long z, final long seed) {
            long h = seed ^ (x * 374761393L) ^ (y * 668265263L) ^ (z * 2147483647L);
            h = (h ^ (h >>> 13)) * 1274126177L;
            h = h ^ (h >>> 16);
            return (h & 0xFFFFFFFFL) / (double) 0xFFFFFFFFL;
        }
    }

    private static final String VULKAN_K4_GLSL = """
        #version 450
        #extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
        layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;

        layout(std430, set = 0, binding = 0) writeonly buffer OutBuf {
            int out_ints[];
        };
        layout(std430, set = 0, binding = 1) readonly buffer InBuf {
            int in_words[];
        };
        layout(std430, set = 0, binding = 2) buffer AuxBuf {
            uint aux_unused[];
        };
        layout(push_constant) uniform PushConstants {
            int pc[16];
        };

        int readI8(int byteOffset) {
            int w = in_words[byteOffset >> 2];
            int shift = (byteOffset & 3) << 3;
            int b = (w >> shift) & 0xFF;
            return (b >= 128) ? (b - 256) : b;
        }

        int readI32(int byteOffset) {
            return in_words[byteOffset >> 2];
        }

        void main() {
            int i = int(gl_GlobalInvocationID.x);
            int n = pc[0];
            if (i >= n) return;
            int d_in = pc[1];
            int h1 = pc[2];
            int h2 = pc[3];
            int d_out = pc[4];
            int m1 = pc[5];
            int sh1 = pc[6];
            int m2 = pc[7];
            int sh2 = pc[8];
            int mode = pc[9];
            int off_w1 = pc[10];
            int off_b1 = pc[11];
            int off_w2 = pc[12];
            int off_b2 = pc[13];
            int off_w3 = pc[14];
            int off_b3 = pc[15];
            int off_x = off_b3 + d_out * 4;

            int a1[128];
            int a2[128];
            int logits[64];

            int xi_base = off_x + i * d_in;
            for (int o = 0; o < h1; o++) {
                int acc = readI32(off_b1 + o * 4);
                int wbase = off_w1 + o * d_in;
                for (int k = 0; k < d_in; k++) {
                    acc += readI8(xi_base + k) * readI8(wbase + k);
                }
                if (acc < 0) acc = 0;
                int64_t sc = (int64_t(acc) * int64_t(m1)) >> uint(sh1);
                a1[o] = (sc > 127L) ? 127 : int(sc);
            }
            for (int o = 0; o < h2; o++) {
                int acc = readI32(off_b2 + o * 4);
                int wbase = off_w2 + o * h1;
                for (int k = 0; k < h1; k++) {
                    acc += a1[k] * readI8(wbase + k);
                }
                if (acc < 0) acc = 0;
                int64_t sc = (int64_t(acc) * int64_t(m2)) >> uint(sh2);
                a2[o] = (sc > 127L) ? 127 : int(sc);
            }
            for (int o = 0; o < d_out; o++) {
                int acc = readI32(off_b3 + o * 4);
                int wbase = off_w3 + o * h2;
                for (int k = 0; k < h2; k++) {
                    acc += a2[k] * readI8(wbase + k);
                }
                logits[o] = acc;
            }
            if (mode == 0) {
                int dst = i * d_out;
                for (int o = 0; o < d_out; o++) {
                    out_ints[dst + o] = logits[o];
                }
            } else {
                int best_a = 0;
                int second_a = 4;
                int best_v = logits[0];
                int second_v = (-2147483647 - 1);
                for (int a = 1; a < 9; a++) {
                    int v = logits[a];
                    if (v > best_v) {
                        second_v = best_v;
                        second_a = best_a;
                        best_v = v;
                        best_a = a;
                    } else if (v > second_v) {
                        second_v = v;
                        second_a = a;
                    }
                }
                int jump_bit = (logits[9] > 0) ? 1 : 0;
                int reach_bit = (logits[10] > 0) ? 1 : 0;
                out_ints[i] = (best_a & 0xF) | (jump_bit << 4) | (reach_bit << 5) | ((second_a & 0xF) << 8);
            }
        }
        """;

    private static byte[] loadClassBytes(final Class<?> cls) throws IOException {
        final String resource = cls.getName().replace('.', '/') + ".class";
        try (InputStream in = cls.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, "Missing class resource: " + resource);
            return in.readAllBytes();
        }
    }

    @Test
    void irTranspiledVulkanComputeMatchesJavaReferenceAcrossLayoutsOnLiveGpu() throws IOException {
        if (GoldLeafVulkanBridge.initialize() <= 0 || !VulkanSpirvBackendEmitter.isSpirvCompilerAvailable()) {
            return;
        }
        assertNotNull(GoldLeafVulkanBridge.deviceName(0));
        assertTrue(GoldLeafVulkanBridge.deviceSupportsInt64(0), "Primary Vulkan GPU should support shaderInt64");

        final byte[] clsBytes = loadClassBytes(SampleNoiseFixture.class);
        final String entryCls = SampleNoiseFixture.class.getName().replace('.', '/');
        final long seed = 0x1234_5678_9ABC_DEF0L;

        // 1. SECTION_4096_VOXEL (4 sections = 16,384 voxels, DOWNCAST_FP32)
        final TranspiledArtifact secArtifact = ConceptBackendEmitter.transpile(
            List.of(clsBytes),
            entryCls,
            "hashNoise",
            VulkanSpirvBackendEmitter.BACKEND_ID,
            EmitOptions.of(GpuExactArithmeticMode.DOWNCAST_FP32, BatchLayout.SECTION_4096_VOXEL)
        );
        final int batchCount = 4;
        final int totalVoxels = batchCount * 4096;
        final ByteBuffer originsBuf = ByteBuffer.allocateDirect(batchCount * 16).order(ByteOrder.LITTLE_ENDIAN);
        for (int t = 0; t < batchCount; t++) {
            originsBuf.putInt(t * 16, t * 16 - 32);
            originsBuf.putInt(t * 16 + 4, 64 + t * 16);
            originsBuf.putInt(t * 16 + 8, -16 + t * 32);
            originsBuf.putInt(t * 16 + 12, 0);
        }
        final ByteBuffer outBuf = ByteBuffer.allocateDirect(totalVoxels * 4).order(ByteOrder.LITTLE_ENDIAN);
        final int[] pc = new int[16];
        pc[3] = batchCount;
        pc[8] = (int) seed;
        pc[9] = (int) (seed >>> 32);

        try (GoldLeafVulkanBridge.CompiledPipeline pipe = GoldLeafVulkanBridge.compileGlsl(0, secArtifact.sourceCode())) {
            assertNotNull(pipe, "Vulkan SECTION_4096_VOXEL pipeline should compile cleanly");
            final int rc = pipe.dispatch(originsBuf, batchCount * 16, outBuf, totalVoxels * 4, null, 0, pc, (totalVoxels + 63) / 64, 1, 1, null);
            assertEquals(0, rc, "Vulkan SECTION_4096_VOXEL dispatch must succeed");
        }

        for (int t = 0; t < batchCount; t++) {
            final int ox = originsBuf.getInt(t * 16);
            final int oy = originsBuf.getInt(t * 16 + 4);
            final int oz = originsBuf.getInt(t * 16 + 8);
            for (int vox = 0; vox < 4096; vox++) {
                final int lx = vox & 15;
                final int lz = (vox >>> 4) & 15;
                final int ly = (vox >>> 8) & 15;
                final float expected = (float) SampleNoiseFixture.hashNoise(ox + lx, oy + ly, oz + lz, seed);
                final float actual = outBuf.getFloat((t * 4096 + vox) * 4);
                assertEquals(expected, actual, 1e-6f, "Mismatch at tile=" + t + " vox=" + vox);
            }
        }

        // 2. CORNER_GRID_4X8X4 (8 tiles = 600 corners, NATIVE_FP64 if supported)
        if (GoldLeafVulkanBridge.deviceSupportsFp64(0)) {
            final TranspiledArtifact fp64Artifact = ConceptBackendEmitter.transpile(
                List.of(clsBytes),
                entryCls,
                "hashNoise",
                VulkanSpirvBackendEmitter.BACKEND_ID,
                EmitOptions.of(GpuExactArithmeticMode.NATIVE_FP64, BatchLayout.CORNER_GRID_4X8X4)
            );
            final int tiles = 8;
            final int totalCorners = tiles * 75;
            final ByteBuffer cOrig = ByteBuffer.allocateDirect(tiles * 16).order(ByteOrder.LITTLE_ENDIAN);
            for (int t = 0; t < tiles; t++) {
                cOrig.putInt(t * 16, t * 64);
                cOrig.putInt(t * 16 + 4, -64 + t * 16);
                cOrig.putInt(t * 16 + 8, t * -48);
                cOrig.putInt(t * 16 + 12, 0);
            }
            final ByteBuffer cOut = ByteBuffer.allocateDirect(totalCorners * 8).order(ByteOrder.LITTLE_ENDIAN);
            final int[] pc64 = new int[16];
            pc64[3] = tiles;
            pc64[8] = (int) seed;
            pc64[9] = (int) (seed >>> 32);

            try (GoldLeafVulkanBridge.CompiledPipeline pipe = GoldLeafVulkanBridge.compileGlsl(0, fp64Artifact.sourceCode())) {
                assertNotNull(pipe, "Vulkan FP64 CORNER_GRID_4X8X4 pipeline should compile cleanly");
                final int rc = pipe.dispatch(cOrig, tiles * 16, cOut, totalCorners * 8, null, 0, pc64, (totalCorners + 63) / 64, 1, 1, null);
                assertEquals(0, rc, "Vulkan FP64 CORNER_GRID_4X8X4 dispatch must succeed");
            }

            for (int t = 0; t < tiles; t++) {
                final int ox = cOrig.getInt(t * 16);
                final int oy = cOrig.getInt(t * 16 + 4);
                final int oz = cOrig.getInt(t * 16 + 8);
                for (int localIdx = 0; localIdx < 75; localIdx++) {
                    final int cx = localIdx % 5;
                    final int cz = (localIdx / 5) % 5;
                    final int cy = localIdx / 25;
                    final double expected = SampleNoiseFixture.hashNoise(ox + (cx << 2), oy + (cy << 3), oz + (cz << 2), seed);
                    final double actual = cOut.getDouble((t * 75 + localIdx) * 8);
                    assertEquals(expected, actual, 1e-12, "FP64 corner mismatch at tile=" + t + " local=" + localIdx);
                }
            }
        }
    }

    @Test
    void vulkanSpirvK4Int8MlpMatchesPythonAndJavaBitExactlyAcrossAllReferenceSamples() throws IOException {
        if (GoldLeafVulkanBridge.initialize() <= 0 || !VulkanSpirvBackendEmitter.isSpirvCompilerAvailable()) {
            return;
        }
        final byte[] raw = K4PathMlpModel.readBundledRawBytes();
        final K4PathMlpModel.ReferenceSamples ref = K4PathMlpModel.readReferenceSamples(raw);
        assertNotNull(ref);

        try (K4PathMlpModel model = K4PathMlpModel.fromBytes(raw, "vk-k4-test");
             GoldLeafVulkanBridge.CompiledPipeline pipe = GoldLeafVulkanBridge.compileGlsl(0, VULKAN_K4_GLSL)) {
            assertNotNull(pipe, "Vulkan K4 INT8 MLP pipeline should compile cleanly");

            final int n = ref.n();
            final int[] javaPacked = new int[n];
            model.evalJava(ref.xIn(), n, null, javaPacked);

            final int offW1 = 0;
            final int offB1 = offW1 + model.h1() * model.dIn();
            final int offW2 = offB1 + model.h1() * 4;
            final int offB2 = offW2 + model.h2() * model.h1();
            final int offW3 = offB2 + model.h2() * 4;
            final int offB3 = offW3 + model.dOut() * model.h2();
            final int offX = offB3 + model.dOut() * 4;
            final int totalInBytes = offX + n * model.dIn();

            final ByteBuffer inBuf = ByteBuffer.allocateDirect(totalInBytes).order(ByteOrder.LITTLE_ENDIAN);
            // Copy raw weights from GLK4MD01 payload (starts at offset 40, identical layout w1,b1,w2,b2,w3,b3)
            inBuf.position(0);
            inBuf.put(raw, 40, offX);
            inBuf.put(ref.xIn());
            inBuf.rewind();

            final ByteBuffer hdr = ByteBuffer.wrap(raw, 24, 16).order(ByteOrder.LITTLE_ENDIAN);
            final int m1 = hdr.getInt();
            final int sh1 = hdr.getInt();
            final int m2 = hdr.getInt();
            final int sh2 = hdr.getInt();
            final int[] pc = new int[] {
                n, model.dIn(), model.h1(), model.h2(), model.dOut(),
                m1, sh1, m2, sh2,
                0, // raw int32 logits
                offW1, offB1, offW2, offB2, offW3, offB3
            };
            final ByteBuffer outLogitsBuf = ByteBuffer.allocateDirect(n * model.dOut() * 4).order(ByteOrder.LITTLE_ENDIAN);
            final int groups = (n + 63) / 64;
            final int rcLogits = pipe.dispatch(inBuf, totalInBytes, outLogitsBuf, n * model.dOut() * 4, null, 0, pc, groups, 1, 1, null);
            assertEquals(0, rcLogits, "Vulkan K4 logit dispatch must succeed");

            final int[] vkLogits = new int[n * model.dOut()];
            for (int i = 0; i < vkLogits.length; i++) {
                vkLogits[i] = outLogitsBuf.getInt(i * 4);
            }
            assertArrayEquals(ref.refLogits(), vkLogits, "Vulkan SPIR-V K4 INT8 logits must match Python bit-for-bit");

            pc[9] = 1; // packed actions
            final ByteBuffer outPackedBuf = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.LITTLE_ENDIAN);
            final int rcPacked = pipe.dispatch(inBuf, totalInBytes, outPackedBuf, n * 4, null, 0, pc, groups, 1, 1, null);
            assertEquals(0, rcPacked, "Vulkan K4 packed dispatch must succeed");

            final int[] vkPacked = new int[n];
            for (int i = 0; i < n; i++) {
                vkPacked[i] = outPackedBuf.getInt(i * 4);
            }
            assertArrayEquals(javaPacked, vkPacked, "Vulkan SPIR-V K4 packed actions must match Java bit-for-bit");
        }
    }

    @Test
    void irVulkanTerrainAcceleratorSectionPaletteFillAndSpirvDiskCacheMatchJavaBitExactly() throws IOException {
        assertTrue(GoldLeafVulkanBridge.resolveBundledResourcePath().startsWith("META-INF/native/"));
        if (GoldLeafVulkanBridge.initialize() <= 0 || !VulkanSpirvBackendEmitter.isSpirvCompilerAvailable()) {
            return;
        }
        // Build a DensityFunctionIrLowerer-style ConceptModule with gl_-prefixed helper/local names and kernel3D == null
        final io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptFunction helper =
            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptFunction(
                "dev/leafcraft/goldleaf/worldgen/LoweredDensity",
                "gl_height_term",
                "(III)F",
                List.of(
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam("bx", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32, 0),
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam("by", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32, 1),
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam("bz", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32, 2)
                ),
                io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32,
                java.util.Map.of("gl_tmp", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32),
                List.of(
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptStmt.Assign(
                        "gl_tmp",
                        io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32,
                        new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.BinaryOp(
                            io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.BinaryOperator.SUB,
                            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.FloatConst(50.5f),
                            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Cast(
                                io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32,
                                new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("by", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32)
                            ),
                            io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32
                        )
                    ),
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptStmt.Return(
                        new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("gl_tmp", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32)
                    )
                ),
                true
            );
        final io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptFunction entry =
            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptFunction(
                "dev/leafcraft/goldleaf/worldgen/LoweredDensity",
                "evalDensity",
                "(III)F",
                List.of(
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam("bx", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32, 0),
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam("by", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32, 1),
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptParam("bz", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32, 2)
                ),
                io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32,
                java.util.Map.of("gl_wave", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32),
                List.of(
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptStmt.Assign(
                        "gl_wave",
                        io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32,
                        new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.BinaryOp(
                            io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.BinaryOperator.ADD,
                            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Call(
                                helper.ownerClass(),
                                helper.name(),
                                helper.descriptor(),
                                List.of(
                                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("bx", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32),
                                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("by", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32),
                                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("bz", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32)
                                ),
                                io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32
                            ),
                            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.BinaryOp(
                                io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.BinaryOperator.MUL,
                                new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Cast(
                                    io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32,
                                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.BinaryOp(
                                        io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.BinaryOperator.BIT_AND,
                                        new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("bx", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32),
                                        new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.IntConst(7),
                                        io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.I32
                                    )
                                ),
                                new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.FloatConst(0.5f),
                                io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32
                            ),
                            io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32
                        )
                    ),
                    new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptStmt.Return(
                        new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptExpr.Var("gl_wave", io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptType.F32)
                    )
                ),
                true
            );
        final io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptModule module =
            new io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr.ConceptModule(
                "vk_terrain_u2_test",
                List.of(),
                List.of(helper),
                entry,
                null,
                null,
                List.of()
            );

        final java.nio.file.Path cacheDir = java.nio.file.Files.createTempDirectory("goldleaf-vk-cache-test-");
        try {
            final long dispatchesBefore = GoldLeafVulkanBridge.deviceDispatchCount(0);
            try (VulkanSpirvKernelCache cache1 = new VulkanSpirvKernelCache(cacheDir);
                 IrVulkanTerrainAccelerator accel = new IrVulkanTerrainAccelerator(cache1, 0)) {
                assertTrue(accel.isGpuReady());
                final IrVulkanTerrainAccelerator.CompiledVulkanKernel compiled = accel.compileSectionFillModule(
                    module, "vk_u2_parity", TerrainGenerationAccelerator.ParityMode.VANILLA_EXACT
                );
                assertNotNull(compiled, "Vulkan SECTION_PALETTE_FILL_U2 kernel must compile");
                assertTrue(compiled.hasLivePipeline());
                assertEquals(1L, cache1.sourceCompiles());

                // 2 chunks x 8 sections (y = 0..127), seaLevel = 63, deepFluidY = -54
                final int waveSize = 2;
                final int sectionCount = 8;
                final int seaLevel = 63;
                final int deepFluidY = -54;
                final int[] origins = new int[] { 0, 0, 0, 0, 16, 0, -16, 0 };
                final CompactSectionWritebackBuffer outBuf = new CompactSectionWritebackBuffer(waveSize * sectionCount);
                accel.executeSectionPaletteFillBatch(compiled, origins, waveSize, sectionCount, seaLevel, deepFluidY, outBuf);
                assertTrue(GoldLeafVulkanBridge.deviceDispatchCount(0) > dispatchesBefore);

                for (int c = 0; c < waveSize; c++) {
                    final int ox = origins[c * 4];
                    final int baseY = origins[c * 4 + 1];
                    final int oz = origins[c * 4 + 2];
                    for (int s = 0; s < sectionCount; s++) {
                        final int gSec = c * sectionCount + s;
                        int expMask = 0;
                        int expNonEmpty = 0;
                        int expFluid = 0;
                        for (int ly = 0; ly < 16; ly++) {
                            final int by = baseY + (s << 4) + ly;
                            for (int lz = 0; lz < 16; lz++) {
                                for (int lx = 0; lx < 16; lx++) {
                                    final int bx = ox + lx;
                                    final float d = (50.5f - (float) by) + ((float) (bx & 7)) * 0.5f;
                                    final int expCode = d > 0.0f ? 1 : (by < deepFluidY ? 3 : (by < seaLevel ? 2 : 0));
                                    assertEquals(expCode, outBuf.voxelCode(gSec, lx, ly, lz),
                                        "Voxel mismatch chunk=" + c + " sec=" + s + " (" + lx + "," + ly + "," + lz + ")");
                                    expMask |= (1 << expCode);
                                    if (expCode != 0) {
                                        expNonEmpty++;
                                    }
                                    if (expCode >= 2) {
                                        expFluid++;
                                    }
                                }
                            }
                        }
                        assertEquals(expMask, outBuf.codeMask(gSec), "codeMask mismatch sec=" + gSec);
                        assertEquals(expNonEmpty, outBuf.nonEmptyCount(gSec), "nonEmptyCount mismatch sec=" + gSec);
                        assertEquals(expFluid, outBuf.fluidCount(gSec), "fluidCount mismatch sec=" + gSec);
                    }
                }
            }
            // Second cache pointing at same directory must hit persisted .spv on disk with zero recompile
            try (VulkanSpirvKernelCache cache2 = new VulkanSpirvKernelCache(cacheDir);
                 IrVulkanTerrainAccelerator accel2 = new IrVulkanTerrainAccelerator(cache2, 0)) {
                final IrVulkanTerrainAccelerator.CompiledVulkanKernel hit = accel2.compileSectionFillModule(
                    module, "vk_u2_parity", TerrainGenerationAccelerator.ParityMode.VANILLA_EXACT
                );
                assertNotNull(hit);
                assertEquals(1L, cache2.diskSpirvHits(), "Second cache must load persisted .spv from disk");
                assertEquals(0L, cache2.sourceCompiles(), "Disk SPIR-V hit must not invoke glslc");
            }
        } finally {
            try (var stream = java.nio.file.Files.walk(cacheDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (final IOException ignored) {
                    }
                });
            }
        }
    }

    @Test
    void dispatchHybridCpuTerrainWaveAsyncReturnsImmediatelyAndIsolatesPartialFailures() throws Exception {
        final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.LongAdder counter = new java.util.concurrent.atomic.LongAdder();
        try {
            final java.util.concurrent.CountDownLatch bothEntered = new java.util.concurrent.CountDownLatch(2);
            final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            final var tasks = List.of(
                new net.minecraft.world.level.ChunkPos(10, 20),
                new net.minecraft.world.level.ChunkPos(11, 20)
            );
            final var futures = IrVulkanTerrainAccelerator.dispatchHybridCpuTerrainWaveAsync(
                tasks,
                pos -> {
                    bothEntered.countDown();
                    try {
                        assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    } catch (final InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    return pos.x() == 10;
                },
                pos -> pos,
                pool,
                closed,
                counter
            );
            assertEquals(2, futures.size());
            org.junit.jupiter.api.Assertions.assertFalse(futures.get(0).isDone());
            org.junit.jupiter.api.Assertions.assertFalse(futures.get(1).isDone());
            assertTrue(bothEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            release.countDown();
            assertTrue(futures.get(0).get(5, java.util.concurrent.TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertFalse(futures.get(1).get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1L, counter.sum());

            // Closed state fails closed immediately without hanging ([DSN-1], S-002).
            closed.set(true);
            final var closedFutures = IrVulkanTerrainAccelerator.dispatchHybridCpuTerrainWaveAsync(
                tasks,
                pos -> true,
                pos -> pos,
                pool,
                closed,
                counter
            );
            org.junit.jupiter.api.Assertions.assertFalse(closedFutures.get(0).get(5, java.util.concurrent.TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertFalse(closedFutures.get(1).get(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void vulkanAcceleratorIsolatesNativeCpuSpilloverFromHostApply() throws Exception {
        final java.nio.file.Path cacheDir = java.nio.file.Files.createTempDirectory("goldleaf-vk-spillover-");
        try (VulkanSpirvKernelCache cache = new VulkanSpirvKernelCache(cacheDir)) {
            final IrVulkanTerrainAccelerator accel = new IrVulkanTerrainAccelerator(cache, 0);
            final java.util.concurrent.ExecutorService spillover = accel.nativeCpuSpilloverExecutor();
            try {
                if (spillover != null) {
                    assertTrue(
                        spillover != accel.hostApplyExecutor(),
                        "Vulkan nativeCpuSpilloverExecutor must be isolated from hostApplyExecutor"
                    );
                    assertTrue(accel.nativeCpuSpilloverThreadCount() >= 1);
                } else {
                    assertEquals(0, accel.nativeCpuSpilloverThreadCount());
                }
            } finally {
                accel.close();
            }
            if (spillover != null) {
                assertTrue(spillover.isShutdown(), "Vulkan close() must shut down dedicated spillover executor (S-002)");
            }
        } finally {
            try (var stream = java.nio.file.Files.walk(cacheDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (final IOException ignored) {
                    }
                });
            }
        }
    }
}
