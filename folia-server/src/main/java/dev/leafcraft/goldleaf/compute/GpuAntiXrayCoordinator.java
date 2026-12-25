package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.network.LcaAntiXrayFastPath;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.papermc.paper.compute.ComputeService;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code P2_STEADY_STATE_IO_NET} OpenCL 1.2 batch Anti-Xray obfuscation kernel & coordinator
 * ({@code goldleaf:obfuscate_sections_batch}, {@code goldleaf-ADR-027} §3.2).
 *
 * <p>Operates strictly over immutable section block-ID snapshots plus optional 6-face border
 * opacity halos captured on the owning Folia region thread ({@code F-001}, {@code S-005}).
 * Enforces {@link GoldLeafWorkloadArbiter} {@code P0}/{@code P1} preemption, minimum batch
 * thresholds ({@code >= 16} sections), deterministic off-heap buffer release ({@code S-002}), and
 * fail-open fallback to Tier 1 C11/AVX2 {@link LcaAntiXrayFastPath} ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-009, goldleaf-ADR-028
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class GpuAntiXrayCoordinator {

    public static final String KERNEL_ID = "goldleaf:obfuscate_sections_batch";
    public static final String KERNEL_NAME = "obfuscate_sections_batch";
    public static final String OWNER_ID = "goldleaf:antixray_batch";
    public static final int SECTION_VOXELS = LcaAntiXrayFastPath.SECTION_BLOCKS;
    public static final int HALO_BYTES_PER_SECTION = 6 * 256; // 6 faces x 16x16 opacity flags
    public static final int DEFAULT_MIN_SECTIONS = 16;
    public static final int MAX_SECTIONS_PER_BATCH = 256;
    public static final int DEFAULT_MAX_INPUT_BYTES = 8 * 1024 * 1024;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_MAX_GLOBAL_WORK_ITEMS = MAX_SECTIONS_PER_BATCH * SECTION_VOXELS;

    private static final Logger LOGGER = LoggerFactory.getLogger(GpuAntiXrayCoordinator.class);

    private static final PinnedComputeBufferPool DIRECT_BUF_POOL = new PinnedComputeBufferPool(
        DEFAULT_MAX_INPUT_BYTES,
        8,
        32L * 1024L * 1024L
    );

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_HANDLE =
        new AtomicReference<>();
    private static final AtomicLong TOTAL_GPU_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_CPU_FALLBACK_SECTIONS = new AtomicLong();

    /**
     * Immutable per-section Anti-Xray snapshot.
     *
     * @param blockIds4096     4,096 runtime block IDs in {@code (y << 8) | (z << 4) | x} order
     * @param borderHalo1536   optional 6-face border opacity halo ({@code 6 * 256} bytes, faces:
     *                         {@code 0=-X(y*16+z), 1=+X(y*16+z), 2=-Y(z*16+x), 3=+Y(z*16+x),
     *                         4=-Z(y*16+x), 5=+Z(y*16+x)}), or {@code null} to use
     *                         {@code assumeBoundaryOpaque}
     */
    public record SectionInput(int[] blockIds4096, byte @Nullable [] borderHalo1536) {
        public SectionInput {
            Objects.requireNonNull(blockIds4096, "blockIds4096");
            if (blockIds4096.length != SECTION_VOXELS) {
                throw new IllegalArgumentException("Expected 4096 block IDs, got " + blockIds4096.length);
            }
            if (borderHalo1536 != null && borderHalo1536.length != HALO_BYTES_PER_SECTION) {
                throw new IllegalArgumentException(
                    "Expected " + HALO_BYTES_PER_SECTION + " halo bytes, got " + borderHalo1536.length
                );
            }
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof SectionInput other
                && java.util.Arrays.equals(this.blockIds4096, other.blockIds4096)
                && java.util.Arrays.equals(this.borderHalo1536, other.borderHalo1536));
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.hashCode(this.blockIds4096);
            result = 31 * result + java.util.Arrays.hashCode(this.borderHalo1536);
            return result;
        }

        @Override
        public String toString() {
            return "SectionInput[blockIds4096Len=" + this.blockIds4096.length
                + ", borderHalo1536Len=" + (this.borderHalo1536 != null ? this.borderHalo1536.length : -1) + "]";
        }
    }

    public record BatchOutcome(
        int[][] obfuscatedSections,
        boolean executedOnGpu,
        GoldLeafWorkloadArbiter.SpillReason spillReason
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof BatchOutcome other
                && this.executedOnGpu == other.executedOnGpu
                && this.spillReason == other.spillReason
                && java.util.Arrays.deepEquals(this.obfuscatedSections, other.obfuscatedSections));
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.deepHashCode(this.obfuscatedSections);
            result = 31 * result + Boolean.hashCode(this.executedOnGpu);
            result = 31 * result + Objects.hashCode(this.spillReason);
            return result;
        }

        @Override
        public String toString() {
            return "BatchOutcome[sections=" + (this.obfuscatedSections != null ? this.obfuscatedSections.length : -1)
                + ", executedOnGpu=" + this.executedOnGpu
                + ", spillReason=" + this.spillReason + "]";
        }
    }

    /**
     * Zero-FP64 OpenCL 1.2 batch obfuscation kernel matching {@link LcaAntiXrayFastPath} bit-for-bit.
     */
    public static final String OPENCL_SOURCE = """
        static inline int is_opaque_id(__global const uchar* opaque_mask, const int mask_len, const int id) {
            return (id >= 0 && id < mask_len) ? (int)(opaque_mask[id] != (uchar)0) : 0;
        }

        static inline int is_neighbor_opaque(
            __global const int* sec_blocks,
            __global const uchar* opaque_mask,
            const int mask_len,
            __global const uchar* sec_halo,
            const int use_halo,
            const int assume_boundary_opaque,
            const int x,
            const int y,
            const int z
        ) {
            if (x < 0) {
                return use_halo ? (int)(sec_halo[0 * 256 + (y << 4) + z] != (uchar)0) : assume_boundary_opaque;
            }
            if (x >= 16) {
                return use_halo ? (int)(sec_halo[1 * 256 + (y << 4) + z] != (uchar)0) : assume_boundary_opaque;
            }
            if (y < 0) {
                return use_halo ? (int)(sec_halo[2 * 256 + (z << 4) + x] != (uchar)0) : assume_boundary_opaque;
            }
            if (y >= 16) {
                return use_halo ? (int)(sec_halo[3 * 256 + (z << 4) + x] != (uchar)0) : assume_boundary_opaque;
            }
            if (z < 0) {
                return use_halo ? (int)(sec_halo[4 * 256 + (y << 4) + x] != (uchar)0) : assume_boundary_opaque;
            }
            if (z >= 16) {
                return use_halo ? (int)(sec_halo[5 * 256 + (y << 4) + x] != (uchar)0) : assume_boundary_opaque;
            }
            const int nid = sec_blocks[(y << 8) | (z << 4) | x];
            return is_opaque_id(opaque_mask, mask_len, nid);
        }

        __kernel void obfuscate_sections_batch(
            __global const uchar* in_buf,
            __global uchar* state_buf,
            __global uchar* out_buf,
            __constant const int* params,
            const int param_count,
            const int global_items
        ) {
            (void)state_buf;
            const int gid = (int)get_global_id(0);
            if (gid >= global_items || param_count < 7) {
                return;
            }
            const int section_count = params[0];
            const int engine_mode = params[1];
            const int mask_len = params[2];
            const int aligned_mask_len = params[3];
            const int repl_len = params[4];
            const int assume_boundary_opaque = params[5];
            const int use_halo = params[6];

            const int sec_idx = gid >> 12;
            const int idx = gid & 4095;
            if (sec_idx >= section_count) {
                return;
            }

            __global const uchar* opaque_mask = in_buf;
            __global const uchar* hidden_mask = in_buf + aligned_mask_len;
            const size_t repl_off = (size_t)(aligned_mask_len * 2);
            __global const int* repl_ids = (__global const int*)(in_buf + repl_off);
            const size_t sec_off = repl_off + (size_t)repl_len * 4u;
            __global const int* sec_blocks = (__global const int*)(in_buf + sec_off) + ((size_t)sec_idx * 4096u);
            const size_t halo_base = sec_off + (size_t)section_count * 4096u * 4u;
            __global const uchar* sec_halo = use_halo
                ? (in_buf + halo_base + ((size_t)sec_idx * 1536u))
                : (__global const uchar*)0;
            __global int* out_blocks = (__global int*)out_buf + ((size_t)sec_idx * 4096u);

            const int block_id = sec_blocks[idx];
            int result_id = block_id;

            const int target = (engine_mode == 1)
                ? ((block_id >= 0 && block_id < mask_len) ? (int)(hidden_mask[block_id] != (uchar)0) : 0)
                : is_opaque_id(opaque_mask, mask_len, block_id);

            if (target) {
                const int x = idx & 15;
                const int z = (idx >> 4) & 15;
                const int y = (idx >> 8) & 15;
                const int occluded =
                    is_neighbor_opaque(sec_blocks, opaque_mask, mask_len, sec_halo, use_halo, assume_boundary_opaque, x - 1, y, z)
                    && is_neighbor_opaque(sec_blocks, opaque_mask, mask_len, sec_halo, use_halo, assume_boundary_opaque, x + 1, y, z)
                    && is_neighbor_opaque(sec_blocks, opaque_mask, mask_len, sec_halo, use_halo, assume_boundary_opaque, x, y - 1, z)
                    && is_neighbor_opaque(sec_blocks, opaque_mask, mask_len, sec_halo, use_halo, assume_boundary_opaque, x, y + 1, z)
                    && is_neighbor_opaque(sec_blocks, opaque_mask, mask_len, sec_halo, use_halo, assume_boundary_opaque, x, y, z - 1)
                    && is_neighbor_opaque(sec_blocks, opaque_mask, mask_len, sec_halo, use_halo, assume_boundary_opaque, x, y, z + 1);
                if (occluded && repl_len > 0) {
                    if (engine_mode == 1) {
                        result_id = repl_ids[0];
                    } else {
                        const int hash = (int)(((uint)idx * 0x9E3779B9u) ^ (uint)(x * 31 + y * 17 + z * 13));
                        int rem = hash % repl_len;
                        if (rem < 0) {
                            rem += repl_len;
                        }
                        result_id = repl_ids[rem];
                    }
                }
            }
            out_blocks[idx] = result_id;
        }
        """;

    private GpuAntiXrayCoordinator() {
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
            GpuAntiXrayCoordinator::executeCpu
        );
    }

    /**
     * Dispatches a batch of immutable section snapshots through {@link GoldLeafWorkloadArbiter}
     * ({@code P2_STEADY_STATE_IO_NET}) and {@link GoldLeafComputeServiceImpl}, spilling seamlessly
     * to CPU on sub-threshold batches, {@code P0}/{@code P1} preemption, or OpenCL faults ({@code S-004}).
     */
    public static BatchOutcome obfuscateBatch(
        final List<SectionInput> sections,
        final int engineMode,
        final boolean[] hiddenOreMask,
        final boolean[] opaqueMask,
        final int[] replacementIds,
        final boolean assumeBoundaryOpaque,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minBatchSections,
        final long nowNanos
    ) {
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(hiddenOreMask, "hiddenOreMask");
        Objects.requireNonNull(opaqueMask, "opaqueMask");
        Objects.requireNonNull(replacementIds, "replacementIds");
        Objects.requireNonNull(arbiter, "arbiter");
        if (sections.isEmpty()) {
            return new BatchOutcome(new int[0][], false, GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD);
        }
        if (replacementIds.length == 0) {
            throw new IllegalArgumentException("replacementIds must not be empty");
        }
        if (engineMode != 1 && engineMode != 2) {
            throw new IllegalArgumentException("Unsupported Anti-Xray engineMode: " + engineMode);
        }

        final int count = sections.size();
        final boolean useHalo = sections.stream().allMatch(s -> s.borderHalo1536() != null);
        final int maskLen = Math.max(hiddenOreMask.length, opaqueMask.length);
        final int alignedMaskLen = (maskLen + 3) & ~3;
        final int inputBytes = (alignedMaskLen * 2)
            + (replacementIds.length * Integer.BYTES)
            + (count * SECTION_VOXELS * Integer.BYTES)
            + (useHalo ? count * HALO_BYTES_PER_SECTION : 0);
        final int outputBytes = count * SECTION_VOXELS * Integer.BYTES;

        if (computeService == null
            || !computeService.isEnabled()
            || !computeService.isGpuAvailable()
            || count > MAX_SECTIONS_PER_BATCH
            || inputBytes > DEFAULT_MAX_INPUT_BYTES
            || outputBytes > DEFAULT_MAX_OUTPUT_BYTES) {
            return executeCpuFallback(
                sections, engineMode, hiddenOreMask, opaqueMask, replacementIds, assumeBoundaryOpaque, useHalo,
                GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED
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
            return executeCpuFallback(
                sections, engineMode, hiddenOreMask, opaqueMask, replacementIds, assumeBoundaryOpaque, useHalo,
                admission.spillReason()
            );
        }

        try (GoldLeafWorkloadArbiter.Lease ignoredLease = admission.lease();
             PinnedComputeBufferPool.Lease inLease = DIRECT_BUF_POOL.acquire(inputBytes);
             PinnedComputeBufferPool.Lease outLease = DIRECT_BUF_POOL.acquire(outputBytes)) {
            try {
                final ByteBuffer inBuf = inLease.buffer();
                final ByteBuffer outBuf = outLease.buffer();
                packInputBuffer(
                    inBuf, sections, hiddenOreMask, opaqueMask, alignedMaskLen, replacementIds, useHalo
                );
                final int[] params = new int[] {
                    count,
                    engineMode,
                    maskLen,
                    alignedMaskLen,
                    replacementIds.length,
                    assumeBoundaryOpaque ? 1 : 0,
                    useHalo ? 1 : 0
                };
                final ComputeService.ComputeKernelHandle handle = getOrOpenHandle(computeService);
                final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                    inBuf, inputBytes, outBuf, outputBytes, params, count * SECTION_VOXELS, 0, false
                );
                final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(handle, req);
                final int[][] decoded = unpackOutputBuffer(outBuf, count);
                final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                if (executedOnGpu) {
                    TOTAL_GPU_SECTIONS.addAndGet(count);
                    if (circuitBreaker != null) {
                        circuitBreaker.recordSuccess();
                    }
                    return new BatchOutcome(decoded, true, GoldLeafWorkloadArbiter.SpillReason.NONE);
                }
                TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(count);
                return new BatchOutcome(decoded, false, GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN);
            } catch (final Throwable gpuErr) {
                LOGGER.warn(
                    "[GoldLeaf-GpuAntiXray S-004] OpenCL Anti-Xray batch failed for {} sections; falling back to CPU",
                    count,
                    gpuErr
                );
                if (circuitBreaker != null) {
                    circuitBreaker.recordFailure(
                        gpuErr.getMessage() != null ? gpuErr.getMessage() : "gpu_antixray_err",
                        gpuErr
                    );
                }
                return executeCpuFallback(
                    sections, engineMode, hiddenOreMask, opaqueMask, replacementIds, assumeBoundaryOpaque, useHalo,
                    GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN
                );
            }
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

    private static void packInputBuffer(
        final ByteBuffer inBuf,
        final List<SectionInput> sections,
        final boolean[] hiddenOreMask,
        final boolean[] opaqueMask,
        final int alignedMaskLen,
        final int[] replacementIds,
        final boolean useHalo
    ) {
        inBuf.clear();
        for (int i = 0; i < alignedMaskLen; i++) {
            inBuf.put((i < opaqueMask.length && opaqueMask[i]) ? (byte) 1 : (byte) 0);
        }
        for (int i = 0; i < alignedMaskLen; i++) {
            inBuf.put((i < hiddenOreMask.length && hiddenOreMask[i]) ? (byte) 1 : (byte) 0);
        }
        final IntBuffer intView = inBuf.asIntBuffer();
        intView.put(replacementIds);
        for (final SectionInput sec : sections) {
            intView.put(sec.blockIds4096());
        }
        inBuf.position(inBuf.position() + (intView.position() << 2));
        if (useHalo) {
            for (final SectionInput sec : sections) {
                inBuf.put(Objects.requireNonNull(sec.borderHalo1536()));
            }
        }
        inBuf.flip();
    }

    private static int[][] unpackOutputBuffer(final ByteBuffer outBuf, final int count) {
        final IntBuffer intView = outBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        final int[][] result = new int[count][SECTION_VOXELS];
        for (int s = 0; s < count; s++) {
            intView.get(result[s], 0, SECTION_VOXELS);
        }
        return result;
    }

    private static BatchOutcome executeCpuFallback(
        final List<SectionInput> sections,
        final int engineMode,
        final boolean[] hiddenOreMask,
        final boolean[] opaqueMask,
        final int[] replacementIds,
        final boolean assumeBoundaryOpaque,
        final boolean useHalo,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final int count = sections.size();
        final int[][] out = new int[count][SECTION_VOXELS];
        for (int s = 0; s < count; s++) {
            final SectionInput sec = sections.get(s);
            if (!useHalo) {
                final long octreeMask = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(sec.blockIds4096(), 0);
                if (engineMode == 1) {
                    LcaAntiXrayFastPath.obfuscateEngineMode1(
                        sec.blockIds4096(), out[s], octreeMask, hiddenOreMask, opaqueMask,
                        replacementIds[0], assumeBoundaryOpaque
                    );
                } else {
                    LcaAntiXrayFastPath.obfuscateEngineMode2(
                        sec.blockIds4096(), out[s], octreeMask, opaqueMask,
                        replacementIds, assumeBoundaryOpaque
                    );
                }
            } else {
                obfuscateSingleCpuWithHalo(
                    sec.blockIds4096(), out[s], Objects.requireNonNull(sec.borderHalo1536()),
                    engineMode, hiddenOreMask, opaqueMask, replacementIds
                );
            }
        }
        TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(count);
        return new BatchOutcome(out, false, reason);
    }

    /**
     * Bit-exact CPU fallback for single section with 6-face border opacity halo.
     */
    public static void obfuscateSingleCpuWithHalo(
        final int[] src,
        final int[] dst,
        final byte[] halo1536,
        final int engineMode,
        final boolean[] hiddenOreMask,
        final boolean[] opaqueMask,
        final int[] replacementIds
    ) {
        System.arraycopy(src, 0, dst, 0, SECTION_VOXELS);
        final int replLen = replacementIds.length;
        for (int idx = 0; idx < SECTION_VOXELS; idx++) {
            final int id = src[idx];
            final boolean target = (engineMode == 1)
                ? (id >= 0 && id < hiddenOreMask.length && hiddenOreMask[id])
                : (id >= 0 && id < opaqueMask.length && opaqueMask[id]);
            if (!target) {
                continue;
            }
            final int x = idx & 15;
            final int z = (idx >>> 4) & 15;
            final int y = (idx >>> 8) & 15;
            if (isNeighborOpaqueHalo(src, halo1536, opaqueMask, x - 1, y, z)
                && isNeighborOpaqueHalo(src, halo1536, opaqueMask, x + 1, y, z)
                && isNeighborOpaqueHalo(src, halo1536, opaqueMask, x, y - 1, z)
                && isNeighborOpaqueHalo(src, halo1536, opaqueMask, x, y + 1, z)
                && isNeighborOpaqueHalo(src, halo1536, opaqueMask, x, y, z - 1)
                && isNeighborOpaqueHalo(src, halo1536, opaqueMask, x, y, z + 1)) {
                if (engineMode == 1) {
                    dst[idx] = replacementIds[0];
                } else {
                    final int hash = (idx * 0x9E3779B9) ^ (x * 31 + y * 17 + z * 13);
                    dst[idx] = replacementIds[Math.floorMod(hash, replLen)];
                }
            }
        }
    }

    private static boolean isNeighborOpaqueHalo(
        final int[] src,
        final byte[] halo,
        final boolean[] opaqueMask,
        final int x,
        final int y,
        final int z
    ) {
        if (x < 0) return halo[(y << 4) + z] != 0;
        if (x >= 16) return halo[256 + (y << 4) + z] != 0;
        if (y < 0) return halo[512 + (z << 4) + x] != 0;
        if (y >= 16) return halo[768 + (z << 4) + x] != 0;
        if (z < 0) return halo[1024 + (y << 4) + x] != 0;
        if (z >= 16) return halo[1280 + (y << 4) + x] != 0;
        final int id = src[(y << 8) | (z << 4) | x];
        return id >= 0 && id < opaqueMask.length && opaqueMask[id];
    }

    /**
     * Bit-exact CPU kernel matching {@link #OPENCL_SOURCE} for {@link ComputeService}.
     */
    public static void executeCpu(
        final ByteBuffer input,
        final @Nullable ByteBuffer state,
        final ByteBuffer output,
        final int[] params,
        final int globalWork
    ) {
        if (params.length < 7) {
            throw new IllegalArgumentException("Expected 7 params, got " + params.length);
        }
        final int sectionCount = params[0];
        final int engineMode = params[1];
        final int maskLen = params[2];
        final int alignedMaskLen = params[3];
        final int replLen = params[4];
        final boolean assumeBoundaryOpaque = params[5] != 0;
        final boolean useHalo = params[6] != 0;

        final ByteBuffer inLe = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer outLe = output.duplicate().order(ByteOrder.LITTLE_ENDIAN);

        final boolean[] opaqueMask = new boolean[maskLen];
        final boolean[] hiddenMask = new boolean[maskLen];
        for (int i = 0; i < maskLen; i++) {
            opaqueMask[i] = inLe.get(i) != 0;
            hiddenMask[i] = inLe.get(alignedMaskLen + i) != 0;
        }
        final int replOff = alignedMaskLen * 2;
        final int[] replIds = new int[replLen];
        for (int i = 0; i < replLen; i++) {
            replIds[i] = inLe.getInt(replOff + (i << 2));
        }
        final int secOff = replOff + (replLen << 2);
        final int haloBase = secOff + sectionCount * SECTION_VOXELS * Integer.BYTES;
        final int maxSections = Math.min(sectionCount, (globalWork + SECTION_VOXELS - 1) >>> 12);

        final int[] src = new int[SECTION_VOXELS];
        final int[] dst = new int[SECTION_VOXELS];
        final byte[] halo = useHalo ? new byte[HALO_BYTES_PER_SECTION] : null;
        for (int s = 0; s < maxSections; s++) {
            final int sOff = secOff + s * SECTION_VOXELS * Integer.BYTES;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                src[i] = inLe.getInt(sOff + (i << 2));
            }
            if (useHalo) {
                final int hOff = haloBase + s * HALO_BYTES_PER_SECTION;
                for (int i = 0; i < HALO_BYTES_PER_SECTION; i++) {
                    halo[i] = inLe.get(hOff + i);
                }
                obfuscateSingleCpuWithHalo(src, dst, halo, engineMode, hiddenMask, opaqueMask, replIds);
            } else {
                final long octreeMask = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(src, 0);
                if (engineMode == 1) {
                    LcaAntiXrayFastPath.obfuscateEngineMode1(
                        src, dst, octreeMask, hiddenMask, opaqueMask, replIds[0], assumeBoundaryOpaque
                    );
                } else {
                    LcaAntiXrayFastPath.obfuscateEngineMode2(
                        src, dst, octreeMask, opaqueMask, replIds, assumeBoundaryOpaque
                    );
                }
            }
            final int oOff = s * SECTION_VOXELS * Integer.BYTES;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                outLe.putInt(oOff + (i << 2), dst[i]);
            }
        }
    }
}
