package dev.leafcraft.goldleaf.worldgen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies unified-memory iGPU detection ({@code CL_DEVICE_HOST_UNIFIED_MEMORY} + vendor heuristics),
 * low {@code igpu-min-wave-size} hybrid routing, and zero-copy {@code CL_MEM_ALLOC_HOST_PTR}
 * map/unmap compute execution ({@code goldleaf-ADR-029} §3).
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-027
 * @trace S-001, S-002, S-004, S-005
 */
public final class UnifiedMemoryIgpuZeroCopyTest {

    private static final String TEST_KERNEL_SRC = """
        __kernel void goldleaf_unified_scale_add(
            __global const int* in_buf,
            __global uchar* state_unused,
            __global int* out_buf,
            __global const int* params,
            const int param_count,
            const int global_items
        ) {
            const int i = (int)get_global_id(0);
            if (i >= global_items || param_count < 2) {
                return;
            }
            const int mul = params[0];
            const int add = params[1];
            out_buf[i] = in_buf[i] * mul + add;
        }
        """;

    @Test
    void unifiedMemoryHeuristicsClassifyApusAndDiscreteGpusAccurately() {
        assertTrue(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("NVIDIA", "RTX 3090", true));
        assertFalse(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("NVIDIA Corporation", "NVIDIA GeForce RTX 3090", false));
        assertTrue(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("Advanced Micro Devices, Inc.", "AMD Radeon 780M Graphics", false));
        assertTrue(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("AMD", "AMD Radeon 890M", false));
        assertTrue(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("Intel(R) Corporation", "Intel(R) Iris(R) Xe Graphics", false));
        assertTrue(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("Intel(R) Corporation", "Intel(R) Arc(TM) Graphics", false));
        assertFalse(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("Intel(R) Corporation", "Intel(R) Arc(TM) A770 Graphics", false));
        assertTrue(GoldLeafOpenClBridge.classifyUnifiedMemoryHeuristic("Apple", "Apple M3 Max", false));
    }

    @Test
    void hybridDispatcherHonorsLowIgpuMinWaveSize() {
        final HybridWorldgenDispatcher.Policy policy = new HybridWorldgenDispatcher.Policy(true, 4, 2, false);

        // Wave size 2 stays inline on Native CPU for discrete GPU (min=4) but routes to GPU on unified iGPU (min=2)
        final HybridWorldgenDispatcher.DispatchDecision dgpu2 =
            HybridWorldgenDispatcher.decide(policy, 2, true, false, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU, dgpu2.tier());
        assertEquals("dgpu_sparse_inline_native_cpu", dgpu2.reason());

        final HybridWorldgenDispatcher.DispatchDecision igpu2 =
            HybridWorldgenDispatcher.decide(policy, 2, true, true, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_2_GPU, igpu2.tier());
        assertEquals("igpu_burst_wave", igpu2.reason());

        // Wave size 1 on unified iGPU with min=2 stays inline on Native CPU
        final HybridWorldgenDispatcher.DispatchDecision igpu1 =
            HybridWorldgenDispatcher.decide(policy, 1, true, true, false, true);
        assertEquals(HybridWorldgenDispatcher.ExecutionTier.TIER_1_NATIVE_CPU, igpu1.tier());
        assertEquals("igpu_sparse_inline_native_cpu", igpu1.reason());
    }

    @Test
    void openClUnifiedZeroCopyMapUnmapMatchesDiscreteDispatchBitExactly() {
        if (GoldLeafOpenClBridge.initialize() <= 0) {
            return;
        }
        final int count = 4096;
        final ByteBuffer inBuf = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer outDiscrete = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer outUnified = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN);
        final int[] expected = new int[count];
        for (int i = 0; i < count; i++) {
            final int v = (i * 37) ^ 0x5A3C;
            inBuf.putInt(i * 4, v);
            expected[i] = v * 7 + 13;
        }
        final int[] params = new int[] { 7, 13 };

        try (GoldLeafOpenClBridge.CompiledKernel kernel = GoldLeafOpenClBridge.compileFromSource(
            0, TEST_KERNEL_SRC, "goldleaf_unified_scale_add", "-cl-std=CL1.2", null
        )) {
            assertNotNull(kernel, "Test OpenCL kernel should compile cleanly");
            try {
                // Force discrete path first
                GoldLeafOpenClBridge.setUnifiedMemoryOverrideForTest(0, 0);
                assertFalse(GoldLeafOpenClBridge.deviceIsUnifiedMemory(0));
                final long zcBefore = GoldLeafOpenClBridge.deviceZeroCopyDispatchCount(0);
                final int rcDisc = kernel.dispatchComputeKernel(
                    inBuf, count * 4, null, outDiscrete, count * 4, params, count, 128, false, null
                );
                assertEquals(0, rcDisc, "Discrete OpenCL dispatch must succeed");
                assertEquals(zcBefore, GoldLeafOpenClBridge.deviceZeroCopyDispatchCount(0),
                    "Discrete mode must not increment zero-copy counter");

                // Switch to unified-memory CL_MEM_ALLOC_HOST_PTR map/unmap path
                GoldLeafOpenClBridge.setUnifiedMemoryOverrideForTest(0, 1);
                assertTrue(GoldLeafOpenClBridge.deviceIsUnifiedMemory(0));
                final int rcUnif = kernel.dispatchComputeKernel(
                    inBuf, count * 4, null, outUnified, count * 4, params, count, 128, true, null
                );
                assertEquals(0, rcUnif, "Unified zero-copy map/unmap dispatch must succeed");
                assertEquals(zcBefore + 1L, GoldLeafOpenClBridge.deviceZeroCopyDispatchCount(0),
                    "Unified zero-copy map/unmap dispatch must increment counter");

                final int[] actualDiscrete = new int[count];
                final int[] actualUnified = new int[count];
                for (int i = 0; i < count; i++) {
                    actualDiscrete[i] = outDiscrete.getInt(i * 4);
                    actualUnified[i] = outUnified.getInt(i * 4);
                }
                assertArrayEquals(expected, actualDiscrete, "Discrete OpenCL output must match CPU reference");
                assertArrayEquals(expected, actualUnified, "Unified zero-copy OpenCL output must match CPU reference");
            } finally {
                GoldLeafOpenClBridge.setUnifiedMemoryOverrideForTest(0, -1);
            }
        }
    }

    @Test
    void offTickChunkPacketControllerHonorsWireUnpackIgpuMinSectionsOnUnifiedIgpu() {
        final dev.leafcraft.goldleaf.config.GoldLeafConfig cfg = dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        cfg.network.gpuChunkWireMinSections = 16;
        cfg.compute.arbiter.wireUnpackIgpuMinSections = 8;

        assertEquals(
            16,
            dev.leafcraft.goldleaf.network.DefaultOffTickChunkPacketController.resolveGpuWireMinSections(
                cfg.network, cfg.compute, false
            ),
            "Discrete GPU must retain network.gpu-chunk-wire-min-sections"
        );
        assertEquals(
            8,
            dev.leafcraft.goldleaf.network.DefaultOffTickChunkPacketController.resolveGpuWireMinSections(
                cfg.network, cfg.compute, true
            ),
            "Unified-memory iGPU must lower batch threshold to compute.arbiter.wire-unpack-igpu-min-sections"
        );
    }
}
