package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.ref.Cleaner;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Targeted dense {@code INT8} multi-tier batch dispatcher for {@code K4} pathfinding MLPs and
 * policy-genome matrix evaluations ({@code goldleaf-ADR-035} §2.4, {@code goldleaf-ADR-029} §3).
 *
 * <p>Allocates a {@code 4096}-byte page-aligned ({@code 64}-byte cacheline-aligned) off-heap slab
 * matching the {@code EntityComputeSlab} DMA ABI so zero-copy {@code dma-buf}/{@code xrt::bo},
 * {@code AVX-512 VNNI}, {@code ARMv8.2-A SDOT}, {@code AVX2}, {@code OpenCL}, and {@code Vulkan}
 * share one memory layout without extra copies. Branchy worldgen/redstone/chunk-codec workloads
 * are strictly excluded via {@link WorkloadClass} ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-035, goldleaf-ADR-029
 * @trace S-001, S-002, S-004, S-005
 */
public final class K4Int8BatchDispatcher implements AutoCloseable {

    public static final long SLAB_PAGE_ALIGN = 4096L;
    public static final long SLAB_CACHELINE_ALIGN = 64L;
    public static final int DEFAULT_GPU_BATCH_THRESHOLD = 128;

    private static final Cleaner CLEANER = Cleaner.create();
    private static final AtomicReference<@Nullable NpuInt8Executor> ACTIVE_NPU_EXECUTOR = new AtomicReference<>();

    /**
     * Pluggable hardware NPU {@code INT8} execution backend ({@code XDNA XRT} / Intel {@code Level-Zero}
     * / Apple {@code CoreML} / ONNX Runtime EP) operating directly on the 4096-byte page-aligned
     * off-heap slabs ({@code goldleaf-ADR-035} §2.4).
     */
    public interface NpuInt8Executor {
        boolean isAvailable();

        String backendName();

        boolean evalK4Batch(
            K4PathMlpModel model,
            MemorySegment xInSlab,
            MemorySegment outSlab,
            int sampleCount,
            boolean packedMode
        );
    }

    public static void registerNpuExecutor(final @Nullable NpuInt8Executor executor) {
        ACTIVE_NPU_EXECUTOR.set(executor);
    }

    public static @Nullable NpuInt8Executor activeNpuExecutor() {
        return ACTIVE_NPU_EXECUTOR.get();
    }

    /**
     * Returns {@code true} only when an executable {@link NpuInt8Executor} backend is bound and
     * ready to execute {@code K4} batches (distinct from {@link #hasHardwareNpuRuntime()}, which
     * only probes whether vendor driver libraries exist on the host).
     */
    public static boolean hasExecutableNpuBackend() {
        final NpuInt8Executor exec = ACTIVE_NPU_EXECUTOR.get();
        return exec != null && exec.isAvailable();
    }

    public enum WorkloadClass {
        DENSE_INT8_K4_MLP(true),
        DENSE_INT8_POLICY_GENOME(true),
        BRANCHY_TERRAIN_OR_REDSTONE(false),
        VARIABLE_LENGTH_CODEC(false);

        private final boolean eligible;

        WorkloadClass(final boolean eligible) {
            this.eligible = eligible;
        }

        public boolean isDenseInt8Eligible() {
            return this.eligible;
        }
    }

    public enum ResolvedTier {
        NPU_XDNA_OR_INTEL_OR_COREML,
        CPU_AVX512_VNNI,
        CPU_NEON_SDOT,
        CPU_AVX512,
        CPU_AVX2,
        CPU_NEON,
        CPU_SCALAR_C11,
        GPU_OPENCL,
        GPU_VULKAN,
        JAVA_FALLBACK
    }

    public record DispatchResult(
        ResolvedTier executedTier,
        int sampleCount,
        long elapsedNanos,
        boolean fellBackOpen
    ) {
    }

    private final int maxSamples;
    private final int maxDIn;
    private final int maxDOut;
    private final int gpuBatchThreshold;
    private final Arena slabArena;
    private final MemorySegment xInSlab;
    private final MemorySegment outLogitsSlab;
    private final MemorySegment outPackedSlab;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Cleaner.Cleanable cleanable;
    private final AtomicLong totalDispatches = new AtomicLong();
    private final AtomicLong npuDispatches = new AtomicLong();
    private final AtomicLong cpuSimdDispatches = new AtomicLong();
    private final AtomicLong gpuDispatches = new AtomicLong();
    private final AtomicLong javaFallbackDispatches = new AtomicLong();

    private static final class SlabReleaseAction implements Runnable {
        private final Arena arena;
        private final AtomicBoolean closedFlag;

        SlabReleaseAction(final Arena arena, final AtomicBoolean closedFlag) {
            this.arena = arena;
            this.closedFlag = closedFlag;
        }

        @Override
        public void run() {
            if (this.closedFlag.compareAndSet(false, true)) {
                this.arena.close();
            }
        }
    }

    public K4Int8BatchDispatcher(final int maxSamples, final int maxDIn, final int maxDOut) {
        this(maxSamples, maxDIn, maxDOut, DEFAULT_GPU_BATCH_THRESHOLD);
    }

    public K4Int8BatchDispatcher(
        final int maxSamples,
        final int maxDIn,
        final int maxDOut,
        final int gpuBatchThreshold
    ) {
        if (maxSamples <= 0 || maxDIn <= 0 || maxDOut <= 0 || gpuBatchThreshold <= 0) {
            throw new IllegalArgumentException("K4Int8BatchDispatcher dimensions and threshold must be positive");
        }
        this.maxSamples = maxSamples;
        this.maxDIn = maxDIn;
        this.maxDOut = maxDOut;
        this.gpuBatchThreshold = gpuBatchThreshold;
        this.slabArena = Arena.ofShared();
        final long xBytes = alignUp((long) maxSamples * maxDIn, SLAB_PAGE_ALIGN);
        final long logitsBytes = alignUp((long) maxSamples * maxDOut * 4L, SLAB_PAGE_ALIGN);
        final long packedBytes = alignUp((long) maxSamples * 4L, SLAB_PAGE_ALIGN);
        this.xInSlab = this.slabArena.allocate(xBytes, SLAB_PAGE_ALIGN);
        this.outLogitsSlab = this.slabArena.allocate(logitsBytes, SLAB_PAGE_ALIGN);
        this.outPackedSlab = this.slabArena.allocate(packedBytes, SLAB_PAGE_ALIGN);
        this.cleanable = CLEANER.register(this, new SlabReleaseAction(this.slabArena, this.closed));
    }

    private static long alignUp(final long n, final long align) {
        return (n + align - 1L) & ~(align - 1L);
    }

    public long xInSlabAddress() {
        return this.xInSlab.address();
    }

    public long outLogitsSlabAddress() {
        return this.outLogitsSlab.address();
    }

    public long outPackedSlabAddress() {
        return this.outPackedSlab.address();
    }

    public boolean isPageAlignedForDma() {
        return (this.xInSlab.address() & (SLAB_PAGE_ALIGN - 1L)) == 0L
            && (this.outLogitsSlab.address() & (SLAB_PAGE_ALIGN - 1L)) == 0L
            && (this.outPackedSlab.address() & (SLAB_PAGE_ALIGN - 1L)) == 0L;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    public int maxSamples() {
        return this.maxSamples;
    }

    public long totalDispatches() {
        return this.totalDispatches.get();
    }

    public long cpuSimdDispatches() {
        return this.cpuSimdDispatches.get();
    }

    public long gpuDispatches() {
        return this.gpuDispatches.get();
    }

    public long javaFallbackDispatches() {
        return this.javaFallbackDispatches.get();
    }

    /**
     * Resolves the highest available CPU SIMD tier for dense {@code INT8} matmul from
     * {@link GoldLeafNativeBridge#int8AccelCaps()}.
     */
    public static ResolvedTier detectNativeCpuInt8Tier() {
        if (!GoldLeafNativeBridge.isAvailable()) {
            return ResolvedTier.JAVA_FALLBACK;
        }
        final int caps = GoldLeafNativeBridge.int8AccelCaps();
        if ((caps & GoldLeafNativeBridge.GL_INT8_CAP_AVX512_VNNI) != 0) {
            return ResolvedTier.CPU_AVX512_VNNI;
        }
        if ((caps & GoldLeafNativeBridge.GL_INT8_CAP_NEON_SDOT) != 0) {
            return ResolvedTier.CPU_NEON_SDOT;
        }
        if ((caps & GoldLeafNativeBridge.GL_INT8_CAP_AVX512) != 0) {
            return ResolvedTier.CPU_AVX512;
        }
        if ((caps & GoldLeafNativeBridge.GL_INT8_CAP_AVX2) != 0) {
            return ResolvedTier.CPU_AVX2;
        }
        if ((caps & GoldLeafNativeBridge.GL_INT8_CAP_NEON) != 0) {
            return ResolvedTier.CPU_NEON;
        }
        return ResolvedTier.CPU_SCALAR_C11;
    }

    public static boolean hasHardwareNpuRuntime() {
        if (!GoldLeafNativeBridge.isAvailable()) {
            return false;
        }
        final int caps = GoldLeafNativeBridge.int8AccelCaps();
        return (caps & (GoldLeafNativeBridge.GL_INT8_CAP_XDNA_XRT
            | GoldLeafNativeBridge.GL_INT8_CAP_INTEL_NPU
            | GoldLeafNativeBridge.GL_INT8_CAP_COREML)) != 0;
    }

    /**
     * Evaluates a dense {@code INT8} {@code K4} batch using the requested backend policy
     * ({@code auto | npu | vnni | cpu | gpu | vulkan | java}), rejecting non-dense workloads
     * fail-closed ({@code S-004}) and failing open across hardware tiers when an optional
     * accelerator is unavailable.
     */
    public DispatchResult evalBatch(
        final WorkloadClass workloadClass,
        final K4PathMlpModel model,
        final byte[] xIn,
        final int sampleCount,
        final boolean packedMode,
        final int[] outInts,
        final @Nullable String backendPreference
    ) {
        Objects.requireNonNull(workloadClass, "workloadClass");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(xIn, "xIn");
        Objects.requireNonNull(outInts, "outInts");
        if (this.closed.get()) {
            throw new IllegalStateException("K4Int8BatchDispatcher has been closed");
        }
        if (!workloadClass.isDenseInt8Eligible()) {
            throw new IllegalArgumentException(
                "Workload class " + workloadClass + " is excluded from dense INT8 NPU/VNNI/K4 dispatch (ADR-035 §2.4)"
            );
        }
        if (sampleCount <= 0 || sampleCount > this.maxSamples
            || model.dIn() > this.maxDIn || model.dOut() > this.maxDOut) {
            throw new IllegalArgumentException(
                "Invalid K4 batch bounds: n=" + sampleCount + " dIn=" + model.dIn() + " dOut=" + model.dOut()
            );
        }
        final int requiredIn = sampleCount * model.dIn();
        final int requiredOut = packedMode ? sampleCount : sampleCount * model.dOut();
        if (xIn.length < requiredIn || outInts.length < requiredOut) {
            throw new IllegalArgumentException("Input/output buffer too small for K4 batch");
        }

        final String pref = backendPreference == null ? "auto" : backendPreference.trim().toLowerCase(Locale.ROOT);
        final long t0 = System.nanoTime();
        this.totalDispatches.incrementAndGet();

        // Explicit pure-Java path
        if ("java".equals(pref)) {
            runJava(model, xIn, sampleCount, packedMode, outInts);
            this.javaFallbackDispatches.incrementAndGet();
            return new DispatchResult(ResolvedTier.JAVA_FALLBACK, sampleCount, System.nanoTime() - t0, false);
        }

        // Explicit Vulkan SPIR-V GPU path
        if ("vulkan".equals(pref)) {
            if (model.evalGpuVulkan(xIn, sampleCount, packedMode, outInts)) {
                this.gpuDispatches.incrementAndGet();
                return new DispatchResult(ResolvedTier.GPU_VULKAN, sampleCount, System.nanoTime() - t0, false);
            }
            return fallbackNativeOrJava(model, xIn, sampleCount, packedMode, outInts, t0, true);
        }

        // Explicit OpenCL GPU path (falling over to Vulkan if OpenCL absent)
        if ("gpu".equals(pref)) {
            if (model.evalGpuOpenCl(xIn, sampleCount, packedMode, outInts)) {
                this.gpuDispatches.incrementAndGet();
                return new DispatchResult(ResolvedTier.GPU_OPENCL, sampleCount, System.nanoTime() - t0, false);
            }
            if (model.evalGpuVulkan(xIn, sampleCount, packedMode, outInts)) {
                this.gpuDispatches.incrementAndGet();
                return new DispatchResult(ResolvedTier.GPU_VULKAN, sampleCount, System.nanoTime() - t0, true);
            }
            return fallbackNativeOrJava(model, xIn, sampleCount, packedMode, outInts, t0, true);
        }

        // Explicit NPU preference: execute via bound NpuInt8Executor if available; otherwise
        // fail open cleanly to zero-copy CPU VNNI/SDOT/AVX2 -> GPU -> Java with fellBackOpen=true (S-004).
        if ("npu".equals(pref)) {
            final DispatchResult npuRes = tryExecuteOnBoundNpu(model, xIn, sampleCount, packedMode, outInts, t0);
            if (npuRes != null) {
                return npuRes;
            }
            return fallbackNativeOrJava(model, xIn, sampleCount, packedMode, outInts, t0, true);
        }

        // Explicit CPU / VNNI preference: always stay on zero-PCIe native CPU SIMD.
        if ("cpu".equals(pref) || "vnni".equals(pref)) {
            return fallbackNativeOrJava(model, xIn, sampleCount, packedMode, outInts, t0, false);
        }

        // Default 'auto' policy (ADR-035 §2.4):
        //   - Small batches (< gpuBatchThreshold) or CPUs with native VNNI/SDOT execute inline on zero-latency CPU SIMD.
        //   - Large batches try a bound NPU executor first, then OpenCL/Vulkan GPU, failing open to AVX2/C11/Java.
        final ResolvedTier cpuTier = detectNativeCpuInt8Tier();
        final boolean hasZeroCopyDotProductCpu =
            cpuTier == ResolvedTier.CPU_AVX512_VNNI || cpuTier == ResolvedTier.CPU_NEON_SDOT;
        if (sampleCount < this.gpuBatchThreshold || hasZeroCopyDotProductCpu) {
            return fallbackNativeOrJava(model, xIn, sampleCount, packedMode, outInts, t0, false);
        }
        final DispatchResult npuAuto = tryExecuteOnBoundNpu(model, xIn, sampleCount, packedMode, outInts, t0);
        if (npuAuto != null) {
            return npuAuto;
        }
        if (model.evalGpuOpenCl(xIn, sampleCount, packedMode, outInts)) {
            this.gpuDispatches.incrementAndGet();
            return new DispatchResult(ResolvedTier.GPU_OPENCL, sampleCount, System.nanoTime() - t0, false);
        }
        if (model.evalGpuVulkan(xIn, sampleCount, packedMode, outInts)) {
            this.gpuDispatches.incrementAndGet();
            return new DispatchResult(ResolvedTier.GPU_VULKAN, sampleCount, System.nanoTime() - t0, false);
        }
        return fallbackNativeOrJava(model, xIn, sampleCount, packedMode, outInts, t0, false);
    }

    private @Nullable DispatchResult tryExecuteOnBoundNpu(
        final K4PathMlpModel model,
        final byte[] xIn,
        final int sampleCount,
        final boolean packedMode,
        final int[] outInts,
        final long t0
    ) {
        final NpuInt8Executor exec = ACTIVE_NPU_EXECUTOR.get();
        if (exec == null || !exec.isAvailable()) {
            return null;
        }
        final int inBytes = sampleCount * model.dIn();
        final MemorySegment outSlab = packedMode ? this.outPackedSlab : this.outLogitsSlab;
        MemorySegment.copy(xIn, 0, this.xInSlab, ValueLayout.JAVA_BYTE, 0L, inBytes);
        if (!exec.evalK4Batch(model, this.xInSlab, outSlab, sampleCount, packedMode)) {
            return null;
        }
        final int outCount = packedMode ? sampleCount : sampleCount * model.dOut();
        MemorySegment.copy(outSlab, ValueLayout.JAVA_INT_UNALIGNED, 0L, outInts, 0, outCount);
        this.npuDispatches.incrementAndGet();
        return new DispatchResult(ResolvedTier.NPU_XDNA_OR_INTEL_OR_COREML, sampleCount, System.nanoTime() - t0, false);
    }

    public long npuDispatches() {
        return this.npuDispatches.get();
    }

    private DispatchResult fallbackNativeOrJava(
        final K4PathMlpModel model,
        final byte[] xIn,
        final int sampleCount,
        final boolean packedMode,
        final int[] outInts,
        final long t0,
        final boolean fellBackOpen
    ) {
        if (GoldLeafNativeBridge.isAvailable()) {
            final int inBytes = sampleCount * model.dIn();
            MemorySegment.copy(xIn, 0, this.xInSlab, ValueLayout.JAVA_BYTE, 0L, inBytes);
            final boolean ok = model.evalNativeC11(
                this.xInSlab,
                packedMode ? null : this.outLogitsSlab,
                packedMode ? this.outPackedSlab : null,
                sampleCount
            );
            if (ok) {
                final int outCount = packedMode ? sampleCount : sampleCount * model.dOut();
                MemorySegment.copy(
                    packedMode ? this.outPackedSlab : this.outLogitsSlab,
                    ValueLayout.JAVA_INT_UNALIGNED,
                    0L,
                    outInts,
                    0,
                    outCount
                );
                this.cpuSimdDispatches.incrementAndGet();
                return new DispatchResult(detectNativeCpuInt8Tier(), sampleCount, System.nanoTime() - t0, fellBackOpen);
            }
        }
        runJava(model, xIn, sampleCount, packedMode, outInts);
        this.javaFallbackDispatches.incrementAndGet();
        return new DispatchResult(ResolvedTier.JAVA_FALLBACK, sampleCount, System.nanoTime() - t0, true);
    }

    private static void runJava(
        final K4PathMlpModel model,
        final byte[] xIn,
        final int sampleCount,
        final boolean packedMode,
        final int[] outInts
    ) {
        if (packedMode) {
            model.evalJava(xIn, sampleCount, null, outInts);
        } else {
            model.evalJava(xIn, sampleCount, outInts, null);
        }
    }

    @Override
    public void close() {
        this.cleanable.clean();
    }
}
