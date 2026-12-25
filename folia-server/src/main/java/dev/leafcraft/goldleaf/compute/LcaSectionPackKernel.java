package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.papermc.paper.compute.ComputeService;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Built-in audited steady-state `.lca` Delta-Roaring section packing kernel
 * ({@code goldleaf:lca_pack_sections}, {@code goldleaf-ADR-027} §3.1).
 *
 * <p>Reuses the zero-FP64 OpenCL 1.2 256-thread-per-section {@code CURVE_H3}/{@code CURVE_YZX}
 * selection and Delta-Roaring container encoder from {@code pack_sections_u8} across arbitrary
 * dirty autosave sections with {@code 2..16} local palette states. Each section occupies a
 * fixed {@code 4,096}-byte input slot (local palette ordinals {@code 0..15} in YZX order) and a
 * fixed {@code 4,096}-byte output slot ({@value #HEADER_BYTES}-byte header + validated `.lca`
 * Delta-Roaring payload). Uniform sections emit {@link #OUT_MODE_UNIFORM}; sections where
 * flat bitpacking is smaller or the device lacks 256-thread workgroups emit
 * {@link #OUT_MODE_FALLBACK} for transparent CPU fallback ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-005, goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class LcaSectionPackKernel {

    public static final String KERNEL_ID = "goldleaf:lca_pack_sections";
    public static final String KERNEL_NAME = "lca_pack_sections";
    public static final int SECTION_VOXELS = LcaBlockSection.SECTION_VOXELS;
    public static final int BLOCK_MODE_DELTA_ROARING = 1;
    public static final int BLOCK_MODE_DELTA_ROARING_FULL_MASK = 3;
    public static final int WORKGROUP_SIZE = 256;
    public static final int MAX_PALETTE_SIZE = 16;
    public static final int HEADER_BYTES = 32;
    public static final int MAX_DR_PAYLOAD_BYTES = 3960;
    public static final int MAX_SECTIONS_PER_MICRO_BATCH = 64;

    public static final int DEFAULT_MAX_INPUT_BYTES = MAX_SECTIONS_PER_MICRO_BATCH * SECTION_VOXELS;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = MAX_SECTIONS_PER_MICRO_BATCH * SECTION_VOXELS;
    public static final int DEFAULT_MAX_GLOBAL_WORK_ITEMS = MAX_SECTIONS_PER_MICRO_BATCH * WORKGROUP_SIZE;

    public static final int OUT_MODE_FALLBACK = 0;
    public static final int OUT_MODE_UNIFORM = 1;
    public static final int OUT_MODE_DELTA_ROARING = 3;

    private static final NativeOffHeapAllocator.SegmentPool DIRECT_BUF_POOL = new NativeOffHeapAllocator.SegmentPool(
        4096L,
        DEFAULT_MAX_INPUT_BYTES,
        8,
        8L * 1024L * 1024L,
        64L
    );

    /**
     * Zero-{@code byte[4096]} off-heap ordinal stream source (e.g., pinned {@code ActiveSlab}
     * slice + frozen 8-byte {@code OffHeapDirtyOverlay} under {@code QsbrReclaimer}) that writes
     * 4,096 YZX local palette ordinals ({@code 0..15}) straight into {@link #DIRECT_BUF_POOL}
     * ({@code goldleaf-ADR-045} ZCR-07, {@code S-002}).
     */
    public interface OffHeapOrdinalSource extends AutoCloseable {
        /**
         * Streams 4,096 local palette ordinals directly into {@code dst} starting at
         * {@code dstByteOffset} without allocating a heap {@code byte[4096]}.
         */
        void writeOrdinals4096To(MemorySegment dst, long dstByteOffset);

        /**
         * Streams 4,096 runtime block-state IDs directly into {@code dstRuntimeVoxels4096} for CPU
         * fallback without allocating a heap {@code byte[4096]}.
         */
        void writeRuntimeVoxels4096To(int[] dstRuntimeVoxels4096, int[] paletteRuntimeIds);

        /**
         * Idempotently releases any pinned off-heap slab or QSBR epoch leases ({@code S-002}).
         */
        @Override
        void close();
    }

    /**
     * Immutable per-section input snapshot: 4,096 local palette ordinals ({@code 0..15}) and their
     * corresponding runtime block state IDs ({@code paletteRuntimeIds.length in [2, 16]}).
     *
     * <p>Supports legacy heap {@code byte[4096]}, zero-{@code byte[4096]} hot 4-bit {@code long[256]},
     * and zero-{@code byte[4096]} pinned off-heap {@link OffHeapOrdinalSource} inputs
     * ({@code goldleaf-ADR-045} ZCR-07, {@code S-002}).</p>
     */
    public static final class SectionInput implements AutoCloseable {
        private final byte @Nullable [] localOrdinals4096;
        private final long @Nullable [] packed4BitLongs256;
        private final @Nullable OffHeapOrdinalSource offHeapSource;
        private final int[] paletteRuntimeIds;

        public SectionInput(final byte[] localOrdinals4096, final int[] paletteRuntimeIds) {
            Objects.requireNonNull(localOrdinals4096, "localOrdinals4096");
            Objects.requireNonNull(paletteRuntimeIds, "paletteRuntimeIds");
            if (localOrdinals4096.length != SECTION_VOXELS) {
                throw new IllegalArgumentException(
                    "localOrdinals4096.length (" + localOrdinals4096.length + ") != " + SECTION_VOXELS
                );
            }
            if (paletteRuntimeIds.length < 2 || paletteRuntimeIds.length > MAX_PALETTE_SIZE) {
                throw new IllegalArgumentException(
                    "paletteRuntimeIds.length must be in [2, 16], got " + paletteRuntimeIds.length
                );
            }
            this.localOrdinals4096 = localOrdinals4096;
            this.packed4BitLongs256 = null;
            this.offHeapSource = null;
            this.paletteRuntimeIds = paletteRuntimeIds;
        }

        private SectionInput(
            final long @Nullable [] packed4BitLongs256,
            final @Nullable OffHeapOrdinalSource offHeapSource,
            final int[] paletteRuntimeIds
        ) {
            Objects.requireNonNull(paletteRuntimeIds, "paletteRuntimeIds");
            if (paletteRuntimeIds.length < 2 || paletteRuntimeIds.length > MAX_PALETTE_SIZE) {
                throw new IllegalArgumentException(
                    "paletteRuntimeIds.length must be in [2, 16], got " + paletteRuntimeIds.length
                );
            }
            if (packed4BitLongs256 != null && packed4BitLongs256.length != 256) {
                throw new IllegalArgumentException(
                    "packed4BitLongs256.length (" + packed4BitLongs256.length + ") != 256"
                );
            }
            this.localOrdinals4096 = null;
            this.packed4BitLongs256 = packed4BitLongs256;
            this.offHeapSource = offHeapSource;
            this.paletteRuntimeIds = paletteRuntimeIds;
        }

        public static SectionInput fromOffHeapSource(
            final OffHeapOrdinalSource offHeapSource,
            final int[] paletteRuntimeIds
        ) {
            Objects.requireNonNull(offHeapSource, "offHeapSource");
            return new SectionInput(null, offHeapSource, paletteRuntimeIds);
        }

        public static SectionInput fromPacked4BitLongs(
            final long[] packed4BitLongs256,
            final int[] paletteRuntimeIds
        ) {
            Objects.requireNonNull(packed4BitLongs256, "packed4BitLongs256");
            return new SectionInput(packed4BitLongs256, null, paletteRuntimeIds);
        }

        public boolean isOffHeapBacked() {
            return this.offHeapSource != null;
        }

        public boolean hasHeapOrdinalArray() {
            return this.localOrdinals4096 != null;
        }

        public byte[] localOrdinals4096() {
            if (this.localOrdinals4096 != null) {
                return this.localOrdinals4096;
            }
            final byte[] copy = new byte[SECTION_VOXELS];
            writeToDirectSlot(MemorySegment.ofArray(copy), 0L);
            return copy;
        }

        public int[] paletteRuntimeIds() {
            return this.paletteRuntimeIds;
        }

        /**
         * Streams 4,096 YZX local ordinals ({@code 0..15}) directly into {@code dst} at
         * {@code dstByteOffset} with zero intermediate {@code byte[4096]} allocation.
         */
        public void writeToDirectSlot(final MemorySegment dst, final long dstByteOffset) {
            if (this.offHeapSource != null) {
                this.offHeapSource.writeOrdinals4096To(dst, dstByteOffset);
                return;
            }
            if (this.packed4BitLongs256 != null) {
                for (int w = 0; w < 256; w++) {
                    long word = this.packed4BitLongs256[w];
                    final long base = dstByteOffset + ((long) w << 4);
                    for (int k = 0; k < 16; k++) {
                        dst.set(ValueLayout.JAVA_BYTE, base + k, (byte) (word & 0x0FL));
                        word >>>= 4;
                    }
                }
                return;
            }
            MemorySegment.copy(
                this.localOrdinals4096,
                0,
                dst,
                ValueLayout.JAVA_BYTE,
                dstByteOffset,
                SECTION_VOXELS
            );
        }

        /**
         * Streams 4,096 runtime block-state IDs directly into {@code dstRuntimeVoxels4096} for CPU
         * fallback with zero intermediate {@code byte[4096]} allocation.
         */
        public void writeRuntimeVoxels4096To(final int[] dstRuntimeVoxels4096) {
            if (this.offHeapSource != null) {
                this.offHeapSource.writeRuntimeVoxels4096To(dstRuntimeVoxels4096, this.paletteRuntimeIds);
                return;
            }
            final int[] pal = this.paletteRuntimeIds;
            final int palLen = pal.length;
            if (this.packed4BitLongs256 != null) {
                for (int w = 0; w < 256; w++) {
                    long word = this.packed4BitLongs256[w];
                    final int base = w << 4;
                    for (int k = 0; k < 16; k++) {
                        final int o = (int) (word & 0x0FL);
                        dstRuntimeVoxels4096[base + k] = pal[o < palLen ? o : 0];
                        word >>>= 4;
                    }
                }
                return;
            }
            final byte[] ords = this.localOrdinals4096;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int o = Byte.toUnsignedInt(ords[i]);
                dstRuntimeVoxels4096[i] = pal[o < palLen ? o : 0];
            }
        }

        /**
         * Idempotently releases any off-heap slab or QSBR leases held by this input ({@code S-002}).
         * No-op for heap-backed inputs.
         */
        public void releaseOffHeap() {
            if (this.offHeapSource != null) {
                this.offHeapSource.close();
            }
        }

        @Override
        public void close() {
            this.releaseOffHeap();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof SectionInput other)) {
                return false;
            }
            if (!java.util.Arrays.equals(this.paletteRuntimeIds, other.paletteRuntimeIds)) {
                return false;
            }
            if (this.localOrdinals4096 != null && other.localOrdinals4096 != null) {
                return java.util.Arrays.equals(this.localOrdinals4096, other.localOrdinals4096);
            }
            if (this.packed4BitLongs256 != null && other.packed4BitLongs256 != null) {
                return java.util.Arrays.equals(this.packed4BitLongs256, other.packed4BitLongs256);
            }
            if (this.offHeapSource != null && this.offHeapSource == other.offHeapSource) {
                return true;
            }
            return java.util.Arrays.equals(this.localOrdinals4096(), other.localOrdinals4096());
        }

        @Override
        public int hashCode() {
            if (this.localOrdinals4096 != null) {
                return 31 * java.util.Arrays.hashCode(this.localOrdinals4096)
                    + java.util.Arrays.hashCode(this.paletteRuntimeIds);
            }
            return 31 * java.util.Arrays.hashCode(this.localOrdinals4096())
                + java.util.Arrays.hashCode(this.paletteRuntimeIds);
        }

        @Override
        public String toString() {
            return "SectionInput[offHeap=" + (this.offHeapSource != null)
                + ", packed4Bit=" + (this.packed4BitLongs256 != null)
                + ", paletteRuntimeIds=" + java.util.Arrays.toString(this.paletteRuntimeIds) + "]";
        }
    }

    /**
     * Decoded per-section result from GPU or CPU packing.
     *
     * @param outMode         {@link #OUT_MODE_DELTA_ROARING}, {@link #OUT_MODE_UNIFORM}, or {@link #OUT_MODE_FALLBACK}
     * @param lcaSection    validated {@link LcaBlockSection} when {@code outMode == OUT_MODE_DELTA_ROARING}
     * @param uniformStateId  runtime block state ID when {@code outMode == OUT_MODE_UNIFORM}, else {@code -1}
     */
    public record DecodedSection(
        int outMode,
        @Nullable LcaBlockSection lcaSection,
        int uniformStateId
    ) {
    }

    /**
     * Zero-copy header descriptor parsed directly from a GPU/CPU {@code outputBuffer} slot
     * ({@code goldleaf-ADR-031} §2.1). Allows copying the validated payload direct-to-direct into
     * {@code GoldLeafActivePinnedArena.ActiveSlab} without allocating a Java heap {@code byte[]}.
     */
    public record DirectSlotHeader(
        int outMode,
        int payloadOffsetInOutBuf,
        int payloadLength,
        int curveId,
        int blockMode,
        long octreeMask64,
        int[] paletteRuntimeIds,
        int uniformStateId
    ) {
        private static final int[] EMPTY_PALETTE = new int[0];

        public static DirectSlotHeader fallback() {
            return new DirectSlotHeader(OUT_MODE_FALLBACK, 0, 0, 0, 0, 0L, EMPTY_PALETTE, -1);
        }

        public static DirectSlotHeader uniform(final int stateId) {
            return new DirectSlotHeader(OUT_MODE_UNIFORM, 0, 0, 0, 0, 0L, EMPTY_PALETTE, stateId);
        }

        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof DirectSlotHeader other
                && this.outMode == other.outMode
                && this.payloadOffsetInOutBuf == other.payloadOffsetInOutBuf
                && this.payloadLength == other.payloadLength
                && this.curveId == other.curveId
                && this.blockMode == other.blockMode
                && this.octreeMask64 == other.octreeMask64
                && java.util.Arrays.equals(this.paletteRuntimeIds, other.paletteRuntimeIds)
                && this.uniformStateId == other.uniformStateId);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.outMode,
                this.payloadOffsetInOutBuf,
                this.payloadLength,
                this.curveId,
                this.blockMode,
                this.octreeMask64,
                this.uniformStateId
            );
            return 31 * result + java.util.Arrays.hashCode(this.paletteRuntimeIds);
        }

        @Override
        public String toString() {
            return "DirectSlotHeader[outMode=" + this.outMode
                + ", payloadOffsetInOutBuf=" + this.payloadOffsetInOutBuf
                + ", payloadLength=" + this.payloadLength
                + ", curveId=" + this.curveId
                + ", blockMode=" + this.blockMode
                + ", octreeMask64=" + this.octreeMask64
                + ", paletteRuntimeIds=" + java.util.Arrays.toString(this.paletteRuntimeIds)
                + ", uniformStateId=" + this.uniformStateId + "]";
        }
    }

    /**
     * Parses and validates the {@value #HEADER_BYTES}-byte header of {@code sectionIndex} in
     * {@code outputBuffer} without copying payload bytes onto the Java heap.
     */
    public static DirectSlotHeader readSlotHeader(
        final ByteBuffer outputBuffer,
        final int sectionIndex,
        final int[] inputPaletteRuntimeIds
    ) {
        Objects.requireNonNull(outputBuffer, "outputBuffer");
        Objects.requireNonNull(inputPaletteRuntimeIds, "inputPaletteRuntimeIds");
        final int base = sectionIndex * SECTION_VOXELS;
        final ByteBuffer le = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final int outMode = Byte.toUnsignedInt(le.get(base + 5));
        if (outMode == OUT_MODE_UNIFORM) {
            final int onlyOrd = Byte.toUnsignedInt(le.get(base + 16));
            if (onlyOrd < inputPaletteRuntimeIds.length) {
                return DirectSlotHeader.uniform(inputPaletteRuntimeIds[onlyOrd]);
            }
            return DirectSlotHeader.fallback();
        }
        if (outMode != OUT_MODE_DELTA_ROARING) {
            return DirectSlotHeader.fallback();
        }
        final int drLen = Short.toUnsignedInt(le.getShort(base));
        final int palLen = Byte.toUnsignedInt(le.get(base + 2));
        final int lcaBlockMode = Byte.toUnsignedInt(le.get(base + 3));
        final int curveId = Byte.toUnsignedInt(le.get(base + 4));
        if (drLen <= 0 || drLen > MAX_DR_PAYLOAD_BYTES || palLen < 2 || palLen > inputPaletteRuntimeIds.length) {
            return DirectSlotHeader.fallback();
        }
        if (lcaBlockMode != BLOCK_MODE_DELTA_ROARING && lcaBlockMode != BLOCK_MODE_DELTA_ROARING_FULL_MASK) {
            return DirectSlotHeader.fallback();
        }
        final long octreeMask64 = le.getLong(base + 8);
        final int[] sortedRuntimeIds = new int[palLen];
        for (int k = 0; k < palLen; k++) {
            final int origOrd = Byte.toUnsignedInt(le.get(base + 16 + k));
            if (origOrd >= inputPaletteRuntimeIds.length) {
                return DirectSlotHeader.fallback();
            }
            sortedRuntimeIds[k] = inputPaletteRuntimeIds[origOrd];
        }
        return new DirectSlotHeader(
            OUT_MODE_DELTA_ROARING,
            base + HEADER_BYTES,
            drLen,
            curveId,
            lcaBlockMode,
            octreeMask64,
            sortedRuntimeIds,
            -1
        );
    }

    /**
     * Packed direct-buffer micro-batch ready to submit to {@link ComputeService.ComputeKernelHandle}.
     */
    public record PackedBatch(
        int sectionCount,
        ByteBuffer inputBuffer,
        int inputBytes,
        ByteBuffer outputBuffer,
        int outputBytes,
        int[] params,
        int globalWorkItems
    ) {
        public ComputeService.DispatchRequest toDispatchRequest() {
            return new ComputeService.DispatchRequest(
                this.inputBuffer,
                this.inputBytes,
                this.outputBuffer,
                this.outputBytes,
                this.params,
                this.globalWorkItems,
                WORKGROUP_SIZE,
                false
            );
        }

        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof PackedBatch other
                && this.sectionCount == other.sectionCount
                && Objects.equals(this.inputBuffer, other.inputBuffer)
                && this.inputBytes == other.inputBytes
                && Objects.equals(this.outputBuffer, other.outputBuffer)
                && this.outputBytes == other.outputBytes
                && java.util.Arrays.equals(this.params, other.params)
                && this.globalWorkItems == other.globalWorkItems);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.sectionCount,
                this.inputBuffer,
                this.inputBytes,
                this.outputBuffer,
                this.outputBytes,
                this.globalWorkItems
            );
            return 31 * result + java.util.Arrays.hashCode(this.params);
        }

        @Override
        public String toString() {
            return "PackedBatch[sectionCount=" + this.sectionCount
                + ", inputBuffer=" + this.inputBuffer
                + ", inputBytes=" + this.inputBytes
                + ", outputBuffer=" + this.outputBuffer
                + ", outputBytes=" + this.outputBytes
                + ", params=" + java.util.Arrays.toString(this.params)
                + ", globalWorkItems=" + this.globalWorkItems + "]";
        }
    }

    /**
     * Zero-FP64 OpenCL 1.2 section packing kernel matching {@link LcaBlockSection} Mode A
     * Delta-Roaring layout and {@code GpuVanillaSurfaceCompiler#pack_sections_u8}.
     */
    public static final String OPENCL_SOURCE = """
        #pragma OPENCL FP_CONTRACT OFF

        __constant uchar GOLDLEAF_H2_4X4[16] = {0,1,14,15, 3,2,13,12, 4,7,8,11, 5,6,9,10};
        __constant uchar GOLDLEAF_H2_4X4_INV[16] = {0,1,5,4, 8,12,13,9, 10,14,15,11, 7,6,2,3};

        static inline uint dr_bgap_len(const uint v) { return (v < 240u) ? 1u : 2u; }
        static inline uint dr_vint_len(const uint v) { return (v < 128u) ? 1u : 2u; }

        static inline uint dr_write_bgap(__global uchar* dst, uint pos, const uint v) {
            if (v < 240u) {
                dst[pos++] = (uchar)v;
            } else {
                dst[pos++] = (uchar)(0xF0u | ((v >> 8) & 0x0Fu));
                dst[pos++] = (uchar)(v & 0xFFu);
            }
            return pos;
        }

        static inline uint dr_write_vint(__global uchar* dst, uint pos, uint v) {
            while (v >= 0x80u) {
                dst[pos++] = (uchar)((v & 0x7Fu) | 0x80u);
                v >>= 7;
            }
            dst[pos++] = (uchar)v;
            return pos;
        }

        __kernel void lca_pack_sections(
            __global const uchar* restrict in_buf,
            __global uchar* restrict state_buf,
            __global uchar* restrict out_buf,
            __constant const int* restrict params,
            const int param_count,
            const int global_items
        ) {
            (void)state_buf;
            (void)global_items;
            if (param_count < 1) return;
            const int section_count = params[0];
            const int sec_gid = (int)get_group_id(0);
            const int tid = (int)get_local_id(0);
            if (sec_gid >= section_count) return;
            const int sec_base = sec_gid * 4096;
            if (get_local_size(0) != 256u) {
                if (tid == 0) {
                    out_buf[sec_base + 0] = (uchar)0;
                    out_buf[sec_base + 1] = (uchar)0;
                    out_buf[sec_base + 5] = (uchar)0;
                }
                return;
            }

            __local uint sec_used_mask[256];
            __local ulong sec_octree_mask[256];
            __local uchar sec_lid[4096];
            __local uchar pal_codes[16];
            __local uint pal_freq[16];
            __local uchar code_to_lid[16];
            __local uint slab_base_yzx[4];
            __local uchar octant_list[64];
            __local uint coh_xyz[3];
            __local ulong w_bits[64];
            __local uint dr_meta[4];

            const int loc_row_base = tid << 4;
            const int row_base = sec_base + loc_row_base;
            uint l_mask = 0u;
            for (uint px = 0u; px < 16u; px++) {
                const uint c = ((uint)in_buf[row_base + (int)px]) & 15u;
                sec_lid[loc_row_base + (int)px] = (uchar)c;
                l_mask |= (1u << c);
            }
            sec_used_mask[tid] = l_mask;
            barrier(CLK_LOCAL_MEM_FENCE);

            for (int stride = 128; stride > 0; stride >>= 1) {
                if (tid < stride) {
                    sec_used_mask[tid] |= sec_used_mask[tid + stride];
                }
                barrier(CLK_LOCAL_MEM_FENCE);
            }

            const uint used_mask = sec_used_mask[0];
            const uint pal_len = (uint)popcount(used_mask);
            if (pal_len <= 1u) {
                if (tid == 0) {
                    const uint only_code = (used_mask != 0u) ? (31u - (uint)clz(used_mask & (0u - used_mask))) : 0u;
                    ((__global ushort*)(out_buf + sec_base))[0] = (ushort)0;
                    out_buf[sec_base + 2] = (uchar)1;
                    out_buf[sec_base + 3] = (uchar)0;
                    out_buf[sec_base + 4] = (uchar)0;
                    out_buf[sec_base + 5] = (uchar)1;
                    out_buf[sec_base + 6] = (uchar)0;
                    out_buf[sec_base + 7] = (uchar)0;
                    ((__global ulong*)(out_buf + sec_base + 8))[0] = 0UL;
                    out_buf[sec_base + 16] = (uchar)only_code;
                }
                return;
            }

            const uint flat_bits = (pal_len <= 2u) ? 1u : (pal_len <= 4u) ? 2u : (pal_len <= 8u) ? 3u : 4u;
            const uint flat_byte_count = (4096u * flat_bits) >> 3;

            if (tid == 0) {
                uint rem = used_mask;
                uint k = 0u;
                while (rem != 0u && k < 16u) {
                    const uint code = 31u - (uint)clz(rem & (0u - rem));
                    rem &= (rem - 1u);
                    pal_codes[k] = (uchar)code;
                    pal_freq[k] = 0u;
                    code_to_lid[code] = (uchar)k;
                    k++;
                }
            }
            barrier(CLK_LOCAL_MEM_FENCE);

            uint prev_lid = 255u;
            uint run_cnt = 0u;
            for (uint px = 0u; px < 16u; px++) {
                const uint pc = (uint)sec_lid[loc_row_base + (int)px];
                const uint lid = (uint)code_to_lid[pc];
                if (lid == prev_lid) {
                    run_cnt++;
                } else {
                    if (run_cnt > 0u) atomic_add(&pal_freq[prev_lid], run_cnt);
                    prev_lid = lid;
                    run_cnt = 1u;
                }
            }
            if (run_cnt > 0u) atomic_add(&pal_freq[prev_lid], run_cnt);
            barrier(CLK_LOCAL_MEM_FENCE);

            if (tid == 0) {
                for (uint i = 1u; i < pal_len; i++) {
                    const uchar kc = pal_codes[i];
                    const uint kf = pal_freq[i];
                    int j = (int)i - 1;
                    while (j >= 0 && (pal_freq[j] < kf || (pal_freq[j] == kf && pal_codes[j] > kc))) {
                        pal_codes[j + 1] = pal_codes[j];
                        pal_freq[j + 1] = pal_freq[j];
                        j--;
                    }
                    pal_codes[j + 1] = kc;
                    pal_freq[j + 1] = kf;
                }
                for (uint i = 0u; i < pal_len; i++) {
                    code_to_lid[pal_codes[i]] = (uchar)i;
                }
            }
            barrier(CLK_LOCAL_MEM_FENCE);

            const uint row_ly = (uint)(tid >> 4);
            const uint row_lz = (uint)(tid & 15);
            const uint oct_yz = ((row_ly >> 2) << 4);
            const uint oct_z4 = ((row_lz >> 2) << 2);
            ulong l_octree = 0UL;
            for (uint px = 0u; px < 16u; px++) {
                const uint pc = (uint)sec_lid[loc_row_base + (int)px];
                const uchar lid = code_to_lid[pc];
                sec_lid[loc_row_base + (int)px] = lid;
                if (lid != (uchar)0) {
                    const uint oct6 = oct_yz | (uint)GOLDLEAF_H2_4X4[oct_z4 | (px >> 2)];
                    l_octree |= (1UL << oct6);
                }
            }
            sec_octree_mask[tid] = l_octree;
            barrier(CLK_LOCAL_MEM_FENCE);

            for (int stride = 128; stride > 0; stride >>= 1) {
                if (tid < stride) {
                    sec_octree_mask[tid] |= sec_octree_mask[tid + stride];
                }
                barrier(CLK_LOCAL_MEM_FENCE);
            }
            const ulong octree_mask = sec_octree_mask[0];

            if (tid < 3) coh_xyz[tid] = 0u;
            barrier(CLK_LOCAL_MEM_FENCE);

            if ((row_ly & 1u) == 0u && (row_lz & 1u) == 0u) {
                uint lx_same = 0u, ly_same = 0u, lz_same = 0u;
                for (uint px = 0u; px < 16u; px += 2u) {
                    const uint idx = (uint)loc_row_base + px;
                    const uchar cur = sec_lid[idx];
                    if (cur == (uchar)0) continue;
                    if (cur == sec_lid[idx + 1u]) lx_same++;
                    if (cur == sec_lid[idx + 16u]) lz_same++;
                    if (cur == sec_lid[idx + 256u]) ly_same++;
                }
                if (lx_same > 0u) atomic_add(&coh_xyz[0], lx_same);
                if (ly_same > 0u) atomic_add(&coh_xyz[1], ly_same);
                if (lz_same > 0u) atomic_add(&coh_xyz[2], lz_same);
            }
            barrier(CLK_LOCAL_MEM_FENCE);

            if (tid == 0) {
                const uint oct_cnt = (octree_mask == 0UL) ? 64u : (uint)popcount(octree_mask);
                const uint use_h3 = (oct_cnt <= 32u || !(coh_xyz[0] > coh_xyz[2] + 16u && coh_xyz[0] >= coh_xyz[1])) ? 1u : 0u;
                if (use_h3 != 0u) {
                    if (octree_mask == 0xFFFFFFFFFFFFFFFFUL || octree_mask == 0UL) {
                        for (uint o = 0u; o < 64u; o++) octant_list[o] = (uchar)o;
                        dr_meta[0] = 64u;
                    } else {
                        ulong m = octree_mask;
                        uint cnt = 0u;
                        while (m != 0UL) {
                            const uint bit = 63u - (uint)clz(m & (0UL - m));
                            m &= (m - 1UL);
                            octant_list[cnt++] = (uchar)bit;
                        }
                        dr_meta[0] = cnt;
                    }
                } else {
                    uint active_slabs = 0u;
                    for (uint octY = 0u; octY < 4u; octY++) {
                        if (octree_mask == 0xFFFFFFFFFFFFFFFFUL || octree_mask == 0UL || (((octree_mask >> (octY << 4)) & 0xFFFFUL) != 0UL)) {
                            slab_base_yzx[active_slabs++] = octY << 10;
                        }
                    }
                    dr_meta[0] = active_slabs << 4;
                }
                dr_meta[1] = 0u;
                dr_meta[2] = 0u;
                dr_meta[3] = use_h3;
            }
            barrier(CLK_LOCAL_MEM_FENCE);

            const uint total_words = dr_meta[0];
            const uint curve_id = dr_meta[3];
            const uint full_bitmap_bytes = total_words << 3;
            const uint dr_max_bytes = (flat_byte_count < 3960u) ? flat_byte_count : 3960u;
            __global uchar* dr_dst = out_buf + sec_base + 32;

            for (uint p = 1u; p < pal_len; p++) {
                if ((uint)tid < total_words) {
                    ulong bits = 0UL;
                    if (curve_id == 1u) {
                        const uint oct6 = (uint)octant_list[tid];
                        const uint base_y = (oct6 >> 4) << 2;
                        const uint octXZ = (uint)GOLDLEAF_H2_4X4_INV[oct6 & 15u];
                        const uint base_z = (octXZ >> 2) << 2;
                        const uint base_x = (octXZ & 3u) << 2;
                        for (uint ly = 0u; ly < 4u; ly++) {
                            const uint y_off = (base_y + ly) << 8;
                            const uint bit_y = ly << 4;
                            for (uint h = 0u; h < 16u; h++) {
                                const uint lxz = (uint)GOLDLEAF_H2_4X4_INV[h];
                                const uint yzx = y_off | ((base_z + (lxz >> 2)) << 4) | (base_x + (lxz & 3u));
                                if (sec_lid[yzx] == (uchar)p) bits |= (1UL << (bit_y | h));
                            }
                        }
                    } else {
                        const uint s_idx = (uint)tid >> 4;
                        const uint yzx_base = slab_base_yzx[s_idx] + (((uint)tid & 15u) << 6);
                        for (uint b = 0u; b < 64u; b++) {
                            if (sec_lid[yzx_base + b] == (uchar)p) bits |= (1UL << b);
                        }
                    }
                    w_bits[tid] = bits;
                }
                barrier(CLK_LOCAL_MEM_FENCE);

                if (tid == 0 && dr_meta[2] == 0u) {
                    ulong wmask = 0UL;
                    uint total_cnt = 0u;
                    uint r_count = 0u;
                    uint r0_start = 0u, r0_lm1 = 0u, r1_gap = 0u, r1_lm1 = 0u;
                    uint size44 = 2u, size53 = 2u, size62 = 2u, size71 = 2u, sizeArr = 2u;
                    int in_run = 0;
                    uint cur_start = 0u, cur_len = 0u, prev_cursor = 0u;
                    for (uint w = 0u; w < total_words; w++) {
                        const ulong wb = w_bits[w];
                        if (wb != 0UL) {
                            wmask |= (1UL << w);
                            total_cnt += (uint)popcount(wb);
                        }
                        if (wb == 0UL) {
                            if (in_run) {
                                const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);
                                const uint lm1 = cur_len - 1u;
                                if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }
                                else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }
                                size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);
                                size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);
                                size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);
                                size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);
                                sizeArr += dr_bgap_len(adjGap);
                                prev_cursor = cur_start + cur_len;
                                r_count++;
                                in_run = 0;
                            }
                            continue;
                        }
                        if (wb == 0xFFFFFFFFFFFFFFFFUL) {
                            if (in_run) { cur_len += 64u; }
                            else { in_run = 1; cur_start = w << 6; cur_len = 64u; }
                            continue;
                        }
                        uint bit = 0u;
                        while (bit < 64u) {
                            ulong rem = wb >> bit;
                            if (rem == 0UL) {
                                if (in_run) {
                                    const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);
                                    const uint lm1 = cur_len - 1u;
                                    if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }
                                    else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }
                                    size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);
                                    size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);
                                    size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);
                                    size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);
                                    sizeArr += dr_bgap_len(adjGap);
                                    prev_cursor = cur_start + cur_len;
                                    r_count++;
                                    in_run = 0;
                                }
                                break;
                            }
                            const uint tz = 63u - (uint)clz(rem & (0UL - rem));
                            if (tz > 0u) {
                                if (in_run) {
                                    const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);
                                    const uint lm1 = cur_len - 1u;
                                    if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }
                                    else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }
                                    size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);
                                    size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);
                                    size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);
                                    size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);
                                    sizeArr += dr_bgap_len(adjGap);
                                    prev_cursor = cur_start + cur_len;
                                    r_count++;
                                    in_run = 0;
                                }
                                bit += tz;
                                rem = wb >> bit;
                            }
                            const ulong inv = ~rem;
                            uint ones = (inv == 0UL) ? (64u - bit) : (63u - (uint)clz(inv & (0UL - inv)));
                            if (ones > 64u - bit) ones = 64u - bit;
                            if (in_run) { cur_len += ones; }
                            else { in_run = 1; cur_start = (w << 6) + bit; cur_len = ones; }
                            bit += ones;
                            if (bit < 64u) {
                                const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);
                                const uint lm1 = cur_len - 1u;
                                if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }
                                else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }
                                size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);
                                size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);
                                size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);
                                size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);
                                sizeArr += dr_bgap_len(adjGap);
                                prev_cursor = cur_start + cur_len;
                                r_count++;
                                in_run = 0;
                            }
                        }
                    }
                    if (in_run) {
                        const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);
                        const uint lm1 = cur_len - 1u;
                        if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }
                        else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }
                        size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);
                        size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);
                        size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);
                        size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);
                        sizeArr += dr_bgap_len(adjGap);
                        r_count++;
                    }
                    uint dpos = dr_meta[1];
                    if (total_cnt == 0u || r_count == 0u) {
                        dr_meta[2] = 1u;
                    } else if (r_count == 1u) {
                        if (total_cnt == 1u) {
                            if (dpos + 2u > dr_max_bytes) { dr_meta[2] = 1u; }
                            else {
                                const uint w16 = (r0_start & 0x0FFFu);
                                dr_dst[dpos++] = (uchar)(w16 >> 8);
                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                            }
                        } else if (total_cnt <= 257u) {
                            if (dpos + 3u > dr_max_bytes) { dr_meta[2] = 1u; }
                            else {
                                const uint w16 = 0x1000u | (r0_start & 0x0FFFu);
                                dr_dst[dpos++] = (uchar)(w16 >> 8);
                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                                dr_dst[dpos++] = (uchar)(total_cnt - 2u);
                            }
                        } else {
                            if (dpos + 4u > dr_max_bytes) { dr_meta[2] = 1u; }
                            else {
                                const uint w16 = 0x2000u | (r0_start & 0x0FFFu);
                                const uint lm2 = total_cnt - 2u;
                                dr_dst[dpos++] = (uchar)(w16 >> 8);
                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                                dr_dst[dpos++] = (uchar)(lm2 >> 8);
                                dr_dst[dpos++] = (uchar)(lm2 & 0xFFu);
                            }
                        }
                    } else if (r_count == 2u && r0_lm1 <= 15u && r1_lm1 <= 15u) {
                        const uint need = 3u + dr_bgap_len(r1_gap);
                        if (dpos + need > dr_max_bytes) { dr_meta[2] = 1u; }
                        else {
                            const uint w16 = 0x3000u | (r0_start & 0x0FFFu);
                            dr_dst[dpos++] = (uchar)(w16 >> 8);
                            dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                            dr_dst[dpos++] = (uchar)((r0_lm1 << 4) | r1_lm1);
                            dpos = dr_write_bgap(dr_dst, dpos, r1_gap);
                        }
                    } else {
                        const uint effSizeArr = (total_cnt == r_count) ? sizeArr : 0x7FFFFFFFu;
                        const uint bestRunBytes = min(min(size44, size53), min(size62, size71));
                        const uint bestBytes = min(effSizeArr, bestRunBytes);
                        const uint nz_words = (uint)popcount(wmask);
                        const uint masked_bytes = 8u + (nz_words << 3);
                        const uint minBitmapTotal = 2u + min(full_bitmap_bytes, masked_bytes);
                        if (minBitmapTotal <= bestBytes + 12u || bestBytes > 2u + full_bitmap_bytes || r_count > 0x0FFFu) {
                            if (masked_bytes < full_bitmap_bytes && nz_words >= 1u && nz_words <= 64u) {
                                if (dpos + 2u + masked_bytes > dr_max_bytes) { dr_meta[2] = 1u; }
                                else {
                                    const uint w16 = (3u << 14) | nz_words;
                                    dr_dst[dpos++] = (uchar)(w16 >> 8);
                                    dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                                    dr_dst[dpos++] = (uchar)(wmask >> 56);
                                    dr_dst[dpos++] = (uchar)(wmask >> 48);
                                    dr_dst[dpos++] = (uchar)(wmask >> 40);
                                    dr_dst[dpos++] = (uchar)(wmask >> 32);
                                    dr_dst[dpos++] = (uchar)(wmask >> 24);
                                    dr_dst[dpos++] = (uchar)(wmask >> 16);
                                    dr_dst[dpos++] = (uchar)(wmask >> 8);
                                    dr_dst[dpos++] = (uchar)(wmask);
                                    ulong rm = wmask;
                                    while (rm != 0UL) {
                                        const uint wi = 63u - (uint)clz(rm & (0UL - rm));
                                        rm &= (rm - 1UL);
                                        const ulong v = w_bits[wi];
                                        dr_dst[dpos++] = (uchar)(v >> 56);
                                        dr_dst[dpos++] = (uchar)(v >> 48);
                                        dr_dst[dpos++] = (uchar)(v >> 40);
                                        dr_dst[dpos++] = (uchar)(v >> 32);
                                        dr_dst[dpos++] = (uchar)(v >> 24);
                                        dr_dst[dpos++] = (uchar)(v >> 16);
                                        dr_dst[dpos++] = (uchar)(v >> 8);
                                        dr_dst[dpos++] = (uchar)(v);
                                    }
                                }
                            } else {
                                if (dpos + 2u + full_bitmap_bytes > dr_max_bytes) { dr_meta[2] = 1u; }
                                else {
                                    const uint hdr_cnt = (full_bitmap_bytes == 512u) ? 512u : (0x1000u | full_bitmap_bytes);
                                    const uint w16 = (3u << 14) | hdr_cnt;
                                    dr_dst[dpos++] = (uchar)(w16 >> 8);
                                    dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                                    for (uint wi = 0u; wi < total_words; wi++) {
                                        const ulong v = w_bits[wi];
                                        dr_dst[dpos++] = (uchar)(v >> 56);
                                        dr_dst[dpos++] = (uchar)(v >> 48);
                                        dr_dst[dpos++] = (uchar)(v >> 40);
                                        dr_dst[dpos++] = (uchar)(v >> 32);
                                        dr_dst[dpos++] = (uchar)(v >> 24);
                                        dr_dst[dpos++] = (uchar)(v >> 16);
                                        dr_dst[dpos++] = (uchar)(v >> 8);
                                        dr_dst[dpos++] = (uchar)(v);
                                    }
                                }
                            }
                        } else if (dpos + bestBytes > dr_max_bytes) {
                            dr_meta[2] = 1u;
                        } else {
                            const int emitArr = (effSizeArr <= bestRunBytes) ? 1 : 0;
                            uint subMode = 0u;
                            if (emitArr == 0) {
                                if (size44 == bestRunBytes) subMode = 0u;
                                else if (size53 == bestRunBytes) subMode = 1u;
                                else if (size62 == bestRunBytes) subMode = 2u;
                                else subMode = 3u;
                                const uint w16 = (1u << 14) | (subMode << 12) | (r_count & 0x0FFFu);
                                dr_dst[dpos++] = (uchar)(w16 >> 8);
                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                            } else {
                                const uint w16 = (2u << 14) | (r_count & 0x3FFFu);
                                dr_dst[dpos++] = (uchar)(w16 >> 8);
                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);
                            }
                            const uint lBits = 4u - subMode;
                            const uint gMax = (1u << (4u + subMode)) - 1u;
                            const uint lMax = (1u << lBits) - 1u;
                            int e_in = 0;
                            uint e_start = 0u, e_len = 0u, e_prev = 0u, e_idx = 0u;
                            for (uint w = 0u; w < total_words; w++) {
                                const ulong wb = w_bits[w];
                                if (wb == 0UL) {
                                    if (e_in) {
                                        const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);
                                        if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }
                                        else {
                                            const uint lm1 = e_len - 1u;
                                            const uint gv = min(gMax, adjGap);
                                            const uint lv = min(lMax, lm1);
                                            dr_dst[dpos++] = (uchar)((gv << lBits) | lv);
                                            if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);
                                            if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);
                                        }
                                        e_prev = e_start + e_len; e_idx++; e_in = 0;
                                    }
                                    continue;
                                }
                                if (wb == 0xFFFFFFFFFFFFFFFFUL) {
                                    if (e_in) { e_len += 64u; }
                                    else { e_in = 1; e_start = w << 6; e_len = 64u; }
                                    continue;
                                }
                                uint bit = 0u;
                                while (bit < 64u) {
                                    ulong rem = wb >> bit;
                                    if (rem == 0UL) {
                                        if (e_in) {
                                            const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);
                                            if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }
                                            else {
                                                const uint lm1 = e_len - 1u;
                                                const uint gv = min(gMax, adjGap);
                                                const uint lv = min(lMax, lm1);
                                                dr_dst[dpos++] = (uchar)((gv << lBits) | lv);
                                                if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);
                                                if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);
                                            }
                                            e_prev = e_start + e_len; e_idx++; e_in = 0;
                                        }
                                        break;
                                    }
                                    const uint tz = 63u - (uint)clz(rem & (0UL - rem));
                                    if (tz > 0u) {
                                        if (e_in) {
                                            const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);
                                            if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }
                                            else {
                                                const uint lm1 = e_len - 1u;
                                                const uint gv = min(gMax, adjGap);
                                                const uint lv = min(lMax, lm1);
                                                dr_dst[dpos++] = (uchar)((gv << lBits) | lv);
                                                if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);
                                                if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);
                                            }
                                            e_prev = e_start + e_len; e_idx++; e_in = 0;
                                        }
                                        bit += tz;
                                        rem = wb >> bit;
                                    }
                                    const ulong inv = ~rem;
                                    uint ones = (inv == 0UL) ? (64u - bit) : (63u - (uint)clz(inv & (0UL - inv)));
                                    if (ones > 64u - bit) ones = 64u - bit;
                                    if (e_in) { e_len += ones; }
                                    else { e_in = 1; e_start = (w << 6) + bit; e_len = ones; }
                                    bit += ones;
                                    if (bit < 64u) {
                                        const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);
                                        if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }
                                        else {
                                            const uint lm1 = e_len - 1u;
                                            const uint gv = min(gMax, adjGap);
                                            const uint lv = min(lMax, lm1);
                                            dr_dst[dpos++] = (uchar)((gv << lBits) | lv);
                                            if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);
                                            if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);
                                        }
                                        e_prev = e_start + e_len; e_idx++; e_in = 0;
                                    }
                                }
                            }
                            if (e_in) {
                                const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);
                                if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }
                                else {
                                    const uint lm1 = e_len - 1u;
                                    const uint gv = min(gMax, adjGap);
                                    const uint lv = min(lMax, lm1);
                                    dr_dst[dpos++] = (uchar)((gv << lBits) | lv);
                                    if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);
                                    if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);
                                }
                            }
                        }
                    }
                    dr_meta[1] = dpos;
                }
                barrier(CLK_LOCAL_MEM_FENCE);
            }

            if (tid == 0) {
                if (dr_meta[2] == 0u && dr_meta[1] > 0u) {
                    ((__global ushort*)(out_buf + sec_base))[0] = (ushort)dr_meta[1];
                    out_buf[sec_base + 2] = (uchar)pal_len;
                    out_buf[sec_base + 3] = (uchar)(octree_mask == 0xFFFFFFFFFFFFFFFFUL ? 3u : 1u);
                    out_buf[sec_base + 4] = (uchar)curve_id;
                    out_buf[sec_base + 5] = (uchar)3;
                    out_buf[sec_base + 6] = (uchar)0;
                    out_buf[sec_base + 7] = (uchar)0;
                    ((__global ulong*)(out_buf + sec_base + 8))[0] = octree_mask;
                    for (uint k = 0u; k < pal_len; k++) {
                        out_buf[sec_base + 16 + (int)k] = pal_codes[k];
                    }
                } else {
                    ((__global ushort*)(out_buf + sec_base))[0] = (ushort)0;
                    out_buf[sec_base + 2] = (uchar)pal_len;
                    out_buf[sec_base + 3] = (uchar)0;
                    out_buf[sec_base + 4] = (uchar)0;
                    out_buf[sec_base + 5] = (uchar)0;
                    out_buf[sec_base + 6] = (uchar)0;
                    out_buf[sec_base + 7] = (uchar)0;
                    ((__global ulong*)(out_buf + sec_base + 8))[0] = 0UL;
                }
            }
        }
        """;

    private LcaSectionPackKernel() {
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
            LcaSectionPackKernel::executeCpu
        );
    }

    /**
     * Auto-closeable lease wrapping a {@link PackedBatch} whose input/output direct buffers are
     * checked out from {@link #DIRECT_BUF_POOL} ({@code S-002}). Must not escape its
     * {@code try-with-resources} scope.
     */
    public static final class PooledPackedBatch implements AutoCloseable {
        private final PackedBatch batch;
        private final NativeOffHeapAllocator.NativeBlock inBlock;
        private final NativeOffHeapAllocator.NativeBlock outBlock;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private PooledPackedBatch(
            final PackedBatch batch,
            final NativeOffHeapAllocator.NativeBlock inBlock,
            final NativeOffHeapAllocator.NativeBlock outBlock
        ) {
            this.batch = batch;
            this.inBlock = inBlock;
            this.outBlock = outBlock;
        }

        public PackedBatch batch() {
            return this.batch;
        }

        @Override
        public void close() {
            if (this.closed.compareAndSet(false, true)) {
                DIRECT_BUF_POOL.release(this.inBlock);
                DIRECT_BUF_POOL.release(this.outBlock);
            }
        }
    }

    public static void shutdownPool() {
        DIRECT_BUF_POOL.drainAll();
    }

    /**
     * Packs {@code 1..MAX_SECTIONS_PER_MICRO_BATCH} section ordinal snapshots into reusable
     * off-heap direct buffers checked out from {@link #DIRECT_BUF_POOL}, bypassing JVM
     * {@code Bits.reserveMemory} ({@code S-002}).
     */
    public static PooledPackedBatch packBatchPooled(final List<SectionInput> sections) {
        Objects.requireNonNull(sections, "sections");
        final int count = sections.size();
        if (count <= 0 || count > MAX_SECTIONS_PER_MICRO_BATCH) {
            throw new IllegalArgumentException(
                "sections.size() must be in [1, " + MAX_SECTIONS_PER_MICRO_BATCH + "], got " + count
            );
        }
        final int bytes = Math.multiplyExact(count, SECTION_VOXELS);
        final NativeOffHeapAllocator.NativeBlock inBlock = DIRECT_BUF_POOL.acquire(bytes);
        final NativeOffHeapAllocator.NativeBlock outBlock;
        try {
            outBlock = DIRECT_BUF_POOL.acquire(bytes);
        } catch (final Throwable t) {
            DIRECT_BUF_POOL.release(inBlock);
            throw t;
        }
        try {
            final MemorySegment inSeg = inBlock.segment();
            for (int s = 0; s < count; s++) {
                final SectionInput sec = Objects.requireNonNull(sections.get(s), "section[" + s + "]");
                sec.writeToDirectSlot(inSeg, (long) s * SECTION_VOXELS);
            }
            final ByteBuffer inBuf = inBlock.asByteBufferSlice(bytes);
            inBuf.position(0).limit(bytes);
            final ByteBuffer outBuf = outBlock.asByteBufferSlice(bytes);
            final PackedBatch batch = new PackedBatch(
                count,
                inBuf,
                bytes,
                outBuf,
                bytes,
                new int[] { count },
                Math.multiplyExact(count, WORKGROUP_SIZE)
            );
            return new PooledPackedBatch(batch, inBlock, outBlock);
        } catch (final Throwable t) {
            DIRECT_BUF_POOL.release(inBlock);
            DIRECT_BUF_POOL.release(outBlock);
            throw t;
        }
    }

    /**
     * Packs {@code 1..MAX_SECTIONS_PER_MICRO_BATCH} section ordinal snapshots into direct
     * little-endian {@link ByteBuffer}s for GPU or CPU dispatch.
     *
     * <p>Hot-path callers should prefer {@link #packBatchPooled} to avoid JVM direct-memory
     * churn.</p>
     */
    public static PackedBatch packBatch(final List<SectionInput> sections) {
        Objects.requireNonNull(sections, "sections");
        final int count = sections.size();
        if (count <= 0 || count > MAX_SECTIONS_PER_MICRO_BATCH) {
            throw new IllegalArgumentException(
                "sections.size() must be in [1, " + MAX_SECTIONS_PER_MICRO_BATCH + "], got " + count
            );
        }
        final int bytes = Math.multiplyExact(count, SECTION_VOXELS);
        final ByteBuffer inBuf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        final MemorySegment inSeg = MemorySegment.ofBuffer(inBuf);
        for (int s = 0; s < count; s++) {
            final SectionInput sec = Objects.requireNonNull(sections.get(s), "section[" + s + "]");
            sec.writeToDirectSlot(inSeg, (long) s * SECTION_VOXELS);
        }
        inBuf.position(0).limit(bytes);
        final ByteBuffer outBuf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        return new PackedBatch(
            count,
            inBuf,
            bytes,
            outBuf,
            bytes,
            new int[] { count },
            Math.multiplyExact(count, WORKGROUP_SIZE)
        );
    }

    /**
     * Decodes and mechanically validates section {@code sectionIndex} from the kernel output
     * buffer using {@link LcaBlockSection#fromPreEncodedDeltaRoaring}.
     */
    public static DecodedSection decodeSection(
        final ByteBuffer outputBuffer,
        final int sectionIndex,
        final int[] inputPaletteRuntimeIds
    ) {
        Objects.requireNonNull(outputBuffer, "outputBuffer");
        Objects.requireNonNull(inputPaletteRuntimeIds, "inputPaletteRuntimeIds");
        final int base = sectionIndex * SECTION_VOXELS;
        final ByteBuffer le = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final int outMode = Byte.toUnsignedInt(le.get(base + 5));
        if (outMode == OUT_MODE_UNIFORM) {
            final int onlyOrd = Byte.toUnsignedInt(le.get(base + 16));
            if (onlyOrd < inputPaletteRuntimeIds.length) {
                return new DecodedSection(OUT_MODE_UNIFORM, null, inputPaletteRuntimeIds[onlyOrd]);
            }
            return new DecodedSection(OUT_MODE_FALLBACK, null, -1);
        }
        if (outMode != OUT_MODE_DELTA_ROARING) {
            return new DecodedSection(OUT_MODE_FALLBACK, null, -1);
        }
        final int drLen = Short.toUnsignedInt(le.getShort(base));
        final int palLen = Byte.toUnsignedInt(le.get(base + 2));
        final int lcaBlockMode = Byte.toUnsignedInt(le.get(base + 3));
        final int curveId = Byte.toUnsignedInt(le.get(base + 4));
        if (drLen <= 0 || drLen > MAX_DR_PAYLOAD_BYTES || palLen < 2 || palLen > inputPaletteRuntimeIds.length) {
            return new DecodedSection(OUT_MODE_FALLBACK, null, -1);
        }
        final long octreeMask64 = le.getLong(base + 8);
        final int[] sortedRuntimeIds = new int[palLen];
        for (int k = 0; k < palLen; k++) {
            final int origOrd = Byte.toUnsignedInt(le.get(base + 16 + k));
            if (origOrd >= inputPaletteRuntimeIds.length) {
                return new DecodedSection(OUT_MODE_FALLBACK, null, -1);
            }
            sortedRuntimeIds[k] = inputPaletteRuntimeIds[origOrd];
        }
        final byte[] payload = new byte[drLen];
        le.get(base + HEADER_BYTES, payload, 0, drLen);
        final LcaBlockSection validated = LcaBlockSection.fromPreEncodedDeltaRoaring(
            payload,
            0,
            drLen,
            curveId,
            lcaBlockMode,
            octreeMask64,
            sortedRuntimeIds
        );
        if (validated == null) {
            return new DecodedSection(OUT_MODE_FALLBACK, null, -1);
        }
        return new DecodedSection(OUT_MODE_DELTA_ROARING, validated, -1);
    }

    /**
     * Mandatory CPU fallback matching the {@link #OPENCL_SOURCE} output slot layout.
     *
     * <p>Encodes each section via {@link LcaBlockSection#encodeFromRuntimeVoxels(int[])} so
     * callers receive validated `.lca` Delta-Roaring bytes or {@link #OUT_MODE_FALLBACK} for
     * flat-preferred sections identically to the GPU path.</p>
     */
    public static void executeCpu(
        final ByteBuffer input,
        final @Nullable ByteBuffer state,
        final ByteBuffer output,
        final int[] params,
        final int globalWork
    ) {
        if (params.length < 1) {
            throw new IllegalArgumentException("Expected 1 param (sectionCount), got " + params.length);
        }
        final int sectionCount = params[0];
        final ByteBuffer inLe = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer outLe = output.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final int[] voxels = new int[SECTION_VOXELS];
        for (int s = 0; s < sectionCount; s++) {
            final int base = s * SECTION_VOXELS;
            final int first = Byte.toUnsignedInt(inLe.get(base)) & 15;
            boolean uniform = true;
            voxels[0] = first;
            for (int i = 1; i < SECTION_VOXELS; i++) {
                final int v = Byte.toUnsignedInt(inLe.get(base + i)) & 15;
                voxels[i] = v;
                if (v != first) {
                    uniform = false;
                }
            }
            if (uniform) {
                outLe.putShort(base, (short) 0);
                outLe.put(base + 2, (byte) 1);
                outLe.put(base + 3, (byte) 0);
                outLe.put(base + 4, (byte) 0);
                outLe.put(base + 5, (byte) OUT_MODE_UNIFORM);
                outLe.put(base + 6, (byte) 0);
                outLe.put(base + 7, (byte) 0);
                outLe.putLong(base + 8, 0L);
                outLe.put(base + 16, (byte) first);
                continue;
            }
            final LcaBlockSection sec = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
            if (sec == null
                || (sec.blockMode() != BLOCK_MODE_DELTA_ROARING
                    && sec.blockMode() != BLOCK_MODE_DELTA_ROARING_FULL_MASK)
                || sec.payloadByteLength() <= 0
                || sec.payloadByteLength() > MAX_DR_PAYLOAD_BYTES) {
                outLe.putShort(base, (short) 0);
                outLe.put(base + 5, (byte) OUT_MODE_FALLBACK);
                continue;
            }
            final int payloadLen = sec.payloadByteLength();
            final byte[] wireFrame = sec.toWireSectionFrameBytes();
            final int payloadOff = wireFrame.length - payloadLen;
            final int[] sortedOrd = sec.paletteRuntimeIds();
            outLe.putShort(base, (short) payloadLen);
            outLe.put(base + 2, (byte) sortedOrd.length);
            outLe.put(base + 3, (byte) sec.blockMode());
            outLe.put(base + 4, (byte) sec.curveId());
            outLe.put(base + 5, (byte) OUT_MODE_DELTA_ROARING);
            outLe.put(base + 6, (byte) 0);
            outLe.put(base + 7, (byte) 0);
            outLe.putLong(base + 8, sec.octreeMask64());
            for (int k = 0; k < sortedOrd.length; k++) {
                outLe.put(base + 16 + k, (byte) sortedOrd[k]);
            }
            outLe.put(base + HEADER_BYTES, wireFrame, payloadOff, payloadLen);
        }
    }
}
