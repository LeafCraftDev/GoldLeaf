package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.compute.ComputeService;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code P2_STEADY_STATE_IO_NET} OpenCL 1.2 batch static {@code PathType} nibble pre-baker
 * ({@code goldleaf:bake_static_pathtype_batch}, {@code goldleaf-ADR-027} §3.5).
 *
 * <p>Maps {@code 4,096} runtime block IDs per dirtied section through a precomputed static
 * {@code PathType} lookup table ({@code 1..9} static codes, {@code 15 = SENTINEL_DYNAMIC_OVERRIDE}
 * for doors/fences/fluids/rails) into compact {@code 2,048}-byte packed nibble tables installed
 * into {@link ChunkEpochPathTypeCache} fenced by {@code sectionEpoch}. Enforces
 * {@link GoldLeafWorkloadArbiter} {@code P0}/{@code P1} preemption, batch threshold
 * ({@code >= 8} sections), deterministic off-heap buffer release ({@code S-002}), and fail-open
 * CPU fallback ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-038
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class GpuPathTypeBakeCoordinator {

    public static final String KERNEL_ID = "goldleaf:bake_static_pathtype_batch";
    public static final String KERNEL_NAME = "bake_static_pathtype_batch";
    public static final String OWNER_ID = "goldleaf:pathtype_bake";
    public static final int SECTION_VOXELS = ChunkEpochPathTypeCache.SECTION_VOLUME;
    public static final int NIBBLE_BYTES = ChunkEpochPathTypeCache.NIBBLE_ARRAY_BYTES;
    public static final int DEFAULT_MIN_SECTIONS = 8;
    public static final int MAX_SECTIONS_PER_BATCH = 256;
    public static final int DEFAULT_MAX_INPUT_BYTES = 8 * 1024 * 1024;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = MAX_SECTIONS_PER_BATCH * NIBBLE_BYTES;
    public static final int DEFAULT_MAX_GLOBAL_WORK_ITEMS = MAX_SECTIONS_PER_BATCH * NIBBLE_BYTES;

    private static final Logger LOGGER = LoggerFactory.getLogger(GpuPathTypeBakeCoordinator.class);

    private static final PinnedComputeBufferPool DIRECT_BUF_POOL = new PinnedComputeBufferPool(
        DEFAULT_MAX_INPUT_BYTES,
        8,
        32L * 1024L * 1024L
    );

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_HANDLE =
        new AtomicReference<>();
    private static final AtomicLong TOTAL_GPU_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_CPU_FALLBACK_SECTIONS = new AtomicLong();

    public record BakeOutcome(
        byte[][] packedNibbles2048,
        boolean executedOnGpu,
        GoldLeafWorkloadArbiter.SpillReason spillReason
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof BakeOutcome other
                && this.executedOnGpu == other.executedOnGpu
                && this.spillReason == other.spillReason
                && java.util.Arrays.deepEquals(this.packedNibbles2048, other.packedNibbles2048));
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.deepHashCode(this.packedNibbles2048);
            result = 31 * result + Boolean.hashCode(this.executedOnGpu);
            result = 31 * result + Objects.hashCode(this.spillReason);
            return result;
        }

        @Override
        public String toString() {
            return "BakeOutcome[sections=" + (this.packedNibbles2048 != null ? this.packedNibbles2048.length : -1)
                + ", executedOnGpu=" + this.executedOnGpu
                + ", spillReason=" + this.spillReason + "]";
        }
    }

    /**
     * Zero-FP64 OpenCL 1.2 nibble-packing kernel (1 work-item per packed byte = 2 adjacent voxels,
     * zero atomics, coalesced reads/writes).
     */
    public static final String OPENCL_SOURCE = """
        __kernel void bake_static_pathtype_batch(
            __global const uchar* in_buf,
            __global uchar* state_buf,
            __global uchar* out_buf,
            __constant const int* params,
            const int param_count,
            const int global_items
        ) {
            (void)state_buf;
            const int gid = (int)get_global_id(0);
            if (gid >= global_items || param_count < 3) {
                return;
            }
            const int section_count = params[0];
            const int lut_len = params[1];
            const int aligned_lut_len = params[2];

            const int sec_idx = gid >> 11;
            const int byte_idx = gid & 2047;
            if (sec_idx >= section_count) {
                return;
            }

            __global const uchar* lut = in_buf;
            __global const int* sec_blocks = (__global const int*)(in_buf + aligned_lut_len)
                + ((size_t)sec_idx * 4096u);
            const int v0 = byte_idx << 1;
            const int id0 = sec_blocks[v0];
            const int id1 = sec_blocks[v0 + 1];
            const uchar c0 = (id0 >= 0 && id0 < lut_len) ? (lut[id0] & (uchar)0x0Fu) : (uchar)15u;
            const uchar c1 = (id1 >= 0 && id1 < lut_len) ? (lut[id1] & (uchar)0x0Fu) : (uchar)15u;
            out_buf[((size_t)sec_idx * 2048u) + (size_t)byte_idx] = (uchar)(c0 | (uchar)(c1 << 4));
        }
        """;

    private GpuPathTypeBakeCoordinator() {
    }

    public static ComputeService.KernelDescriptor builtInDescriptor(final String ownerId) {
        return new ComputeService.KernelDescriptor(
            ownerId,
            KERNEL_ID,
            KERNEL_NAME,
            OPENCL_SOURCE,
            "",
            DEFAULT_MAX_INPUT_BYTES,
            DEFAULT_MAX_OUTPUT_BYTES,
            0,
            DEFAULT_MAX_GLOBAL_WORK_ITEMS,
            GpuPathTypeBakeCoordinator::executeCpu
        );
    }

    /**
     * Pre-bakes static 4-bit {@code PathType} nibble arrays for a batch of immutable section
     * block-ID snapshots under {@link GoldLeafWorkloadArbiter} {@code P2_STEADY_STATE_IO_NET}.
     */
    public static BakeOutcome bakeBatch(
        final List<int[]> sectionBlockIds4096,
        final byte[] staticBlockCodeLut,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minBatchSections,
        final long nowNanos
    ) {
        Objects.requireNonNull(sectionBlockIds4096, "sectionBlockIds4096");
        Objects.requireNonNull(staticBlockCodeLut, "staticBlockCodeLut");
        Objects.requireNonNull(arbiter, "arbiter");
        if (sectionBlockIds4096.isEmpty()) {
            return new BakeOutcome(new byte[0][], false, GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD);
        }
        for (final int[] sec : sectionBlockIds4096) {
            if (sec == null || sec.length != SECTION_VOXELS) {
                throw new IllegalArgumentException("Every section snapshot must have length 4096");
            }
        }

        final int count = sectionBlockIds4096.size();
        final int lutLen = staticBlockCodeLut.length;
        final int alignedLutLen = (lutLen + 3) & ~3;
        final int inputBytes = alignedLutLen + (count * SECTION_VOXELS * Integer.BYTES);
        final int outputBytes = count * NIBBLE_BYTES;

        if (computeService == null
            || !computeService.isEnabled()
            || !computeService.isGpuAvailable()
            || count > MAX_SECTIONS_PER_BATCH
            || inputBytes > DEFAULT_MAX_INPUT_BYTES
            || outputBytes > DEFAULT_MAX_OUTPUT_BYTES) {
            return executeCpuFallback(
                sectionBlockIds4096, staticBlockCodeLut, GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED
            );
        }

        final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            (long) inputBytes + (long) outputBytes,
            count,
            Math.max(1, minBatchSections),
            circuitBreaker,
            nowNanos
        );
        if (!admission.admittedGpu() || admission.lease() == null) {
            return executeCpuFallback(sectionBlockIds4096, staticBlockCodeLut, admission.spillReason());
        }

        try (GoldLeafWorkloadArbiter.Lease ignoredLease = admission.lease();
             PinnedComputeBufferPool.Lease inLease = DIRECT_BUF_POOL.acquire(inputBytes);
             PinnedComputeBufferPool.Lease outLease = DIRECT_BUF_POOL.acquire(outputBytes)) {
            try {
                final ByteBuffer inBuf = inLease.buffer();
                final ByteBuffer outBuf = outLease.buffer();
                inBuf.clear();
                inBuf.put(staticBlockCodeLut);
                for (int pad = lutLen; pad < alignedLutLen; pad++) {
                    inBuf.put((byte) 0);
                }
                final IntBuffer intView = inBuf.asIntBuffer();
                for (final int[] sec : sectionBlockIds4096) {
                    intView.put(sec);
                }
                inBuf.position(inBuf.position() + (intView.position() << 2));
                inBuf.flip();

                final int[] params = new int[] { count, lutLen, alignedLutLen };
                final ComputeService.ComputeKernelHandle handle = getOrOpenHandle(computeService);
                final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                    inBuf, inputBytes, outBuf, outputBytes, params, count * NIBBLE_BYTES, 0, false
                );
                final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(handle, req);
                final byte[][] nibbles = new byte[count][NIBBLE_BYTES];
                final ByteBuffer dup = outBuf.duplicate();
                for (int s = 0; s < count; s++) {
                    dup.position(s * NIBBLE_BYTES);
                    dup.get(nibbles[s], 0, NIBBLE_BYTES);
                }
                final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                if (executedOnGpu) {
                    TOTAL_GPU_SECTIONS.addAndGet(count);
                    if (circuitBreaker != null) {
                        circuitBreaker.recordSuccess();
                    }
                    return new BakeOutcome(nibbles, true, GoldLeafWorkloadArbiter.SpillReason.NONE);
                }
                TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(count);
                return new BakeOutcome(nibbles, false, GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN);
            } catch (final Throwable gpuErr) {
                LOGGER.warn(
                    "[GoldLeaf-GpuPathType S-004] OpenCL PathType bake failed for {} sections; falling back to CPU",
                    count,
                    gpuErr
                );
                if (circuitBreaker != null) {
                    circuitBreaker.recordFailure(
                        gpuErr.getMessage() != null ? gpuErr.getMessage() : "gpu_pathtype_err",
                        gpuErr
                    );
                }
                return executeCpuFallback(
                    sectionBlockIds4096, staticBlockCodeLut, GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN
                );
            }
        }
    }

    /**
     * Fire-and-forget asynchronous pre-bake that installs finished {@code 2,048}-byte static
     * {@code PathType} nibble arrays into their corresponding {@link ChunkEpochPathTypeCache}
     * instances fenced by {@code sectionEpoch} ({@code F-001}, {@code S-001}, {@code S-005}).
     */
    public static CompletableFuture<BakeOutcome> submitBakeAndInstallAsync(
        final List<int[]> sectionBlockIds4096,
        final List<ChunkEpochPathTypeCache> targetCaches,
        final int[] sectionEpochs,
        final byte[] staticBlockCodeLut,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minBatchSections
    ) {
        Objects.requireNonNull(sectionBlockIds4096, "sectionBlockIds4096");
        Objects.requireNonNull(targetCaches, "targetCaches");
        Objects.requireNonNull(sectionEpochs, "sectionEpochs");
        if (sectionBlockIds4096.size() != targetCaches.size() || sectionBlockIds4096.size() != sectionEpochs.length) {
            throw new IllegalArgumentException("sectionBlockIds4096, targetCaches, and sectionEpochs must have identical length");
        }
        return CompletableFuture.supplyAsync(() -> {
            final BakeOutcome outcome = bakeBatch(
                sectionBlockIds4096, staticBlockCodeLut, computeService, arbiter, circuitBreaker, minBatchSections, System.nanoTime()
            );
            final byte[][] nibbles = outcome.packedNibbles2048();
            for (int i = 0; i < nibbles.length; i++) {
                final ChunkEpochPathTypeCache cache = targetCaches.get(i);
                if (cache != null && nibbles[i] != null) {
                    cache.installPrebakedNibbles(sectionEpochs[i], nibbles[i]);
                }
            }
            return outcome;
        });
    }

    /**
     * Bit-exact CPU nibble baker for a single 4,096-voxel section.
     */
    public static byte[] bakeSingleCpu(final int[] blockIds4096, final byte[] staticBlockCodeLut) {
        final byte[] out = new byte[NIBBLE_BYTES];
        final int lutLen = staticBlockCodeLut.length;
        for (int b = 0; b < NIBBLE_BYTES; b++) {
            final int id0 = blockIds4096[b << 1];
            final int id1 = blockIds4096[(b << 1) | 1];
            final int c0 = (id0 >= 0 && id0 < lutLen) ? (staticBlockCodeLut[id0] & 0x0F) : 15;
            final int c1 = (id1 >= 0 && id1 < lutLen) ? (staticBlockCodeLut[id1] & 0x0F) : 15;
            out[b] = (byte) (c0 | (c1 << 4));
        }
        return out;
    }

    private static BakeOutcome executeCpuFallback(
        final List<int[]> sectionBlockIds4096,
        final byte[] staticBlockCodeLut,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final int count = sectionBlockIds4096.size();
        final byte[][] out = new byte[count][];
        for (int s = 0; s < count; s++) {
            out[s] = bakeSingleCpu(sectionBlockIds4096.get(s), staticBlockCodeLut);
        }
        TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(count);
        return new BakeOutcome(out, false, reason);
    }

    public static void executeCpu(
        final ByteBuffer input,
        final @Nullable ByteBuffer state,
        final ByteBuffer output,
        final int[] params,
        final int globalWork
    ) {
        if (params.length < 3) {
            throw new IllegalArgumentException("Expected 3 params, got " + params.length);
        }
        final int sectionCount = params[0];
        final int lutLen = params[1];
        final int alignedLutLen = params[2];
        final ByteBuffer inLe = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer outLe = output.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final int maxGid = Math.min(globalWork, sectionCount * NIBBLE_BYTES);
        for (int gid = 0; gid < maxGid; gid++) {
            final int secIdx = gid >>> 11;
            final int byteIdx = gid & 2047;
            final int v0 = byteIdx << 1;
            final int base = alignedLutLen + (secIdx * SECTION_VOXELS * Integer.BYTES);
            final int id0 = inLe.getInt(base + (v0 << 2));
            final int id1 = inLe.getInt(base + ((v0 + 1) << 2));
            final int c0 = (id0 >= 0 && id0 < lutLen) ? (inLe.get(id0) & 0x0F) : 15;
            final int c1 = (id1 >= 0 && id1 < lutLen) ? (inLe.get(id1) & 0x0F) : 15;
            outLe.put(secIdx * NIBBLE_BYTES + byteIdx, (byte) (c0 | (c1 << 4)));
        }
    }

    private static ComputeService.ComputeKernelHandle getOrOpenHandle(final GoldLeafComputeServiceImpl service) {
        final ComputeService.ComputeKernelHandle existing = CACHED_HANDLE.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        final ComputeService.ComputeKernelHandle opened = service.openBuiltInKernel(OWNER_ID, KERNEL_ID);
        if (CACHED_HANDLE.compareAndSet(existing, opened)) {
            return opened;
        }
        opened.close();
        final ComputeService.ComputeKernelHandle winner = CACHED_HANDLE.get();
        return winner != null && !winner.isClosed() ? winner : service.openBuiltInKernel(OWNER_ID, KERNEL_ID);
    }

    public static void clearCachedHandleForTest() {
        final ComputeService.ComputeKernelHandle old = CACHED_HANDLE.getAndSet(null);
        if (old != null && !old.isClosed()) {
            old.close();
        }
    }

    public static void shutdownPool() {
        clearCachedHandleForTest();
        DIRECT_BUF_POOL.drainAll();
    }

    public static long totalGpuSections() {
        return TOTAL_GPU_SECTIONS.get();
    }

    public static long totalCpuFallbackSections() {
        return TOTAL_CPU_FALLBACK_SECTIONS.get();
    }
}
