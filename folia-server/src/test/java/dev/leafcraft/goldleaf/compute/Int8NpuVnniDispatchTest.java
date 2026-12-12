package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.compute.K4Int8BatchDispatcher.DispatchResult;
import dev.leafcraft.goldleaf.compute.K4Int8BatchDispatcher.ResolvedTier;
import dev.leafcraft.goldleaf.compute.K4Int8BatchDispatcher.WorkloadClass;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies targeted dense {@code INT8} NPU / {@code VNNI} / {@code SDOT} / {@code AVX2} /
 * {@code OpenCL} / {@code Vulkan} dispatch for {@code K4} pathfinding MLPs
 * ({@code goldleaf-ADR-035} §2.4, {@code goldleaf-ADR-029} §3).
 *
 * @governedBy goldleaf-ADR-035, goldleaf-ADR-029
 * @trace S-001, S-002, S-004, S-005
 */
public final class Int8NpuVnniDispatchTest {

    @Test
    void probeAndAdmissionBoundaryEnforceDenseInt8ScopeAndPageAlignment() throws IOException {
        final int caps = GoldLeafNativeBridge.int8AccelCaps();
        assertNotEquals(0, caps & GoldLeafNativeBridge.GL_INT8_CAP_SCALAR, "Scalar INT8 cap must always be set");
        final String summary = GoldLeafNativeBridge.int8AccelSummary();
        assertNotNull(summary);
        assertTrue(summary.contains("SCALAR"), "Summary must include SCALAR: " + summary);

        final byte[] raw = K4PathMlpModel.readBundledRawBytes();
        try (K4PathMlpModel model = K4PathMlpModel.fromBytes(raw, "int8-admit-test");
             K4Int8BatchDispatcher dispatcher = new K4Int8BatchDispatcher(2048, 32, 16)) {
            assertTrue(dispatcher.isPageAlignedForDma(), "K4 DMA slab must be 4096-byte page aligned");

            final byte[] x = new byte[32];
            final int[] out = new int[16];
            assertThrows(
                IllegalArgumentException.class,
                () -> dispatcher.evalBatch(WorkloadClass.BRANCHY_TERRAIN_OR_REDSTONE, model, x, 1, false, out, "auto"),
                "Branchy terrain/redstone workloads must be rejected from NPU/VNNI K4 dispatcher"
            );
            assertThrows(
                IllegalArgumentException.class,
                () -> dispatcher.evalBatch(WorkloadClass.VARIABLE_LENGTH_CODEC, model, x, 1, false, out, "auto"),
                "Variable-length codecs must be rejected from NPU/VNNI K4 dispatcher"
            );

            // Requesting 'npu' on a non-NPU host must fail open cleanly (S-004) without throwing.
            final DispatchResult npuRes = dispatcher.evalBatch(
                WorkloadClass.DENSE_INT8_K4_MLP, model, x, 1, true, out, "npu"
            );
            assertEquals(1, npuRes.sampleCount());
            assertNotNull(npuRes.executedTier());
            assertTrue(npuRes.fellBackOpen(), "Unbound NPU preference must honestly report fellBackOpen=true");
        }
    }

    @Test
    void npuExecutorSpiHonestFallbackAndK4PathPlannerProductionRouting() throws IOException {
        // 1. ArbiterPolicy propagates entities.advanced.k4-backend cleanly
        final dev.leafcraft.goldleaf.config.GoldLeafConfig cfg = dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        cfg.entities.advanced.k4Backend = "vulkan";
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy =
            GoldLeafWorkloadArbiter.ArbiterPolicy.fromConfig(cfg.compute, cfg.entities);
        assertEquals("vulkan", policy.entityK4Backend());

        final byte[] raw = K4PathMlpModel.readBundledRawBytes();
        final K4PathMlpModel.ReferenceSamples ref = K4PathMlpModel.readReferenceSamples(raw);
        assertNotNull(ref);
        final int n = 32;
        final byte[] sliceX = java.util.Arrays.copyOf(ref.xIn(), n * ref.dIn());
        final int[] expectedPacked = new int[n];

        try (K4PathMlpModel model = K4PathMlpModel.fromBytes(raw, "int8-planner-routing-test")) {
            model.evalJava(sliceX, n, null, expectedPacked);

            // 2. K4PathPlanner.evalBatchForRegion honors explicit backends and tracks telemetry
            final long javaBefore = K4PathPlanner.totalJavaEvals();
            final int[] javaOut = new int[n];
            final DispatchResult javaRes = K4PathPlanner.evalBatchForRegion(model, sliceX, n, true, javaOut, "java");
            assertEquals(ResolvedTier.JAVA_FALLBACK, javaRes.executedTier());
            assertArrayEquals(expectedPacked, javaOut);
            assertTrue(K4PathPlanner.totalJavaEvals() >= javaBefore + n);

            final int[] vkOut = new int[n];
            final DispatchResult vkRes = K4PathPlanner.evalBatchForRegion(model, sliceX, n, true, vkOut, "vulkan");
            assertArrayEquals(expectedPacked, vkOut);
            if (dev.leafcraft.goldleaf.worldgen.GoldLeafVulkanBridge.isAvailable()) {
                assertEquals(ResolvedTier.GPU_VULKAN, vkRes.executedTier());
            }

            // 3. Pluggable NpuInt8Executor SPI routes 'npu' with fellBackOpen=false when bound
            assertTrue(!K4Int8BatchDispatcher.hasExecutableNpuBackend());
            final K4Int8BatchDispatcher.NpuInt8Executor mockNpu = new K4Int8BatchDispatcher.NpuInt8Executor() {
                @Override
                public boolean isAvailable() {
                    return true;
                }

                @Override
                public String backendName() {
                    return "mock-xdna-loopback";
                }

                @Override
                public boolean evalK4Batch(
                    final K4PathMlpModel m,
                    final java.lang.foreign.MemorySegment xInSlab,
                    final java.lang.foreign.MemorySegment outSlab,
                    final int sampleCount,
                    final boolean packedMode
                ) {
                    final byte[] tmpX = new byte[sampleCount * m.dIn()];
                    java.lang.foreign.MemorySegment.copy(
                        xInSlab, java.lang.foreign.ValueLayout.JAVA_BYTE, 0L, tmpX, 0, tmpX.length
                    );
                    final int outCount = packedMode ? sampleCount : sampleCount * m.dOut();
                    final int[] tmpOut = new int[outCount];
                    m.evalJava(tmpX, sampleCount, packedMode ? null : tmpOut, packedMode ? tmpOut : null);
                    java.lang.foreign.MemorySegment.copy(
                        tmpOut, 0, outSlab, java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED, 0L, outCount
                    );
                    return true;
                }
            };
            K4Int8BatchDispatcher.registerNpuExecutor(mockNpu);
            try {
                assertTrue(K4Int8BatchDispatcher.hasExecutableNpuBackend());
                final long npuBefore = K4PathPlanner.totalNpuEvals();
                final int[] npuOut = new int[n];
                final DispatchResult npuRes = K4PathPlanner.evalBatchForRegion(model, sliceX, n, true, npuOut, "npu");
                assertEquals(ResolvedTier.NPU_XDNA_OR_INTEL_OR_COREML, npuRes.executedTier());
                assertTrue(!npuRes.fellBackOpen(), "Bound NPU executor must report fellBackOpen=false");
                assertArrayEquals(expectedPacked, npuOut);
                assertTrue(K4PathPlanner.totalNpuEvals() >= npuBefore + n);
            } finally {
                K4Int8BatchDispatcher.registerNpuExecutor(null);
            }
        }
    }

    @Test
    void avx2ScalarOpenClVulkanAndJavaMatchBitExactlyAcrossAll1900ReferenceSamples() throws IOException {
        final byte[] raw = K4PathMlpModel.readBundledRawBytes();
        final K4PathMlpModel.ReferenceSamples ref = K4PathMlpModel.readReferenceSamples(raw);
        assertNotNull(ref);
        final int n = ref.n();

        try (K4PathMlpModel model = K4PathMlpModel.fromBytes(raw, "int8-parity-test");
             K4Int8BatchDispatcher dispatcher = new K4Int8BatchDispatcher(Math.max(2048, n), model.dIn(), model.dOut())) {
            final int[] javaLogits = new int[n * model.dOut()];
            final int[] javaPacked = new int[n];
            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, false, javaLogits, "java");
            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, javaPacked, "java");
            assertArrayEquals(ref.refLogits(), javaLogits, "Java logits must match Python golden reference");

            if (GoldLeafNativeBridge.isAvailable()) {
                final int savedIsa = GoldLeafNativeBridge.activeIsa();
                try {
                    // 1. Scalar C11
                    GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_SCALAR);
                    final int[] scalarLogits = new int[n * model.dOut()];
                    final int[] scalarPacked = new int[n];
                    final DispatchResult rScalar = dispatcher.evalBatch(
                        WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, false, scalarLogits, "cpu"
                    );
                    dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, scalarPacked, "cpu");
                    assertEquals(ResolvedTier.CPU_SCALAR_C11, rScalar.executedTier());
                    assertArrayEquals(ref.refLogits(), scalarLogits, "Scalar C11 logits mismatch");
                    assertArrayEquals(javaPacked, scalarPacked, "Scalar C11 packed actions mismatch");

                    // 2. Host SIMD (AVX2 on Ryzen / AVX-512 VNNI / NEON SDOT)
                    GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
                    final int[] simdLogits = new int[n * model.dOut()];
                    final int[] simdPacked = new int[n];
                    final DispatchResult rSimd = dispatcher.evalBatch(
                        WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, false, simdLogits, "cpu"
                    );
                    dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, simdPacked, "cpu");
                    assertArrayEquals(ref.refLogits(), simdLogits, "SIMD (" + rSimd.executedTier() + ") logits mismatch");
                    assertArrayEquals(javaPacked, simdPacked, "SIMD (" + rSimd.executedTier() + ") packed actions mismatch");

                    // 3. OpenCL GPU (if available)
                    final int[] clLogits = new int[n * model.dOut()];
                    final DispatchResult rCl = dispatcher.evalBatch(
                        WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, false, clLogits, "gpu"
                    );
                    assertArrayEquals(ref.refLogits(), clLogits, "OpenCL/GPU (" + rCl.executedTier() + ") logits mismatch");

                    // 4. Vulkan SPIR-V GPU (if available)
                    final int[] vkLogits = new int[n * model.dOut()];
                    final DispatchResult rVk = dispatcher.evalBatch(
                        WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, false, vkLogits, "vulkan"
                    );
                    assertArrayEquals(ref.refLogits(), vkLogits, "Vulkan (" + rVk.executedTier() + ") logits mismatch");

                    // Gate 10 microbenchmark when -Dgoldleaf.bench.native=true
                    if (Boolean.getBoolean("goldleaf.bench.native")) {
                        final int iters = 150;
                        final int[] tmp = new int[n];

                        // Warmup
                        for (int i = 0; i < 15; i++) {
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "cpu");
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "gpu");
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "vulkan");
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "java");
                        }

                        GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_SCALAR);
                        final long tSc0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "cpu");
                        }
                        final long scNs = System.nanoTime() - tSc0;

                        GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
                        final long tSimd0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "cpu");
                        }
                        final long simdNs = System.nanoTime() - tSimd0;

                        final long tJava0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "java");
                        }
                        final long javaNs = System.nanoTime() - tJava0;

                        final long tCl0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "gpu");
                        }
                        final long clNs = System.nanoTime() - tCl0;

                        final long tVk0 = System.nanoTime();
                        for (int i = 0; i < iters; i++) {
                            dispatcher.evalBatch(WorkloadClass.DENSE_INT8_K4_MLP, model, ref.xIn(), n, true, tmp, "vulkan");
                        }
                        final long vkNs = System.nanoTime() - tVk0;

                        System.out.printf(
                            "[Gate10-K4-INT8] %d samples x %d | caps=%s | java=%.2fms scalarC=%.2fms %s=%.2fms (%.2fx vs scalarC, %.2fx vs java) | opencl(%s)=%.2fms | vulkan(%s)=%.2fms%n",
                            n, iters, GoldLeafNativeBridge.int8AccelSummary(),
                            javaNs / 1e6, scNs / 1e6,
                            rSimd.executedTier(), simdNs / 1e6,
                            (double) scNs / Math.max(1.0, simdNs),
                            (double) javaNs / Math.max(1.0, simdNs),
                            rCl.executedTier(), clNs / 1e6,
                            rVk.executedTier(), vkNs / 1e6
                        );
                    }
                } finally {
                    GoldLeafNativeBridge.setIsaOverride(savedIsa);
                }
            }
        }
    }
}
