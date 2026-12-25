package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.Objects;

/**
 * Hybrid Native-CPU + GPU Worldgen Dispatch Policy ({@code goldleaf-ADR-029} §2,
 * {@code goldleaf-ADR-027} §1).
 *
 * <p>Routes worldgen waves across GoldLeaf's three compute tiers:
 * <ol>
 *   <li><b>CPU-only hosts ({@code gpuAvailable == false}):</b> routes directly to Tier 1 Native
 *       CPU SIMD (bypassing {@link WorldgenWaveCoalescer} wait deadlines), falling back to Tier 0
 *       Java if the native library is unavailable or disabled.</li>
 *   <li><b>Discrete-GPU &amp; unified-memory iGPU hosts ({@code gpuAvailable == true}):</b>
 *       <ul>
 *         <li>Sparse exploration ({@code waveSize < effectiveMinWaveSize}): executes inline on
 *             Tier 1 Native CPU SIMD with zero coalescer wait and zero PCIe round-trip.</li>
 *         <li>Burst exploration &amp; pregen ({@code waveSize >= effectiveMinWaveSize}): routes to
 *             Tier 2 GPU, with optional {@code hybrid-cpu-spillover} onto Tier 1 Native CPU when
 *             the GPU queue is saturated.</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-027
 * @trace S-004, S-005
 */
public final class HybridWorldgenDispatcher {

    public enum ExecutionTier {
        TIER_2_GPU,
        TIER_1_NATIVE_CPU,
        TIER_0_JAVA
    }

    public record Policy(
        boolean nativeCpuEnabled,
        int gpuMinWaveSize,
        int igpuMinWaveSize,
        boolean hybridCpuSpillover
    ) {
        public Policy {
            if (gpuMinWaveSize < 1) {
                throw new IllegalArgumentException("gpuMinWaveSize must be >= 1, got " + gpuMinWaveSize);
            }
            if (igpuMinWaveSize < 1) {
                throw new IllegalArgumentException("igpuMinWaveSize must be >= 1, got " + igpuMinWaveSize);
            }
        }

        public static Policy fromConfig() {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            if (cfg == null || cfg.worldgen == null) {
                return new Policy(true, 4, 2, false);
            }
            return new Policy(
                cfg.worldgen.nativeCpuEnabled,
                Math.max(1, cfg.worldgen.gpuMinWaveSize),
                Math.max(1, cfg.worldgen.igpuMinWaveSize),
                cfg.worldgen.hybridCpuSpillover
            );
        }
    }

    public record DispatchDecision(
        ExecutionTier tier,
        boolean bypassCoalescerWait,
        String reason
    ) {
        public DispatchDecision {
            Objects.requireNonNull(tier, "tier");
            Objects.requireNonNull(reason, "reason");
        }
    }

    private HybridWorldgenDispatcher() {
    }

    public static DispatchDecision decide(
        final Policy policy,
        final int waveSize,
        final boolean gpuAvailable,
        final boolean unifiedMemoryIgpu,
        final boolean gpuSaturated,
        final boolean nativeCpuAvailable
    ) {
        Objects.requireNonNull(policy, "policy");
        if (waveSize < 1) {
            throw new IllegalArgumentException("waveSize must be >= 1, got " + waveSize);
        }
        final boolean canUseNativeCpu = policy.nativeCpuEnabled() && nativeCpuAvailable;

        if (!gpuAvailable) {
            if (canUseNativeCpu) {
                return new DispatchDecision(ExecutionTier.TIER_1_NATIVE_CPU, true, "cpu_only_native_simd");
            }
            return new DispatchDecision(ExecutionTier.TIER_0_JAVA, true, "cpu_only_java_fallback");
        }

        final int effectiveMinWaveSize = unifiedMemoryIgpu
            ? policy.igpuMinWaveSize()
            : policy.gpuMinWaveSize();

        if (waveSize < effectiveMinWaveSize) {
            if (canUseNativeCpu) {
                return new DispatchDecision(
                    ExecutionTier.TIER_1_NATIVE_CPU,
                    true,
                    unifiedMemoryIgpu ? "igpu_sparse_inline_native_cpu" : "dgpu_sparse_inline_native_cpu"
                );
            }
            return new DispatchDecision(ExecutionTier.TIER_2_GPU, false, "sparse_native_cpu_unavailable_use_gpu");
        }

        if (gpuSaturated && policy.hybridCpuSpillover() && canUseNativeCpu) {
            return new DispatchDecision(ExecutionTier.TIER_1_NATIVE_CPU, true, "gpu_saturated_hybrid_cpu_spillover");
        }

        return new DispatchDecision(
            ExecutionTier.TIER_2_GPU,
            false,
            unifiedMemoryIgpu ? "igpu_burst_wave" : "dgpu_burst_wave"
        );
    }
}
