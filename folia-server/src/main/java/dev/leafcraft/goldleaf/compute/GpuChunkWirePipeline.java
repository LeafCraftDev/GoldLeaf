package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.worldgen.CompactSectionWritebackApplier;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.compute.ComputeService;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import net.minecraft.network.VarInt;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fused {@code P2_STEADY_STATE_IO_NET} OpenCL 1.2 Anti-Xray + direct MC 26.3 chunk-section wire
 * packet emitter with optional fused {@code PathType} nibble sidecar and fire-and-forget async
 * micro-batch coalescing ({@code goldleaf:obfuscate_pack_wire_batch}, {@code goldleaf-ADR-027}
 * §3.2/§3.5, {@code goldleaf-ADR-031} Stage C).
 *
 * <p>Operates strictly over compact paletted immutable section snapshots ({@code 4..8} bits/voxel,
 * {@code 2,048–4,096 B/section} instead of {@code 16,384 B} raw {@code int[4096]}), runs a
 * 256-thread-per-section {@code __local} shared-memory 6-neighbor opacity bitplane stencil on GPU,
 * and writes final big-endian MC 26.3 {@code ClientboundLevelChunkPacketData} wire bytes directly
 * into a pooled OpenCL pinned DMA readback slab so the CPU never re-encodes the packet.</p>
 *
 * <p>When driven through {@link AsyncBatcher}, Folia region tick threads enqueue the
 * {@code ready = false} chunk packet synchronously in FIFO order and submit immutable snapshots
 * without blocking ({@code F-001}, {@code S-005}); coalesced {@code 1–2 ms} GPU waves publish the
 * completed wire payload via {@code completeDeferredBuffer} and flush Netty asynchronously,
 * offloading both Anti-Xray and bit-packing work from overloaded CPU cores.</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-031, goldleaf-ADR-009
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class GpuChunkWirePipeline {

    public static final String KERNEL_ID = "goldleaf:obfuscate_pack_wire_batch";
    public static final String KERNEL_NAME = "obfuscate_pack_wire_batch";
    public static final String OWNER_ID = "goldleaf:chunk_wire_pipeline";
    public static final int SECTION_VOXELS = 4096;
    public static final int PATHTYPE_NIBBLE_BYTES = ChunkEpochPathTypeCache.NIBBLE_ARRAY_BYTES;
    public static final int COMPACT_HALO_BYTES = 192; // 6 faces x 256 bits (8x smaller than byte[1536])
    public static final int WORKGROUP_SIZE = 256;
    public static final int DESC_INTS = 16;
    public static final int DESC_BYTES = DESC_INTS * Integer.BYTES;
    public static final int MAX_LOCAL_PALETTE = 256;
    public static final int MAX_REPLACEMENTS = 16;
    public static final int DEFAULT_MIN_SECTIONS = 16;
    public static final int MAX_SECTIONS_PER_BATCH = 256;
    public static final int DEFAULT_MAX_INPUT_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_MAX_GLOBAL_WORK_ITEMS = MAX_SECTIONS_PER_BATCH * WORKGROUP_SIZE;

    public static final int MODE_CLEAN_WIRE = 0;
    public static final int MODE_ANTIXRAY_1 = 1;
    public static final int MODE_ANTIXRAY_2 = 2;

    public static final byte FLAG_OPAQUE = 0x01;
    public static final byte FLAG_HIDDEN_ORE = 0x02;

    private static final Logger LOGGER = LoggerFactory.getLogger(GpuChunkWirePipeline.class);
    private static final long[] EMPTY_LONGS = new long[0];
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final PinnedComputeBufferPool DMA_POOL = new PinnedComputeBufferPool(
        DEFAULT_MAX_INPUT_BYTES,
        8,
        32L * 1024L * 1024L
    );

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_HANDLE =
        new AtomicReference<>();
    private static final AtomicLong TOTAL_GPU_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_CPU_FALLBACK_SECTIONS = new AtomicLong();
    private static final AtomicLong TOTAL_ASYNC_CHUNKS_COMPLETED = new AtomicLong();

    /**
     * Immutable compact paletted section snapshot ready for fused GPU obfuscation + MC 26.3 wire
     * packet packing. Supports either legacy heap {@code long[]} inputs or pinned off-heap
     * {@code ActiveSlab} {@link MemorySegment} inputs ({@code goldleaf-ADR-045} ZCR-07, zero
     * {@code new long[256]} copy).
     */
    public static final class PalettedWireSectionInput {
        private final int inputBitsPerEntry;
        private final int outputBitsPerEntry;
        private final long[] packedInputLongs;
        private final @Nullable MemorySegment offHeapFlatSegment;
        private final int offHeapFlatBits;
        private final byte[] paletteFlags;
        private final byte[] replacementOrdinals;
        private final byte @Nullable [] borderHaloBits192;
        private final byte[] wireHeaderBytes;
        private final byte[] biomeTrailerBytes;
        private final int engineMode;
        private final boolean assumeBoundaryOpaque;
        private final boolean emitPathType;

        public PalettedWireSectionInput(
            final int inputBitsPerEntry,
            final int outputBitsPerEntry,
            final long[] packedInputLongs,
            final byte[] paletteFlags,
            final byte[] replacementOrdinals,
            final byte @Nullable [] borderHaloBits192,
            final byte[] wireHeaderBytes,
            final byte[] biomeTrailerBytes,
            final int engineMode,
            final boolean assumeBoundaryOpaque,
            final boolean emitPathType
        ) {
            this(
                inputBitsPerEntry,
                outputBitsPerEntry,
                packedInputLongs,
                null,
                0,
                paletteFlags,
                replacementOrdinals,
                borderHaloBits192,
                wireHeaderBytes,
                biomeTrailerBytes,
                engineMode,
                assumeBoundaryOpaque,
                emitPathType
            );
        }

        private PalettedWireSectionInput(
            final int inputBitsPerEntry,
            final int outputBitsPerEntry,
            final long[] packedInputLongs,
            final @Nullable MemorySegment offHeapFlatSegment,
            final int offHeapFlatBits,
            final byte[] paletteFlags,
            final byte[] replacementOrdinals,
            final byte @Nullable [] borderHaloBits192,
            final byte[] wireHeaderBytes,
            final byte[] biomeTrailerBytes,
            final int engineMode,
            final boolean assumeBoundaryOpaque,
            final boolean emitPathType
        ) {
            Objects.requireNonNull(packedInputLongs, "packedInputLongs");
            Objects.requireNonNull(paletteFlags, "paletteFlags");
            Objects.requireNonNull(replacementOrdinals, "replacementOrdinals");
            Objects.requireNonNull(wireHeaderBytes, "wireHeaderBytes");
            Objects.requireNonNull(biomeTrailerBytes, "biomeTrailerBytes");
            if (inputBitsPerEntry != 0 && (inputBitsPerEntry < 4 || inputBitsPerEntry > 8)) {
                throw new IllegalArgumentException("Unsupported inputBitsPerEntry: " + inputBitsPerEntry);
            }
            if (outputBitsPerEntry != 0 && (outputBitsPerEntry < 4 || outputBitsPerEntry > 8)) {
                throw new IllegalArgumentException("Unsupported outputBitsPerEntry: " + outputBitsPerEntry);
            }
            if ((inputBitsPerEntry == 0) != (outputBitsPerEntry == 0)) {
                throw new IllegalArgumentException("Uniform sections must have inputBitsPerEntry == outputBitsPerEntry == 0");
            }
            if (offHeapFlatSegment != null) {
                final int expectedBytes = expectedOffHeapFlatBytes(offHeapFlatBits);
                if (expectedBytes <= 0) {
                    throw new IllegalArgumentException("Unsupported offHeapFlatBits: " + offHeapFlatBits);
                }
                final int expectedInBits = offHeapFlatBits == 8 ? 8 : 4;
                if (inputBitsPerEntry != expectedInBits) {
                    throw new IllegalArgumentException(
                        "Off-heap flatBits=" + offHeapFlatBits + " requires inputBitsPerEntry=" + expectedInBits
                            + ", got " + inputBitsPerEntry
                    );
                }
                if (offHeapFlatSegment.byteSize() < expectedBytes) {
                    throw new IllegalArgumentException(
                        "offHeapFlatSegment size " + offHeapFlatSegment.byteSize() + " < expected " + expectedBytes
                    );
                }
            } else if (inputBitsPerEntry > 0) {
                final int expectedInLongs = longCountForBits(inputBitsPerEntry);
                if (packedInputLongs.length != expectedInLongs) {
                    throw new IllegalArgumentException(
                        "Expected " + expectedInLongs + " packed longs for " + inputBitsPerEntry + " bits, got " + packedInputLongs.length
                    );
                }
            }
            if (paletteFlags.length > MAX_LOCAL_PALETTE) {
                throw new IllegalArgumentException("paletteFlags.length exceeds " + MAX_LOCAL_PALETTE);
            }
            if (replacementOrdinals.length > MAX_REPLACEMENTS) {
                throw new IllegalArgumentException("replacementOrdinals.length exceeds " + MAX_REPLACEMENTS);
            }
            if (borderHaloBits192 != null && borderHaloBits192.length != COMPACT_HALO_BYTES) {
                throw new IllegalArgumentException("Expected " + COMPACT_HALO_BYTES + " halo bytes, got " + borderHaloBits192.length);
            }
            if (engineMode < MODE_CLEAN_WIRE || engineMode > MODE_ANTIXRAY_2) {
                throw new IllegalArgumentException("Unsupported engineMode: " + engineMode);
            }
            this.inputBitsPerEntry = inputBitsPerEntry;
            this.outputBitsPerEntry = outputBitsPerEntry;
            this.packedInputLongs = packedInputLongs;
            this.offHeapFlatSegment = offHeapFlatSegment;
            this.offHeapFlatBits = offHeapFlatBits;
            this.paletteFlags = paletteFlags;
            this.replacementOrdinals = replacementOrdinals;
            this.borderHaloBits192 = borderHaloBits192;
            this.wireHeaderBytes = wireHeaderBytes;
            this.biomeTrailerBytes = biomeTrailerBytes;
            this.engineMode = engineMode;
            this.assumeBoundaryOpaque = assumeBoundaryOpaque;
            this.emitPathType = emitPathType;
        }

        public int inputBitsPerEntry() {
            return this.inputBitsPerEntry;
        }

        public int outputBitsPerEntry() {
            return this.outputBitsPerEntry;
        }

        public long[] packedInputLongs() {
            return this.packedInputLongs;
        }

        public @Nullable MemorySegment offHeapFlatSegment() {
            return this.offHeapFlatSegment;
        }

        public int offHeapFlatBits() {
            return this.offHeapFlatBits;
        }

        public boolean isOffHeapFlatInput() {
            return this.offHeapFlatSegment != null;
        }

        public int inputLongCount() {
            return this.inputBitsPerEntry == 0 ? 0 : longCountForBits(this.inputBitsPerEntry);
        }

        public byte[] paletteFlags() {
            return this.paletteFlags;
        }

        public byte[] replacementOrdinals() {
            return this.replacementOrdinals;
        }

        public byte @Nullable [] borderHaloBits192() {
            return this.borderHaloBits192;
        }

        public byte[] wireHeaderBytes() {
            return this.wireHeaderBytes;
        }

        public byte[] biomeTrailerBytes() {
            return this.biomeTrailerBytes;
        }

        public int engineMode() {
            return this.engineMode;
        }

        public boolean assumeBoundaryOpaque() {
            return this.assumeBoundaryOpaque;
        }

        public boolean emitPathType() {
            return this.emitPathType;
        }

        public int outputLongCount() {
            return this.outputBitsPerEntry == 0 ? 0 : longCountForBits(this.outputBitsPerEntry);
        }

        public int wireByteLength() {
            return this.wireHeaderBytes.length + (this.outputLongCount() * Long.BYTES) + this.biomeTrailerBytes.length;
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof PalettedWireSectionInput other
                && this.inputBitsPerEntry == other.inputBitsPerEntry
                && this.outputBitsPerEntry == other.outputBitsPerEntry
                && this.offHeapFlatBits == other.offHeapFlatBits
                && Objects.equals(this.offHeapFlatSegment, other.offHeapFlatSegment)
                && this.engineMode == other.engineMode
                && this.assumeBoundaryOpaque == other.assumeBoundaryOpaque
                && this.emitPathType == other.emitPathType
                && java.util.Arrays.equals(this.packedInputLongs, other.packedInputLongs)
                && java.util.Arrays.equals(this.paletteFlags, other.paletteFlags)
                && java.util.Arrays.equals(this.replacementOrdinals, other.replacementOrdinals)
                && java.util.Arrays.equals(this.borderHaloBits192, other.borderHaloBits192)
                && java.util.Arrays.equals(this.wireHeaderBytes, other.wireHeaderBytes)
                && java.util.Arrays.equals(this.biomeTrailerBytes, other.biomeTrailerBytes));
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.inputBitsPerEntry);
            result = 31 * result + Integer.hashCode(this.outputBitsPerEntry);
            result = 31 * result + java.util.Arrays.hashCode(this.packedInputLongs);
            result = 31 * result + Objects.hashCode(this.offHeapFlatSegment);
            result = 31 * result + Integer.hashCode(this.offHeapFlatBits);
            result = 31 * result + java.util.Arrays.hashCode(this.paletteFlags);
            result = 31 * result + java.util.Arrays.hashCode(this.replacementOrdinals);
            result = 31 * result + java.util.Arrays.hashCode(this.borderHaloBits192);
            result = 31 * result + java.util.Arrays.hashCode(this.wireHeaderBytes);
            result = 31 * result + java.util.Arrays.hashCode(this.biomeTrailerBytes);
            result = 31 * result + Integer.hashCode(this.engineMode);
            result = 31 * result + Boolean.hashCode(this.assumeBoundaryOpaque);
            result = 31 * result + Boolean.hashCode(this.emitPathType);
            return result;
        }

        @Override
        public String toString() {
            return "PalettedWireSectionInput[inBits=" + this.inputBitsPerEntry
                + ", outBits=" + this.outputBitsPerEntry
                + ", offHeapFlatBits=" + this.offHeapFlatBits
                + ", engineMode=" + this.engineMode
                + ", wireBytes=" + this.wireByteLength() + "]";
        }
    }

    private static int expectedOffHeapFlatBytes(final int flatBits) {
        return switch (flatBits) {
            case 1 -> 512;
            case 2 -> 1024;
            case 3 -> 1536;
            case 4 -> 2048;
            case 8 -> 4096;
            default -> -1;
        };
    }

    /**
     * Batch execution outcome containing packed ready-to-send MC 26.3 wire bytes per section (and
     * contiguous chunk slices when batched via {@link #executeChunksBatch}), plus optional fused
     * {@code 2,048}-byte {@code PathType} nibble tables.
     */
    public record BatchOutcome(
        byte[][] sectionWireBytes,
        byte @Nullable [][] pathTypeNibbles2048,
        boolean executedOnGpu,
        GoldLeafWorkloadArbiter.SpillReason spillReason,
        long gpuKernelNanos,
        long gpuReadbackNanos
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof BatchOutcome other
                && this.executedOnGpu == other.executedOnGpu
                && this.spillReason == other.spillReason
                && this.gpuKernelNanos == other.gpuKernelNanos
                && this.gpuReadbackNanos == other.gpuReadbackNanos
                && java.util.Arrays.deepEquals(this.sectionWireBytes, other.sectionWireBytes)
                && java.util.Arrays.deepEquals(this.pathTypeNibbles2048, other.pathTypeNibbles2048));
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.deepHashCode(this.sectionWireBytes);
            result = 31 * result + java.util.Arrays.deepHashCode(this.pathTypeNibbles2048);
            result = 31 * result + Boolean.hashCode(this.executedOnGpu);
            result = 31 * result + Objects.hashCode(this.spillReason);
            result = 31 * result + Long.hashCode(this.gpuKernelNanos);
            result = 31 * result + Long.hashCode(this.gpuReadbackNanos);
            return result;
        }

        @Override
        public String toString() {
            return "BatchOutcome[sections=" + (this.sectionWireBytes != null ? this.sectionWireBytes.length : -1)
                + ", executedOnGpu=" + this.executedOnGpu
                + ", spillReason=" + this.spillReason + "]";
        }
    }

    /**
     * Completed per-chunk wire payload from {@link AsyncBatcher} or {@link #executeChunksBatch}.
     * When {@link ChunkWireJob#preferDirectWireBuffer()} is requested, {@link #claimDirectWireBuffer()}
     * performs strictly linear, single-owner handoff of the pooled direct Netty {@link ByteBuf}
     * ({@code goldleaf-ADR-045} ZCR-06/ZCR-07, {@code S-002}).
     */
    public static final class ChunkWireResult {
        private final byte @Nullable [] chunkWireBytes;
        private final AtomicReference<@Nullable ByteBuf> directWireBufferRef;
        private final byte @Nullable [][] sectionPathTypeNibbles;
        private final boolean executedOnGpu;
        private final GoldLeafWorkloadArbiter.SpillReason spillReason;
        private final long queueToReadyNanos;

        public ChunkWireResult(
            final byte @Nullable [] chunkWireBytes,
            final @Nullable ByteBuf directWireBuffer,
            final byte @Nullable [][] sectionPathTypeNibbles,
            final boolean executedOnGpu,
            final GoldLeafWorkloadArbiter.SpillReason spillReason,
            final long queueToReadyNanos
        ) {
            this.chunkWireBytes = chunkWireBytes;
            this.directWireBufferRef = new AtomicReference<>(directWireBuffer);
            this.sectionPathTypeNibbles = sectionPathTypeNibbles;
            this.executedOnGpu = executedOnGpu;
            this.spillReason = spillReason;
            this.queueToReadyNanos = queueToReadyNanos;
        }

        public ChunkWireResult(
            final byte[] chunkWireBytes,
            final byte @Nullable [][] sectionPathTypeNibbles,
            final boolean executedOnGpu,
            final GoldLeafWorkloadArbiter.SpillReason spillReason,
            final long queueToReadyNanos
        ) {
            this(chunkWireBytes, null, sectionPathTypeNibbles, executedOnGpu, spillReason, queueToReadyNanos);
        }

        public byte @Nullable [] chunkWireBytes() {
            return this.chunkWireBytes;
        }

        public @Nullable ByteBuf directWireBuffer() {
            return this.directWireBufferRef.get();
        }

        /**
         * Claims exclusive ownership of the pooled direct Netty {@link ByteBuf} at most once
         * ({@code S-002}). Subsequent calls and {@link #releaseDirectWireBuffer()} become no-ops.
         */
        public @Nullable ByteBuf claimDirectWireBuffer() {
            return this.directWireBufferRef.getAndSet(null);
        }

        public byte @Nullable [][] sectionPathTypeNibbles() {
            return this.sectionPathTypeNibbles;
        }

        public boolean executedOnGpu() {
            return this.executedOnGpu;
        }

        public GoldLeafWorkloadArbiter.SpillReason spillReason() {
            return this.spillReason;
        }

        public long queueToReadyNanos() {
            return this.queueToReadyNanos;
        }

        public void releaseDirectWireBuffer() {
            final ByteBuf buf = this.directWireBufferRef.getAndSet(null);
            if (buf != null) {
                ReferenceCountUtil.safeRelease(buf);
            }
        }

        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof ChunkWireResult other
                && this.executedOnGpu == other.executedOnGpu
                && this.spillReason == other.spillReason
                && this.queueToReadyNanos == other.queueToReadyNanos
                && Objects.equals(this.directWireBufferRef.get(), other.directWireBufferRef.get())
                && java.util.Arrays.equals(this.chunkWireBytes, other.chunkWireBytes)
                && java.util.Arrays.deepEquals(this.sectionPathTypeNibbles, other.sectionPathTypeNibbles));
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.hashCode(this.chunkWireBytes);
            result = 31 * result + Objects.hashCode(this.directWireBufferRef.get());
            result = 31 * result + java.util.Arrays.deepHashCode(this.sectionPathTypeNibbles);
            result = 31 * result + Boolean.hashCode(this.executedOnGpu);
            result = 31 * result + Objects.hashCode(this.spillReason);
            result = 31 * result + Long.hashCode(this.queueToReadyNanos);
            return result;
        }

        @Override
        public String toString() {
            final ByteBuf buf = this.directWireBufferRef.get();
            return "ChunkWireResult[chunkWireBytesLen=" + (this.chunkWireBytes != null ? this.chunkWireBytes.length : -1)
                + ", directWireLen=" + (buf != null ? buf.readableBytes() : -1)
                + ", executedOnGpu=" + this.executedOnGpu
                + ", spillReason=" + this.spillReason + "]";
        }
    }

    /**
     * Fire-and-forget chunk wire submission accepted by {@link AsyncBatcher#submit}.
     */
    public record ChunkWireJob(
        List<PalettedWireSectionInput> sections,
        Consumer<ChunkWireResult> onComplete,
        Consumer<Throwable> onError,
        long submittedNanos,
        boolean preferDirectWireBuffer
    ) {
        public ChunkWireJob(
            final List<PalettedWireSectionInput> sections,
            final Consumer<ChunkWireResult> onComplete,
            final Consumer<Throwable> onError,
            final long submittedNanos
        ) {
            this(sections, onComplete, onError, submittedNanos, false);
        }

        public ChunkWireJob {
            Objects.requireNonNull(sections, "sections");
            Objects.requireNonNull(onComplete, "onComplete");
            Objects.requireNonNull(onError, "onError");
        }
    }

    /**
     * Zero-FP64 OpenCL 1.2 fused Anti-Xray + direct MC 26.3 big-endian wire packing + optional
     * static {@code PathType} nibble pre-bake kernel.
     *
     * <p>1 work-group of 256 threads processes 1 {@code 16x16x16} section. Thread {@code lid}
     * ({@code y = lid >> 4}, {@code z = lid & 15}) owns all 16 X-voxels of row {@code (y, z)},
     * builds a 512-byte {@code __local} opacity bitplane, checks all 6 neighbors in 6 bitwise
     * operations, emits optional {@code PathType} nibbles from the pre-obfuscation ordinals, and
     * writes the final MC 26.3 wire bytes directly into {@code out_buf}.</p>
     */
    public static final String OPENCL_SOURCE = """
        static inline ushort load_u16_le(__global const uchar* p) {
            return (ushort)((uint)p[0] | ((uint)p[1] << 8));
        }

        static inline int load_halo_bit(__global const uchar* halo, const int face, const int bit_idx) {
            const uchar b = halo[face * 32 + (bit_idx >> 3)];
            return (int)((b >> (bit_idx & 7)) & (uchar)1u);
        }

        __kernel void obfuscate_pack_wire_batch(
            __global const uchar* in_buf,
            __global uchar* state_buf,
            __global uchar* out_buf,
            __constant const int* params,
            const int param_count,
            const int global_items
        ) {
            (void)state_buf;
            const int gid = (int)get_global_id(0);
            const int lid = (int)get_local_id(0);
            const int sec_idx = (int)get_group_id(0);
            if (param_count < 1) {
                return;
            }
            const int section_count = params[0];
            if (sec_idx >= section_count || lid >= 256 || gid >= global_items) {
                return;
            }

            __global const int* desc = (__global const int*)in_buf + (sec_idx * 16);
            const int in_bits = desc[0];
            const int out_bits = desc[1];
            const int in_longs_off = desc[2];
            const int flags_off = desc[3];
            const int flags_len = desc[4];
            const int repl_off = desc[5];
            const int repl_len = desc[6];
            const int halo_off = desc[7];
            const int hdr_off = desc[8];
            const int hdr_len = desc[9];
            const int bio_off = desc[10];
            const int bio_len = desc[11];
            const int out_wire_off = desc[12];
            const int out_pt_off = desc[13];
            const int engine_mode = desc[14];
            const int assume_boundary_opaque = desc[15];

            __local uchar l_flags[256];
            __local uchar l_repl[16];
            __local uchar l_ord[4096];
            __local ushort l_opaque[256];

            /* Cooperatively load per-section local palette flags & replacement ordinals. */
            l_flags[lid] = (lid < flags_len) ? in_buf[flags_off + lid] : (uchar)0xF0u;
            if (lid < 16) {
                l_repl[lid] = (lid < repl_len) ? in_buf[repl_off + lid] : (uchar)0u;
            }

            /* Uniform section fast-path (bits == 0): copy header + biome trailer & fill uniform PathType. */
            if (in_bits == 0 || out_bits == 0) {
                barrier(CLK_LOCAL_MEM_FENCE);
                for (int i = lid; i < hdr_len; i += 256) {
                    out_buf[out_wire_off + i] = in_buf[hdr_off + i];
                }
                const int bio_dst = out_wire_off + hdr_len;
                for (int i = lid; i < bio_len; i += 256) {
                    out_buf[bio_dst + i] = in_buf[bio_off + i];
                }
                if (out_pt_off >= 0) {
                    const uchar pt = (flags_len > 0) ? (uchar)((l_flags[0] >> 4) & 0x0Fu) : (uchar)15u;
                    const uchar packed_pt = (uchar)(pt | (uchar)(pt << 4));
                    __global uchar* pt_dst = out_buf + out_pt_off + (lid << 3);
                    for (int k = 0; k < 8; k++) {
                        pt_dst[k] = packed_pt;
                    }
                }
                return;
            }

            barrier(CLK_LOCAL_MEM_FENCE);

            const int y = lid >> 4;
            const int z = lid & 15;
            const int row_base = lid << 4;
            __global const ulong* in_longs = (__global const ulong*)(in_buf + in_longs_off);

            /* Unpack 16 X-voxels into __local memory & build 16-bit opacity row bitplane. */
            ushort row_opaque = (ushort)0u;
            uchar row_orig_pt[16];
            if (in_bits == 4) {
                ulong w = in_longs[lid];
                for (int x = 0; x < 16; x++) {
                    const uchar ord = (uchar)(w & 0x0FUL);
                    w >>= 4;
                    l_ord[row_base + x] = ord;
                    const uchar fl = l_flags[ord];
                    if ((fl & (uchar)1u) != (uchar)0u) {
                        row_opaque |= (ushort)(1u << x);
                    }
                    row_orig_pt[x] = (uchar)((fl >> 4) & 0x0Fu);
                }
            } else {
                const int epl = 64 / in_bits;
                const ulong mask = ((ulong)1u << in_bits) - (ulong)1u;
                for (int x = 0; x < 16; x++) {
                    const int idx = row_base + x;
                    const int w_idx = idx / epl;
                    const int slot = idx - (w_idx * epl);
                    const uchar ord = (uchar)((in_longs[w_idx] >> (slot * in_bits)) & mask);
                    l_ord[idx] = ord;
                    const uchar fl = l_flags[ord];
                    if ((fl & (uchar)1u) != (uchar)0u) {
                        row_opaque |= (ushort)(1u << x);
                    }
                    row_orig_pt[x] = (uchar)((fl >> 4) & 0x0Fu);
                }
            }
            l_opaque[lid] = row_opaque;

            /* Optional fused PathType nibble sidecar from pre-obfuscation ordinals (zero extra H2D). */
            if (out_pt_off >= 0) {
                __global uchar* pt_dst = out_buf + out_pt_off + (lid << 3);
                for (int k = 0; k < 8; k++) {
                    pt_dst[k] = (uchar)(row_orig_pt[k << 1] | (uchar)(row_orig_pt[(k << 1) | 1] << 4));
                }
            }

            barrier(CLK_LOCAL_MEM_FENCE);

            /* 6-neighbor bitplane Anti-Xray purely in __local shared memory. */
            if (engine_mode != 0 && repl_len > 0) {
                const int use_halo = (halo_off >= 0) ? 1 : 0;
                __global const uchar* halo = use_halo ? (in_buf + halo_off) : (__global const uchar*)0;
                const ushort bnd_row = assume_boundary_opaque ? (ushort)0xFFFFu : (ushort)0u;

                const int neg_x = use_halo ? load_halo_bit(halo, 0, (y << 4) | z) : assume_boundary_opaque;
                const int pos_x = use_halo ? load_halo_bit(halo, 1, (y << 4) | z) : assume_boundary_opaque;
                const ushort left_ok = (ushort)((row_opaque << 1) | (ushort)(neg_x ? 1u : 0u));
                const ushort right_ok = (ushort)((row_opaque >> 1) | (ushort)(pos_x ? 0x8000u : 0u));

                const ushort down_ok = (y > 0)
                    ? l_opaque[((y - 1) << 4) | z]
                    : (use_halo ? load_u16_le(halo + 2 * 32 + (z << 1)) : bnd_row);
                const ushort up_ok = (y < 15)
                    ? l_opaque[((y + 1) << 4) | z]
                    : (use_halo ? load_u16_le(halo + 3 * 32 + (z << 1)) : bnd_row);
                const ushort north_ok = (z > 0)
                    ? l_opaque[(y << 4) | (z - 1)]
                    : (use_halo ? load_u16_le(halo + 4 * 32 + (y << 1)) : bnd_row);
                const ushort south_ok = (z < 15)
                    ? l_opaque[(y << 4) | (z + 1)]
                    : (use_halo ? load_u16_le(halo + 5 * 32 + (y << 1)) : bnd_row);

                const ushort all6_opaque = (ushort)(left_ok & right_ok & down_ok & up_ok & north_ok & south_ok);
                if (all6_opaque != (ushort)0u) {
                    const uchar target_bit = (engine_mode == 1) ? (uchar)2u : (uchar)1u;
                    for (int x = 0; x < 16; x++) {
                        if (((all6_opaque >> x) & (ushort)1u) == (ushort)0u) {
                            continue;
                        }
                        const int idx = row_base + x;
                        const uchar ord = l_ord[idx];
                        if ((l_flags[ord] & target_bit) != (uchar)0u) {
                            if (engine_mode == 1) {
                                l_ord[idx] = l_repl[0];
                            } else {
                                const int hash = (int)(((uint)idx * 0x9E3779B9u) ^ (uint)(x * 31 + y * 17 + z * 13));
                                int rem = hash % repl_len;
                                if (rem < 0) {
                                    rem += repl_len;
                                }
                                l_ord[idx] = l_repl[rem];
                            }
                        }
                    }
                }
            }

            barrier(CLK_LOCAL_MEM_FENCE);

            /* Write complete MC 26.3 wire section [header | big-endian packed longs | biomes]. */
            for (int i = lid; i < hdr_len; i += 256) {
                out_buf[out_wire_off + i] = in_buf[hdr_off + i];
            }

            const int out_epl = 64 / out_bits;
            const int out_long_count = (4096 + out_epl - 1) / out_epl;
            const int data_off = out_wire_off + hdr_len;

            if (out_bits == 4) {
                ulong packed = 0UL;
                for (int k = 0; k < 16; k++) {
                    packed |= ((ulong)(l_ord[row_base + k] & (uchar)0x0Fu)) << (k << 2);
                }
                __global uchar* dst8 = out_buf + data_off + ((size_t)lid << 3);
                dst8[0] = (uchar)(packed >> 56);
                dst8[1] = (uchar)(packed >> 48);
                dst8[2] = (uchar)(packed >> 40);
                dst8[3] = (uchar)(packed >> 32);
                dst8[4] = (uchar)(packed >> 24);
                dst8[5] = (uchar)(packed >> 16);
                dst8[6] = (uchar)(packed >> 8);
                dst8[7] = (uchar)(packed);
            } else {
                const ulong out_mask = ((ulong)1u << out_bits) - (ulong)1u;
                for (int w = lid; w < out_long_count; w += 256) {
                    const int base_idx = w * out_epl;
                    ulong packed = 0UL;
                    for (int k = 0; k < out_epl; k++) {
                        const int v_idx = base_idx + k;
                        if (v_idx >= 4096) {
                            break;
                        }
                        packed |= (((ulong)l_ord[v_idx]) & out_mask) << (k * out_bits);
                    }
                    __global uchar* dst8 = out_buf + data_off + ((size_t)w << 3);
                    dst8[0] = (uchar)(packed >> 56);
                    dst8[1] = (uchar)(packed >> 48);
                    dst8[2] = (uchar)(packed >> 40);
                    dst8[3] = (uchar)(packed >> 32);
                    dst8[4] = (uchar)(packed >> 24);
                    dst8[5] = (uchar)(packed >> 16);
                    dst8[6] = (uchar)(packed >> 8);
                    dst8[7] = (uchar)(packed);
                }
            }

            const int bio_dst = data_off + (out_long_count << 3);
            for (int i = lid; i < bio_len; i += 256) {
                out_buf[bio_dst + i] = in_buf[bio_off + i];
            }
        }
        """;

    private GpuChunkWirePipeline() {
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
            GpuChunkWirePipeline::executeCpu
        );
    }

    public static int longCountForBits(final int bitsPerEntry) {
        if (bitsPerEntry <= 0) {
            return 0;
        }
        final int entriesPerLong = 64 / bitsPerEntry;
        return (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
    }

    public static int bitsPerEntryForPaletteSize(final int paletteSize) {
        if (paletteSize <= 1) {
            return 0;
        }
        if (paletteSize <= 16) {
            return 4;
        }
        if (paletteSize <= 32) {
            return 5;
        }
        if (paletteSize <= 64) {
            return 6;
        }
        if (paletteSize <= 128) {
            return 7;
        }
        if (paletteSize <= 256) {
            return 8;
        }
        throw new IllegalArgumentException("Palette size > 256 requires direct global palette: " + paletteSize);
    }

    /**
     * Compacts a legacy {@code 1,536}-byte 6-face border opacity halo into the {@code 192}-byte
     * bit-packed halo format ({@code 8x} less H2D DMA).
     */
    public static byte[] packHalo1536ToBits192(final byte[] halo1536) {
        Objects.requireNonNull(halo1536, "halo1536");
        if (halo1536.length != 6 * 256) {
            throw new IllegalArgumentException("Expected 1536 halo bytes, got " + halo1536.length);
        }
        final byte[] bits = new byte[COMPACT_HALO_BYTES];
        for (int face = 0; face < 6; face++) {
            final int srcBase = face * 256;
            final int dstBase = face * 32;
            for (int bit = 0; bit < 256; bit++) {
                if (halo1536[srcBase + bit] != 0) {
                    bits[dstBase + (bit >>> 3)] |= (byte) (1 << (bit & 7));
                }
            }
        }
        return bits;
    }

    /**
     * Builds an immutable {@link PalettedWireSectionInput} from already-paletted section data
     * (local palette global block-state IDs + {@code SimpleBitStorage} {@code long[]}), appending
     * any missing Anti-Xray replacement IDs to the wire palette header and upgrading
     * {@code outputBitsPerEntry} if needed. Returns {@code null} if the combined wire palette
     * exceeds {@value #MAX_LOCAL_PALETTE} entries (direct-palette sections spill to CPU).
     */
    public static @Nullable PalettedWireSectionInput fromPalettedSection(
        final short nonEmptyBlockCount,
        final short fluidCount,
        final int[] paletteGlobalIds,
        final int inputBitsPerEntry,
        final long[] packedInputLongs,
        final byte[] biomeTrailerBytes,
        final int engineMode,
        final boolean @Nullable [] hiddenOreMask,
        final boolean @Nullable [] opaqueMask,
        final byte @Nullable [] staticPathTypeLut,
        final int @Nullable [] replacementGlobalIds,
        final byte @Nullable [] borderHaloBits192,
        final boolean assumeBoundaryOpaque,
        final boolean emitPathType
    ) {
        Objects.requireNonNull(paletteGlobalIds, "paletteGlobalIds");
        Objects.requireNonNull(packedInputLongs, "packedInputLongs");
        Objects.requireNonNull(biomeTrailerBytes, "biomeTrailerBytes");
        if (paletteGlobalIds.length == 0 || paletteGlobalIds.length > MAX_LOCAL_PALETTE) {
            return null;
        }
        if (paletteGlobalIds.length == 1 || inputBitsPerEntry == 0) {
            final int onlyId = paletteGlobalIds[0];
            final byte[] wireHeader = encodeUniformWireHeader(nonEmptyBlockCount, fluidCount, onlyId);
            final byte[] flags = new byte[] { encodePaletteFlag(onlyId, opaqueMask, hiddenOreMask, staticPathTypeLut) };
            return new PalettedWireSectionInput(
                0,
                0,
                new long[0],
                flags,
                new byte[0],
                null,
                wireHeader,
                biomeTrailerBytes,
                MODE_CLEAN_WIRE,
                assumeBoundaryOpaque,
                emitPathType
            );
        }

        final int[] wirePalette = new int[MAX_LOCAL_PALETTE];
        int wirePaletteLen = paletteGlobalIds.length;
        System.arraycopy(paletteGlobalIds, 0, wirePalette, 0, wirePaletteLen);

        final byte[] replOrdinals;
        if (engineMode != MODE_CLEAN_WIRE && replacementGlobalIds != null && replacementGlobalIds.length > 0) {
            if (replacementGlobalIds.length > MAX_REPLACEMENTS) {
                return null;
            }
            replOrdinals = new byte[replacementGlobalIds.length];
            for (int r = 0; r < replacementGlobalIds.length; r++) {
                final int replId = replacementGlobalIds[r];
                int found = -1;
                for (int p = 0; p < wirePaletteLen; p++) {
                    if (wirePalette[p] == replId) {
                        found = p;
                        break;
                    }
                }
                if (found < 0) {
                    if (wirePaletteLen >= MAX_LOCAL_PALETTE) {
                        return null;
                    }
                    found = wirePaletteLen++;
                    wirePalette[found] = replId;
                }
                replOrdinals[r] = (byte) found;
            }
        } else {
            replOrdinals = new byte[0];
        }

        final int outBits = Math.max(inputBitsPerEntry, bitsPerEntryForPaletteSize(wirePaletteLen));
        final byte[] flags = new byte[wirePaletteLen];
        for (int p = 0; p < wirePaletteLen; p++) {
            flags[p] = encodePaletteFlag(wirePalette[p], opaqueMask, hiddenOreMask, staticPathTypeLut);
        }
        final byte[] wireHeader = encodeIndirectWireHeader(
            nonEmptyBlockCount,
            fluidCount,
            outBits,
            wirePalette,
            wirePaletteLen
        );
        return new PalettedWireSectionInput(
            inputBitsPerEntry,
            outBits,
            packedInputLongs,
            flags,
            replOrdinals,
            borderHaloBits192,
            wireHeader,
            biomeTrailerBytes,
            engineMode,
            assumeBoundaryOpaque,
            emitPathType
        );
    }

    /**
     * Zero-copy off-heap factory for clean {@code BLOCK_MODE_FLAT_BITPACK} {@code ActiveSlab}
     * sections ({@code flatBits} in {@code {1, 2, 3, 4, 8}}, {@code 2..256} palette entries),
     * avoiding intermediate Java heap {@code long[256]} extraction ({@code goldleaf-ADR-045}
     * ZCR-07, {@code S-001}, {@code S-002}, {@code S-004}).
     *
     * <p>The caller MUST keep the backing {@code ActiveSlab} pinned (e.g., via
     * {@code ChunkWireLease}) until the batch execution or {@link AsyncBatcher} job finishes.</p>
     */
    public static @Nullable PalettedWireSectionInput fromOffHeapFlatSection(
        final short nonEmptyBlockCount,
        final short fluidCount,
        final int[] paletteGlobalIds,
        final int flatBits,
        final MemorySegment offHeapFlatSegment,
        final byte[] biomeTrailerBytes,
        final int engineMode,
        final boolean @Nullable [] hiddenOreMask,
        final boolean @Nullable [] opaqueMask,
        final byte @Nullable [] staticPathTypeLut,
        final int @Nullable [] replacementGlobalIds,
        final byte @Nullable [] borderHaloBits192,
        final boolean assumeBoundaryOpaque,
        final boolean emitPathType
    ) {
        Objects.requireNonNull(paletteGlobalIds, "paletteGlobalIds");
        Objects.requireNonNull(offHeapFlatSegment, "offHeapFlatSegment");
        Objects.requireNonNull(biomeTrailerBytes, "biomeTrailerBytes");
        if (paletteGlobalIds.length == 0 || paletteGlobalIds.length > MAX_LOCAL_PALETTE) {
            return null;
        }
        if (paletteGlobalIds.length == 1) {
            final int onlyId = paletteGlobalIds[0];
            final byte[] wireHeader = encodeUniformWireHeader(nonEmptyBlockCount, fluidCount, onlyId);
            final byte[] flags = new byte[] { encodePaletteFlag(onlyId, opaqueMask, hiddenOreMask, staticPathTypeLut) };
            return new PalettedWireSectionInput(
                0,
                0,
                EMPTY_LONGS,
                null,
                0,
                flags,
                new byte[0],
                null,
                wireHeader,
                biomeTrailerBytes,
                MODE_CLEAN_WIRE,
                assumeBoundaryOpaque,
                emitPathType
            );
        }
        final int expectedBytes = expectedOffHeapFlatBytes(flatBits);
        if (expectedBytes <= 0 || offHeapFlatSegment.byteSize() < expectedBytes) {
            return null;
        }
        final int inputBitsPerEntry = flatBits == 8 ? 8 : 4;
        final int[] wirePalette = new int[MAX_LOCAL_PALETTE];
        int wirePaletteLen = paletteGlobalIds.length;
        System.arraycopy(paletteGlobalIds, 0, wirePalette, 0, wirePaletteLen);

        final byte[] replOrdinals;
        if (engineMode != MODE_CLEAN_WIRE && replacementGlobalIds != null && replacementGlobalIds.length > 0) {
            if (replacementGlobalIds.length > MAX_REPLACEMENTS) {
                return null;
            }
            replOrdinals = new byte[replacementGlobalIds.length];
            for (int r = 0; r < replacementGlobalIds.length; r++) {
                final int replId = replacementGlobalIds[r];
                int found = -1;
                for (int p = 0; p < wirePaletteLen; p++) {
                    if (wirePalette[p] == replId) {
                        found = p;
                        break;
                    }
                }
                if (found < 0) {
                    if (wirePaletteLen >= MAX_LOCAL_PALETTE) {
                        return null;
                    }
                    found = wirePaletteLen++;
                    wirePalette[found] = replId;
                }
                replOrdinals[r] = (byte) found;
            }
        } else {
            replOrdinals = new byte[0];
        }

        final int outBits = Math.max(inputBitsPerEntry, bitsPerEntryForPaletteSize(wirePaletteLen));
        final byte[] flags = new byte[wirePaletteLen];
        for (int p = 0; p < wirePaletteLen; p++) {
            flags[p] = encodePaletteFlag(wirePalette[p], opaqueMask, hiddenOreMask, staticPathTypeLut);
        }
        final byte[] wireHeader = encodeIndirectWireHeader(
            nonEmptyBlockCount,
            fluidCount,
            outBits,
            wirePalette,
            wirePaletteLen
        );
        return new PalettedWireSectionInput(
            inputBitsPerEntry,
            outBits,
            EMPTY_LONGS,
            offHeapFlatSegment,
            flatBits,
            flags,
            replOrdinals,
            borderHaloBits192,
            wireHeader,
            biomeTrailerBytes,
            engineMode,
            assumeBoundaryOpaque,
            emitPathType
        );
    }

    /**
     * Encodes the exact MC 26.3 indirect-palette section header bytes:
     * {@code short nonEmptyBlockCount | short fluidCount | byte bitsPerEntry | VarInt paletteLen | VarInt[] palette}.
     */
    public static byte[] encodeIndirectWireHeader(
        final short nonEmptyBlockCount,
        final short fluidCount,
        final int bitsPerEntry,
        final int[] paletteGlobalIds,
        final int paletteLen
    ) {
        int size = 4 + 1 + VarInt.getByteSize(paletteLen);
        for (int i = 0; i < paletteLen; i++) {
            size += VarInt.getByteSize(paletteGlobalIds[i]);
        }
        final byte[] out = new byte[size];
        int pos = 0;
        out[pos++] = (byte) (nonEmptyBlockCount >>> 8);
        out[pos++] = (byte) nonEmptyBlockCount;
        out[pos++] = (byte) (fluidCount >>> 8);
        out[pos++] = (byte) fluidCount;
        out[pos++] = (byte) bitsPerEntry;
        pos = writeVarInt(out, pos, paletteLen);
        for (int i = 0; i < paletteLen; i++) {
            pos = writeVarInt(out, pos, paletteGlobalIds[i]);
        }
        return out;
    }

    /**
     * Encodes the exact MC 26.3 single-value (uniform) section header bytes:
     * {@code short nonEmptyBlockCount | short fluidCount | byte 0 | VarInt singleStateId}.
     */
    public static byte[] encodeUniformWireHeader(
        final short nonEmptyBlockCount,
        final short fluidCount,
        final int singleStateId
    ) {
        final byte[] out = new byte[5 + VarInt.getByteSize(singleStateId)];
        out[0] = (byte) (nonEmptyBlockCount >>> 8);
        out[1] = (byte) nonEmptyBlockCount;
        out[2] = (byte) (fluidCount >>> 8);
        out[3] = (byte) fluidCount;
        out[4] = 0;
        writeVarInt(out, 5, singleStateId);
        return out;
    }

    private static int writeVarInt(final byte[] dst, int pos, int value) {
        while ((value & ~0x7F) != 0) {
            dst[pos++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        dst[pos++] = (byte) value;
        return pos;
    }

    private static byte encodePaletteFlag(
        final int globalId,
        final boolean @Nullable [] opaqueMask,
        final boolean @Nullable [] hiddenOreMask,
        final byte @Nullable [] staticPathTypeLut
    ) {
        int f = 0;
        if (opaqueMask != null && globalId >= 0 && globalId < opaqueMask.length && opaqueMask[globalId]) {
            f |= FLAG_OPAQUE;
        }
        if (hiddenOreMask != null && globalId >= 0 && globalId < hiddenOreMask.length && hiddenOreMask[globalId]) {
            f |= FLAG_HIDDEN_ORE;
        }
        final int pt = (staticPathTypeLut != null && globalId >= 0 && globalId < staticPathTypeLut.length)
            ? (staticPathTypeLut[globalId] & 0x0F)
            : (ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE & 0x0F);
        f |= (pt << 4);
        return (byte) f;
    }

    /**
     * Executes a batch of compact paletted sections through the fused GPU wire-packet kernel
     * under {@link GoldLeafWorkloadArbiter} {@code P2_STEADY_STATE_IO_NET}, spilling seamlessly to
     * bit-exact CPU encoding on sub-threshold batches, {@code P0}/{@code P1} preemption, or OpenCL
     * faults ({@code S-004}).
     */
    public static BatchOutcome executeBatch(
        final List<PalettedWireSectionInput> sections,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minBatchSections,
        final long nowNanos
    ) {
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(arbiter, "arbiter");
        final int count = sections.size();
        if (count == 0) {
            return new BatchOutcome(
                new byte[0][],
                new byte[0][],
                false,
                GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD,
                0L,
                0L
            );
        }

        final BatchLayout layout = computeLayout(sections);
        if (computeService == null
            || !computeService.isEnabled()
            || !computeService.isGpuAvailable()
            || count > MAX_SECTIONS_PER_BATCH
            || layout.inputBytes > DEFAULT_MAX_INPUT_BYTES
            || layout.outputBytes > DEFAULT_MAX_OUTPUT_BYTES) {
            return executeCpuFallback(sections, GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED);
        }

        final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            (long) layout.inputBytes + (long) layout.outputBytes,
            count,
            Math.max(1, minBatchSections),
            circuitBreaker,
            nowNanos
        );
        if (!admission.admittedGpu() || admission.lease() == null) {
            return executeCpuFallback(sections, admission.spillReason());
        }

        try (GoldLeafWorkloadArbiter.Lease ignoredLease = admission.lease();
             PinnedComputeBufferPool.Lease inLease = DMA_POOL.acquire(layout.inputBytes);
             PinnedComputeBufferPool.Lease outLease = DMA_POOL.acquire(layout.outputBytes)) {
            final ByteBuffer inBuf = inLease.buffer();
            final ByteBuffer outBuf = outLease.buffer();
            packInput(inBuf, sections, layout);
            final int[] params = new int[] { count };
            final ComputeService.ComputeKernelHandle handle = getOrOpenHandle(computeService);
            final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                inBuf,
                layout.inputBytes,
                outBuf,
                layout.outputBytes,
                params,
                count * WORKGROUP_SIZE,
                WORKGROUP_SIZE,
                false
            );
            final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(handle, req);
            final byte[][] wireOut = new byte[count][];
            final byte[][] ptOut = new byte[count][];
            final ByteBuffer dup = outBuf.duplicate();
            for (int s = 0; s < count; s++) {
                final int wLen = sections.get(s).wireByteLength();
                final byte[] secWire = new byte[wLen];
                dup.position(layout.outWireOff[s]);
                dup.get(secWire, 0, wLen);
                wireOut[s] = secWire;
                if (layout.outPtOff[s] >= 0) {
                    final byte[] pt = new byte[PATHTYPE_NIBBLE_BYTES];
                    dup.position(layout.outPtOff[s]);
                    dup.get(pt, 0, PATHTYPE_NIBBLE_BYTES);
                    ptOut[s] = pt;
                }
            }
            final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
            if (executedOnGpu) {
                TOTAL_GPU_SECTIONS.addAndGet(count);
                if (circuitBreaker != null) {
                    circuitBreaker.recordSuccess();
                }
                return new BatchOutcome(
                    wireOut,
                    ptOut,
                    true,
                    GoldLeafWorkloadArbiter.SpillReason.NONE,
                    res.computeNanos(),
                    res.readbackNanos()
                );
            }
            TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(count);
            return new BatchOutcome(
                wireOut,
                ptOut,
                false,
                GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN,
                res.computeNanos(),
                res.readbackNanos()
            );
        } catch (final Throwable gpuErr) {
            LOGGER.warn(
                "[GoldLeaf-GpuWirePipe S-004] OpenCL fused chunk wire batch failed for {} sections; falling back to CPU",
                count,
                gpuErr
            );
            if (circuitBreaker != null) {
                circuitBreaker.recordFailure(
                    gpuErr.getMessage() != null ? gpuErr.getMessage() : "gpu_wire_pipe_err",
                    gpuErr
                );
            }
            return executeCpuFallback(sections, GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN);
        }
    }

    /**
     * Executes a multi-chunk wave in a single GPU dispatch and returns one contiguous ready-to-send
     * MC 26.3 {@code byte[]} per chunk directly sliced from the pinned DMA readback slab.
     */
    public static List<ChunkWireResult> executeChunksBatch(
        final List<List<PalettedWireSectionInput>> chunkSectionsList,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minBatchSections,
        final long nowNanos
    ) {
        return executeChunksBatch(
            chunkSectionsList,
            null,
            computeService,
            arbiter,
            circuitBreaker,
            minBatchSections,
            nowNanos
        );
    }

    /**
     * Multi-chunk wave execution with optional per-chunk pooled direct Netty {@link ByteBuf}
     * readback directly from {@link #DMA_POOL} ({@code goldleaf-ADR-045} ZCR-06/ZCR-07,
     * {@code S-002}).
     */
    public static List<ChunkWireResult> executeChunksBatch(
        final List<List<PalettedWireSectionInput>> chunkSectionsList,
        final boolean @Nullable [] preferDirectPerChunk,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final int minBatchSections,
        final long nowNanos
    ) {
        Objects.requireNonNull(chunkSectionsList, "chunkSectionsList");
        Objects.requireNonNull(arbiter, "arbiter");
        if (chunkSectionsList.isEmpty()) {
            return List.of();
        }
        int totalSections = 0;
        for (final List<PalettedWireSectionInput> ch : chunkSectionsList) {
            totalSections += ch.size();
        }
        final List<PalettedWireSectionInput> flat = new ArrayList<>(totalSections);
        for (final List<PalettedWireSectionInput> ch : chunkSectionsList) {
            flat.addAll(ch);
        }
        if (flat.isEmpty()) {
            final List<ChunkWireResult> empty = new ArrayList<>(chunkSectionsList.size());
            for (int i = 0; i < chunkSectionsList.size(); i++) {
                empty.add(new ChunkWireResult(
                    new byte[0],
                    new byte[0][],
                    false,
                    GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD,
                    0L
                ));
            }
            return empty;
        }

        final BatchLayout layout = computeLayout(flat);
        final boolean canTryGpu = computeService != null
            && computeService.isEnabled()
            && computeService.isGpuAvailable()
            && totalSections <= MAX_SECTIONS_PER_BATCH
            && layout.inputBytes <= DEFAULT_MAX_INPUT_BYTES
            && layout.outputBytes <= DEFAULT_MAX_OUTPUT_BYTES;

        GoldLeafWorkloadArbiter.SpillReason spillReason = GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED;
        if (canTryGpu) {
            final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
                (long) layout.inputBytes + (long) layout.outputBytes,
                totalSections,
                Math.max(1, minBatchSections),
                circuitBreaker,
                nowNanos
            );
            spillReason = admission.spillReason();
            if (admission.admittedGpu() && admission.lease() != null) {
                final List<ChunkWireResult> results = new ArrayList<>(chunkSectionsList.size());
                boolean resultsHandedOff = false;
                try (GoldLeafWorkloadArbiter.Lease ignoredLease = admission.lease();
                     PinnedComputeBufferPool.Lease inLease = DMA_POOL.acquire(layout.inputBytes);
                     PinnedComputeBufferPool.Lease outLease = DMA_POOL.acquire(layout.outputBytes)) {
                    final ByteBuffer inBuf = inLease.buffer();
                    final ByteBuffer outBuf = outLease.buffer();
                    packInput(inBuf, flat, layout);
                    final ComputeService.ComputeKernelHandle handle = getOrOpenHandle(computeService);
                    final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                        inBuf,
                        layout.inputBytes,
                        outBuf,
                        layout.outputBytes,
                        new int[] { totalSections },
                        totalSections * WORKGROUP_SIZE,
                        WORKGROUP_SIZE,
                        false
                    );
                    final ComputeService.DispatchResult res = computeService.dispatchPreAdmittedSync(handle, req);
                    final boolean executedOnGpu = res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU;
                    if (executedOnGpu) {
                        TOTAL_GPU_SECTIONS.addAndGet(totalSections);
                        if (circuitBreaker != null) {
                            circuitBreaker.recordSuccess();
                        }
                    } else {
                        TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(totalSections);
                    }
                    final ByteBuffer dup = outBuf.duplicate();
                    final MemorySegment outSeg = MemorySegment.ofBuffer(outBuf);
                    int cursor = 0;
                    for (int cIdx = 0; cIdx < chunkSectionsList.size(); cIdx++) {
                        final List<PalettedWireSectionInput> ch = chunkSectionsList.get(cIdx);
                        final int chSecCount = ch.size();
                        if (chSecCount == 0) {
                            results.add(new ChunkWireResult(
                                new byte[0],
                                new byte[0][],
                                executedOnGpu,
                                executedOnGpu
                                    ? GoldLeafWorkloadArbiter.SpillReason.NONE
                                    : GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN,
                                0L
                            ));
                            continue;
                        }
                        // Because computeLayout places sections contiguously in wire order, one single
                        // bulk DMA read extracts the entire ready-to-send chunk wire packet.
                        final int chunkWireStart = layout.outWireOff[cursor];
                        int chunkWireLen = 0;
                        final byte[][] ptNibbles = new byte[chSecCount][];
                        for (int i = 0; i < chSecCount; i++) {
                            final int flatIdx = cursor + i;
                            chunkWireLen += flat.get(flatIdx).wireByteLength();
                            if (layout.outPtOff[flatIdx] >= 0) {
                                final byte[] pt = new byte[PATHTYPE_NIBBLE_BYTES];
                                dup.position(layout.outPtOff[flatIdx]);
                                dup.get(pt, 0, PATHTYPE_NIBBLE_BYTES);
                                ptNibbles[i] = pt;
                            }
                        }
                        final boolean wantDirect = preferDirectPerChunk != null
                            && cIdx < preferDirectPerChunk.length
                            && preferDirectPerChunk[cIdx];
                        if (wantDirect) {
                            final ByteBuf directOut = PooledByteBufAllocator.DEFAULT.directBuffer(chunkWireLen, chunkWireLen);
                            try {
                                if (chunkWireLen > 0) {
                                    if (directOut.hasMemoryAddress()) {
                                        final MemorySegment dstSeg = MemorySegment.ofAddress(directOut.memoryAddress())
                                            .reinterpret(chunkWireLen);
                                        MemorySegment.copy(outSeg, chunkWireStart, dstSeg, 0L, chunkWireLen);
                                        directOut.writerIndex(chunkWireLen);
                                    } else {
                                        final ByteBuffer slice = outBuf.duplicate();
                                        slice.position(chunkWireStart).limit(chunkWireStart + chunkWireLen);
                                        directOut.writeBytes(slice);
                                    }
                                }
                            } catch (final Throwable copyErr) {
                                ReferenceCountUtil.safeRelease(directOut);
                                throw copyErr;
                            }
                            results.add(new ChunkWireResult(
                                null,
                                directOut,
                                ptNibbles,
                                executedOnGpu,
                                executedOnGpu
                                    ? GoldLeafWorkloadArbiter.SpillReason.NONE
                                    : GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN,
                                0L
                            ));
                        } else {
                            final byte[] chunkWire = new byte[chunkWireLen];
                            dup.position(chunkWireStart);
                            dup.get(chunkWire, 0, chunkWireLen);
                            results.add(new ChunkWireResult(
                                chunkWire,
                                ptNibbles,
                                executedOnGpu,
                                executedOnGpu
                                    ? GoldLeafWorkloadArbiter.SpillReason.NONE
                                    : GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN,
                                0L
                            ));
                        }
                        cursor += chSecCount;
                    }
                    resultsHandedOff = true;
                    return results;
                } catch (final Throwable gpuErr) {
                    if (!resultsHandedOff) {
                        for (final ChunkWireResult partial : results) {
                            partial.releaseDirectWireBuffer();
                        }
                    }
                    LOGGER.warn(
                        "[GoldLeaf-GpuWirePipe S-004] OpenCL multi-chunk wire batch failed for {} sections; falling back to CPU",
                        totalSections,
                        gpuErr
                    );
                    if (circuitBreaker != null) {
                        circuitBreaker.recordFailure(
                            gpuErr.getMessage() != null ? gpuErr.getMessage() : "gpu_wire_chunks_err",
                            gpuErr
                        );
                    }
                    spillReason = GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN;
                }
            }
        }

        // Bit-exact CPU fallback per chunk.
        final List<ChunkWireResult> fallbackResults = new ArrayList<>(chunkSectionsList.size());
        boolean fallbackHandedOff = false;
        try {
            for (int cIdx = 0; cIdx < chunkSectionsList.size(); cIdx++) {
                final List<PalettedWireSectionInput> ch = chunkSectionsList.get(cIdx);
                int totalWire = 0;
                for (final PalettedWireSectionInput sec : ch) {
                    totalWire += sec.wireByteLength();
                }
                final byte[] chunkWire = new byte[totalWire];
                final byte[][] ptNibbles = new byte[ch.size()][];
                int off = 0;
                for (int i = 0; i < ch.size(); i++) {
                    final PalettedWireSectionInput sec = ch.get(i);
                    final byte[] pt = sec.emitPathType() ? new byte[PATHTYPE_NIBBLE_BYTES] : null;
                    encodeSingleSectionCpu(sec, chunkWire, off, pt);
                    off += sec.wireByteLength();
                    ptNibbles[i] = pt;
                }
                final boolean wantDirect = preferDirectPerChunk != null
                    && cIdx < preferDirectPerChunk.length
                    && preferDirectPerChunk[cIdx];
                if (wantDirect) {
                    final ByteBuf directOut = PooledByteBufAllocator.DEFAULT.directBuffer(totalWire, totalWire);
                    try {
                        directOut.writeBytes(chunkWire);
                    } catch (final Throwable copyErr) {
                        ReferenceCountUtil.safeRelease(directOut);
                        throw copyErr;
                    }
                    fallbackResults.add(new ChunkWireResult(null, directOut, ptNibbles, false, spillReason, 0L));
                } else {
                    fallbackResults.add(new ChunkWireResult(chunkWire, ptNibbles, false, spillReason, 0L));
                }
            }
            TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(totalSections);
            fallbackHandedOff = true;
            return fallbackResults;
        } finally {
            if (!fallbackHandedOff) {
                for (final ChunkWireResult partial : fallbackResults) {
                    partial.releaseDirectWireBuffer();
                }
            }
        }
    }

    /**
     * Bit-exact CPU reference implementation matching {@link #OPENCL_SOURCE} byte-for-byte.
     */
    public static void encodeSingleSectionCpu(
        final PalettedWireSectionInput sec,
        final byte[] outWire,
        final int outWireOff,
        final byte @Nullable [] outPathType2048
    ) {
        System.arraycopy(sec.wireHeaderBytes(), 0, outWire, outWireOff, sec.wireHeaderBytes().length);
        if (sec.inputBitsPerEntry() == 0 || sec.outputBitsPerEntry() == 0) {
            System.arraycopy(
                sec.biomeTrailerBytes(),
                0,
                outWire,
                outWireOff + sec.wireHeaderBytes().length,
                sec.biomeTrailerBytes().length
            );
            if (outPathType2048 != null) {
                final int pt = sec.paletteFlags().length > 0
                    ? ((sec.paletteFlags()[0] >>> 4) & 0x0F)
                    : (ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE & 0x0F);
                Arrays.fill(outPathType2048, (byte) (pt | (pt << 4)));
            }
            return;
        }

        final byte[] ords = new byte[SECTION_VOXELS];
        final short[] opaqueRows = new short[256];
        final byte[] flags = sec.paletteFlags();
        final long[] inLongs = sec.packedInputLongs();
        final MemorySegment offHeapSeg = sec.offHeapFlatSegment();
        final int offHeapBits = sec.offHeapFlatBits();
        final int inBits = sec.inputBitsPerEntry();

        if (inBits == 4) {
            for (int row = 0; row < 256; row++) {
                long w = offHeapSeg != null
                    ? readOffHeapFlatAs4BitWord(offHeapSeg, offHeapBits, row)
                    : inLongs[row];
                final int rowBase = row << 4;
                int rowMask = 0;
                for (int x = 0; x < 16; x++) {
                    final int ord = (int) (w & 0x0FL);
                    w >>>= 4;
                    ords[rowBase + x] = (byte) ord;
                    final byte fl = ord < flags.length ? flags[ord] : (byte) 0xF0;
                    if ((fl & FLAG_OPAQUE) != 0) {
                        rowMask |= (1 << x);
                    }
                }
                opaqueRows[row] = (short) rowMask;
            }
        } else if (offHeapSeg != null && offHeapBits == 8) {
            for (int row = 0; row < 256; row++) {
                final int rowBase = row << 4;
                int rowMask = 0;
                for (int x = 0; x < 16; x++) {
                    final int idx = rowBase + x;
                    final int ord = Byte.toUnsignedInt(offHeapSeg.get(ValueLayout.JAVA_BYTE, idx));
                    ords[idx] = (byte) ord;
                    final byte fl = ord < flags.length ? flags[ord] : (byte) 0xF0;
                    if ((fl & FLAG_OPAQUE) != 0) {
                        rowMask |= (1 << x);
                    }
                }
                opaqueRows[row] = (short) rowMask;
            }
        } else {
            final int epl = 64 / inBits;
            final long mask = (1L << inBits) - 1L;
            for (int row = 0; row < 256; row++) {
                final int rowBase = row << 4;
                int rowMask = 0;
                for (int x = 0; x < 16; x++) {
                    final int idx = rowBase + x;
                    final int wIdx = idx / epl;
                    final int slot = idx - (wIdx * epl);
                    final int ord = (int) ((inLongs[wIdx] >>> (slot * inBits)) & mask);
                    ords[idx] = (byte) ord;
                    final byte fl = ord < flags.length ? flags[ord] : (byte) 0xF0;
                    if ((fl & FLAG_OPAQUE) != 0) {
                        rowMask |= (1 << x);
                    }
                }
                opaqueRows[row] = (short) rowMask;
            }
        }

        if (outPathType2048 != null) {
            for (int b = 0; b < PATHTYPE_NIBBLE_BYTES; b++) {
                final int o0 = ords[b << 1] & 0xFF;
                final int o1 = ords[(b << 1) | 1] & 0xFF;
                final int p0 = (o0 < flags.length ? (flags[o0] >>> 4) : 15) & 0x0F;
                final int p1 = (o1 < flags.length ? (flags[o1] >>> 4) : 15) & 0x0F;
                outPathType2048[b] = (byte) (p0 | (p1 << 4));
            }
        }

        final int mode = sec.engineMode();
        final byte[] repl = sec.replacementOrdinals();
        if (mode != MODE_CLEAN_WIRE && repl.length > 0) {
            final byte[] halo = sec.borderHaloBits192();
            final boolean useHalo = halo != null;
            final int bndBit = sec.assumeBoundaryOpaque() ? 1 : 0;
            final int bndRow = sec.assumeBoundaryOpaque() ? 0xFFFF : 0;
            final byte targetBit = mode == MODE_ANTIXRAY_1 ? FLAG_HIDDEN_ORE : FLAG_OPAQUE;

            for (int row = 0; row < 256; row++) {
                final int y = row >>> 4;
                final int z = row & 15;
                final int rowOp = opaqueRows[row] & 0xFFFF;
                final int negX = useHalo ? readHaloBit(halo, 0, row) : bndBit;
                final int posX = useHalo ? readHaloBit(halo, 1, row) : bndBit;
                final int leftOk = ((rowOp << 1) | negX) & 0xFFFF;
                final int rightOk = ((rowOp >>> 1) | (posX << 15)) & 0xFFFF;
                final int downOk = y > 0
                    ? (opaqueRows[((y - 1) << 4) | z] & 0xFFFF)
                    : (useHalo ? readHaloU16Le(halo, 2 * 32 + (z << 1)) : bndRow);
                final int upOk = y < 15
                    ? (opaqueRows[((y + 1) << 4) | z] & 0xFFFF)
                    : (useHalo ? readHaloU16Le(halo, 3 * 32 + (z << 1)) : bndRow);
                final int northOk = z > 0
                    ? (opaqueRows[(y << 4) | (z - 1)] & 0xFFFF)
                    : (useHalo ? readHaloU16Le(halo, 4 * 32 + (y << 1)) : bndRow);
                final int southOk = z < 15
                    ? (opaqueRows[(y << 4) | (z + 1)] & 0xFFFF)
                    : (useHalo ? readHaloU16Le(halo, 5 * 32 + (y << 1)) : bndRow);

                final int all6 = leftOk & rightOk & downOk & upOk & northOk & southOk;
                if (all6 == 0) {
                    continue;
                }
                final int rowBase = row << 4;
                for (int x = 0; x < 16; x++) {
                    if (((all6 >>> x) & 1) == 0) {
                        continue;
                    }
                    final int idx = rowBase + x;
                    final int ord = ords[idx] & 0xFF;
                    final byte fl = ord < flags.length ? flags[ord] : 0;
                    if ((fl & targetBit) != 0) {
                        if (mode == MODE_ANTIXRAY_1) {
                            ords[idx] = repl[0];
                        } else {
                            final int hash = (idx * 0x9E3779B9) ^ (x * 31 + y * 17 + z * 13);
                            ords[idx] = repl[Math.floorMod(hash, repl.length)];
                        }
                    }
                }
            }
        }

        final int outBits = sec.outputBitsPerEntry();
        final int outEpl = 64 / outBits;
        final int outLongCount = (SECTION_VOXELS + outEpl - 1) / outEpl;
        final int dataOff = outWireOff + sec.wireHeaderBytes().length;
        final long outMask = (1L << outBits) - 1L;
        for (int w = 0; w < outLongCount; w++) {
            final int baseIdx = w * outEpl;
            long packed = 0L;
            for (int k = 0; k < outEpl; k++) {
                final int vIdx = baseIdx + k;
                if (vIdx >= SECTION_VOXELS) {
                    break;
                }
                packed |= ((ords[vIdx] & 0xFFL) & outMask) << (k * outBits);
            }
            writeLongBe(outWire, dataOff + (w << 3), packed);
        }
        System.arraycopy(
            sec.biomeTrailerBytes(),
            0,
            outWire,
            dataOff + (outLongCount << 3),
            sec.biomeTrailerBytes().length
        );
    }

    /**
     * CPU fallback matching {@link ComputeService.CpuFallbackKernel} ABI directly on the packed
     * input/output {@link ByteBuffer}s.
     */
    public static void executeCpu(
        final ByteBuffer input,
        final @Nullable ByteBuffer state,
        final ByteBuffer output,
        final int[] params,
        final int globalWork
    ) {
        if (params.length < 1 || globalWork <= 0) {
            return;
        }
        final int count = params[0];
        final ByteBuffer inLe = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int s = 0; s < count; s++) {
            final int dOff = s * DESC_BYTES;
            final int inBits = inLe.getInt(dOff);
            final int outBits = inLe.getInt(dOff + 4);
            final int inLongsOff = inLe.getInt(dOff + 8);
            final int flagsOff = inLe.getInt(dOff + 12);
            final int flagsLen = inLe.getInt(dOff + 16);
            final int replOff = inLe.getInt(dOff + 20);
            final int replLen = inLe.getInt(dOff + 24);
            final int haloOff = inLe.getInt(dOff + 28);
            final int hdrOff = inLe.getInt(dOff + 32);
            final int hdrLen = inLe.getInt(dOff + 36);
            final int bioOff = inLe.getInt(dOff + 40);
            final int bioLen = inLe.getInt(dOff + 44);
            final int outWireOff = inLe.getInt(dOff + 48);
            final int outPtOff = inLe.getInt(dOff + 52);
            final int mode = inLe.getInt(dOff + 56);
            final boolean assumeOpaque = inLe.getInt(dOff + 60) != 0;

            final long[] inLongs = new long[inBits == 0 ? 0 : longCountForBits(inBits)];
            for (int w = 0; w < inLongs.length; w++) {
                inLongs[w] = inLe.getLong(inLongsOff + (w << 3));
            }
            final byte[] flags = new byte[flagsLen];
            inLe.position(flagsOff);
            inLe.get(flags);
            final byte[] repl = new byte[replLen];
            inLe.position(replOff);
            inLe.get(repl);
            byte[] halo = null;
            if (haloOff >= 0) {
                halo = new byte[COMPACT_HALO_BYTES];
                inLe.position(haloOff);
                inLe.get(halo);
            }
            final byte[] hdr = new byte[hdrLen];
            inLe.position(hdrOff);
            inLe.get(hdr);
            final byte[] bio = new byte[bioLen];
            inLe.position(bioOff);
            inLe.get(bio);

            final PalettedWireSectionInput sec = new PalettedWireSectionInput(
                inBits, outBits, inLongs, flags, repl, halo, hdr, bio, mode, assumeOpaque, outPtOff >= 0
            );
            final byte[] wire = new byte[sec.wireByteLength()];
            final byte[] pt = outPtOff >= 0 ? new byte[PATHTYPE_NIBBLE_BYTES] : null;
            encodeSingleSectionCpu(sec, wire, 0, pt);
            final ByteBuffer outDup = output.duplicate();
            outDup.position(outWireOff);
            outDup.put(wire);
            if (pt != null) {
                outDup.position(outPtOff);
                outDup.put(pt);
            }
        }
    }

    private static BatchOutcome executeCpuFallback(
        final List<PalettedWireSectionInput> sections,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final int count = sections.size();
        final byte[][] wire = new byte[count][];
        final byte[][] pt = new byte[count][];
        for (int s = 0; s < count; s++) {
            final PalettedWireSectionInput sec = sections.get(s);
            wire[s] = new byte[sec.wireByteLength()];
            pt[s] = sec.emitPathType() ? new byte[PATHTYPE_NIBBLE_BYTES] : null;
            encodeSingleSectionCpu(sec, wire[s], 0, pt[s]);
        }
        TOTAL_CPU_FALLBACK_SECTIONS.addAndGet(count);
        return new BatchOutcome(wire, pt, false, reason, 0L, 0L);
    }

    private static final class BatchLayout {
        final int[] inLongsOff;
        final int[] flagsOff;
        final int[] replOff;
        final int[] haloOff;
        final int[] hdrOff;
        final int[] bioOff;
        final int[] outWireOff;
        final int[] outPtOff;
        final int inputBytes;
        final int outputBytes;

        private BatchLayout(
            final int[] inLongsOff,
            final int[] flagsOff,
            final int[] replOff,
            final int[] haloOff,
            final int[] hdrOff,
            final int[] bioOff,
            final int[] outWireOff,
            final int[] outPtOff,
            final int inputBytes,
            final int outputBytes
        ) {
            this.inLongsOff = inLongsOff;
            this.flagsOff = flagsOff;
            this.replOff = replOff;
            this.haloOff = haloOff;
            this.hdrOff = hdrOff;
            this.bioOff = bioOff;
            this.outWireOff = outWireOff;
            this.outPtOff = outPtOff;
            this.inputBytes = inputBytes;
            this.outputBytes = outputBytes;
        }
    }

    private static BatchLayout computeLayout(final List<PalettedWireSectionInput> sections) {
        final int n = sections.size();
        final int[] inLongsOff = new int[n];
        final int[] flagsOff = new int[n];
        final int[] replOff = new int[n];
        final int[] haloOff = new int[n];
        final int[] hdrOff = new int[n];
        final int[] bioOff = new int[n];
        final int[] outWireOff = new int[n];
        final int[] outPtOff = new int[n];

        int inCursor = n * DESC_BYTES;
        // Pack 8-byte aligned packed long arrays first for bulk DMA copy & aligned GPU loads.
        for (int s = 0; s < n; s++) {
            final PalettedWireSectionInput sec = sections.get(s);
            final int inLongCount = sec.inputLongCount();
            if (inLongCount > 0) {
                inCursor = (inCursor + 7) & ~7;
                inLongsOff[s] = inCursor;
                inCursor += inLongCount * Long.BYTES;
            } else {
                inLongsOff[s] = 0;
            }
        }
        // Pack compact metadata byte arrays (flags, replacement ordinals, 192B halo, wire header, biomes).
        for (int s = 0; s < n; s++) {
            final PalettedWireSectionInput sec = sections.get(s);
            flagsOff[s] = inCursor;
            inCursor += sec.paletteFlags().length;

            replOff[s] = inCursor;
            inCursor += sec.replacementOrdinals().length;

            if (sec.borderHaloBits192() != null) {
                haloOff[s] = inCursor;
                inCursor += COMPACT_HALO_BYTES;
            } else {
                haloOff[s] = -1;
            }

            hdrOff[s] = inCursor;
            inCursor += sec.wireHeaderBytes().length;

            bioOff[s] = inCursor;
            inCursor += sec.biomeTrailerBytes().length;
        }
        inCursor = Math.max(64, (inCursor + 7) & ~7);

        // Output layout: contiguous MC 26.3 wire bytes first (so whole chunks slice in 1 bulk get()),
        // followed by optional 2,048-byte PathType nibble tables.
        int outCursor = 0;
        for (int s = 0; s < n; s++) {
            outWireOff[s] = outCursor;
            outCursor += sections.get(s).wireByteLength();
        }
        for (int s = 0; s < n; s++) {
            if (sections.get(s).emitPathType()) {
                outPtOff[s] = outCursor;
                outCursor += PATHTYPE_NIBBLE_BYTES;
            } else {
                outPtOff[s] = -1;
            }
        }
        outCursor = Math.max(64, (outCursor + 7) & ~7);

        return new BatchLayout(
            inLongsOff, flagsOff, replOff, haloOff, hdrOff, bioOff, outWireOff, outPtOff, inCursor, outCursor
        );
    }

    private static void packInput(
        final ByteBuffer inBuf,
        final List<PalettedWireSectionInput> sections,
        final BatchLayout layout
    ) {
        final int n = sections.size();
        final ByteBuffer dup = inBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        dup.clear();
        for (int s = 0; s < n; s++) {
            final PalettedWireSectionInput sec = sections.get(s);
            dup.putInt(sec.inputBitsPerEntry());
            dup.putInt(sec.outputBitsPerEntry());
            dup.putInt(layout.inLongsOff[s]);
            dup.putInt(layout.flagsOff[s]);
            dup.putInt(sec.paletteFlags().length);
            dup.putInt(layout.replOff[s]);
            dup.putInt(sec.replacementOrdinals().length);
            dup.putInt(layout.haloOff[s]);
            dup.putInt(layout.hdrOff[s]);
            dup.putInt(sec.wireHeaderBytes().length);
            dup.putInt(layout.bioOff[s]);
            dup.putInt(sec.biomeTrailerBytes().length);
            dup.putInt(layout.outWireOff[s]);
            dup.putInt(layout.outPtOff[s]);
            dup.putInt(sec.engineMode());
            dup.putInt(sec.assumeBoundaryOpaque() ? 1 : 0);
        }
        final MemorySegment dstSeg = MemorySegment.ofBuffer(inBuf);
        for (int s = 0; s < n; s++) {
            final PalettedWireSectionInput sec = sections.get(s);
            final MemorySegment offHeapSeg = sec.offHeapFlatSegment();
            if (offHeapSeg != null) {
                copyOffHeapFlatToDma(offHeapSeg, sec.offHeapFlatBits(), dstSeg, layout.inLongsOff[s]);
            } else {
                final long[] longs = sec.packedInputLongs();
                if (longs.length > 0) {
                    dup.position(layout.inLongsOff[s]);
                    final LongBuffer lb = dup.asLongBuffer();
                    lb.put(longs);
                }
            }
        }
        for (int s = 0; s < n; s++) {
            final PalettedWireSectionInput sec = sections.get(s);
            dup.position(layout.flagsOff[s]);
            dup.put(sec.paletteFlags());
            if (sec.replacementOrdinals().length > 0) {
                dup.position(layout.replOff[s]);
                dup.put(sec.replacementOrdinals());
            }
            if (sec.borderHaloBits192() != null) {
                dup.position(layout.haloOff[s]);
                dup.put(sec.borderHaloBits192());
            }
            dup.position(layout.hdrOff[s]);
            dup.put(sec.wireHeaderBytes());
            dup.position(layout.bioOff[s]);
            dup.put(sec.biomeTrailerBytes());
        }
        inBuf.position(0).limit(layout.inputBytes);
    }

    private static void copyOffHeapFlatToDma(
        final MemorySegment srcSeg,
        final int flatBits,
        final MemorySegment dstSeg,
        final long dstByteOff
    ) {
        if (flatBits == 4) {
            MemorySegment.copy(srcSeg, 0L, dstSeg, dstByteOff, 2048L);
            return;
        }
        if (flatBits == 8) {
            MemorySegment.copy(srcSeg, 0L, dstSeg, dstByteOff, 4096L);
            return;
        }
        if (flatBits == 2) {
            for (int w = 0; w < 256; w++) {
                final long spread = CompactSectionWritebackApplier.spread2To4(srcSeg.get(INT_LE, (long) w << 2));
                dstSeg.set(LONG_LE, dstByteOff + ((long) w << 3), spread);
            }
            return;
        }
        if (flatBits == 1) {
            for (int w = 0; w < 256; w++) {
                final int bits16 = Short.toUnsignedInt(srcSeg.get(SHORT_LE, (long) w << 1));
                dstSeg.set(LONG_LE, dstByteOff + ((long) w << 3), spread1To4(bits16));
            }
            return;
        }
        if (flatBits == 3) {
            for (int w = 0; w < 256; w++) {
                dstSeg.set(LONG_LE, dstByteOff + ((long) w << 3), readOffHeapFlat3BitRowAs4BitWord(srcSeg, w));
            }
            return;
        }
        throw new IllegalArgumentException("Unsupported off-heap flatBits: " + flatBits);
    }

    private static long readOffHeapFlatAs4BitWord(final MemorySegment srcSeg, final int flatBits, final int row) {
        return switch (flatBits) {
            case 4 -> srcSeg.get(LONG_LE, (long) row << 3);
            case 2 -> CompactSectionWritebackApplier.spread2To4(srcSeg.get(INT_LE, (long) row << 2));
            case 1 -> spread1To4(Short.toUnsignedInt(srcSeg.get(SHORT_LE, (long) row << 1)));
            case 3 -> readOffHeapFlat3BitRowAs4BitWord(srcSeg, row);
            default -> throw new IllegalArgumentException("Unsupported off-heap 4-bit source flatBits: " + flatBits);
        };
    }

    private static long spread1To4(final int bits16) {
        long acc = 0L;
        for (int i = 0; i < 16; i++) {
            if (((bits16 >>> i) & 1) != 0) {
                acc |= (1L << (i << 2));
            }
        }
        return acc;
    }

    private static long readOffHeapFlat3BitRowAs4BitWord(final MemorySegment srcSeg, final int row) {
        final int rowBitBase = row * 48;
        long acc = 0L;
        for (int px = 0; px < 16; px++) {
            final int bitPos = rowBitBase + px * 3;
            final int byteIdx = bitPos >>> 3;
            final int shift = bitPos & 7;
            int raw = Byte.toUnsignedInt(srcSeg.get(ValueLayout.JAVA_BYTE, byteIdx)) >>> shift;
            if (shift + 3 > 8 && byteIdx + 1 < 1536) {
                raw |= Byte.toUnsignedInt(srcSeg.get(ValueLayout.JAVA_BYTE, byteIdx + 1)) << (8 - shift);
            }
            acc |= ((long) (raw & 7)) << (px << 2);
        }
        return acc;
    }

    private static int readHaloBit(final byte[] halo, final int face, final int bitIdx) {
        return (halo[face * 32 + (bitIdx >>> 3)] >>> (bitIdx & 7)) & 1;
    }

    private static int readHaloU16Le(final byte[] halo, final int off) {
        return (halo[off] & 0xFF) | ((halo[off + 1] & 0xFF) << 8);
    }

    private static void writeLongBe(final byte[] dst, final int off, final long v) {
        dst[off] = (byte) (v >>> 56);
        dst[off + 1] = (byte) (v >>> 48);
        dst[off + 2] = (byte) (v >>> 40);
        dst[off + 3] = (byte) (v >>> 32);
        dst[off + 4] = (byte) (v >>> 24);
        dst[off + 5] = (byte) (v >>> 16);
        dst[off + 6] = (byte) (v >>> 8);
        dst[off + 7] = (byte) v;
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
        DMA_POOL.drainAll();
    }

    public static long totalGpuSections() {
        return TOTAL_GPU_SECTIONS.get();
    }

    public static long totalCpuFallbackSections() {
        return TOTAL_CPU_FALLBACK_SECTIONS.get();
    }

    public static long totalAsyncChunksCompleted() {
        return TOTAL_ASYNC_CHUNKS_COMPLETED.get();
    }

    /**
     * Fire-and-forget coalescing micro-batcher ("send and forget" GPU packet pipeline).
     *
     * <p>Region tick threads call {@link #submit(ChunkWireJob)} and return immediately without
     * waiting on GPU/CPU encoding ({@code F-001}, {@code S-005}). A dedicated daemon thread
     * coalesces incoming chunks over a {@code 1–2 ms} window (or flushes immediately once
     * {@code minBatchSections} accumulate), dispatches one GPU wave, and invokes each job's
     * completion callback to publish the wire buffer and flush Netty.</p>
     */
    public static final class AsyncBatcher implements AutoCloseable {

        private final @Nullable GoldLeafComputeServiceImpl computeService;
        private final GoldLeafWorkloadArbiter arbiter;
        private final @Nullable OpenClFailureCircuitBreaker circuitBreaker;
        private final int minBatchSections;
        private final long batchWindowNanos;
        private final ConcurrentLinkedQueue<ChunkWireJob> queue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger queuedSections = new AtomicInteger();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicLong wavesDispatched = new AtomicLong();
        private final AtomicLong gpuWavesDispatched = new AtomicLong();
        private final Thread worker;

        public AsyncBatcher(
            final @Nullable GoldLeafComputeServiceImpl computeService,
            final GoldLeafWorkloadArbiter arbiter,
            final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
            final int minBatchSections,
            final long batchWindowNanos
        ) {
            this.computeService = computeService;
            this.arbiter = Objects.requireNonNull(arbiter, "arbiter");
            this.circuitBreaker = circuitBreaker;
            this.minBatchSections = Math.max(1, minBatchSections);
            this.batchWindowNanos = Math.max(100_000L, batchWindowNanos);
            this.worker = new Thread(this::runLoop, "GoldLeaf-GpuWirePipe");
            this.worker.setDaemon(true);
            this.worker.start();
        }

        /**
         * Enqueues a chunk for asynchronous GPU wire emission and returns immediately.
         *
         * @return {@code false} if the batcher has been closed
         */
        public boolean submit(final ChunkWireJob job) {
            Objects.requireNonNull(job, "job");
            if (!this.running.get()) {
                return false;
            }
            final int prevQueued = this.queuedSections.getAndAdd(job.sections().size());
            this.queue.add(job);
            if (prevQueued == 0 || prevQueued + job.sections().size() >= this.minBatchSections) {
                LockSupport.unpark(this.worker);
            }
            return true;
        }

        public long wavesDispatched() {
            return this.wavesDispatched.get();
        }

        public long gpuWavesDispatched() {
            return this.gpuWavesDispatched.get();
        }

        private void runLoop() {
            while (this.running.get() || !this.queue.isEmpty()) {
                if (this.queue.isEmpty()) {
                    LockSupport.parkNanos(this.batchWindowNanos);
                    continue;
                }
                if (this.running.get() && this.queuedSections.get() < this.minBatchSections) {
                    final long deadline = System.nanoTime() + this.batchWindowNanos;
                    while (this.running.get()
                        && this.queuedSections.get() < this.minBatchSections
                        && System.nanoTime() < deadline) {
                        final long rem = deadline - System.nanoTime();
                        if (rem > 0L) {
                            LockSupport.parkNanos(rem);
                        }
                    }
                }
                drainOneWave();
            }
        }

        private void drainOneWave() {
            final List<ChunkWireJob> waveJobs = new ArrayList<>(16);
            final List<List<PalettedWireSectionInput>> waveSections = new ArrayList<>(16);
            int secTotal = 0;
            while (true) {
                final ChunkWireJob peek = this.queue.peek();
                if (peek == null) {
                    break;
                }
                final int nextSecs = peek.sections().size();
                if (!waveJobs.isEmpty() && secTotal + nextSecs > MAX_SECTIONS_PER_BATCH) {
                    break;
                }
                final ChunkWireJob polled = this.queue.poll();
                if (polled == null) {
                    break;
                }
                this.queuedSections.addAndGet(-polled.sections().size());
                waveJobs.add(polled);
                waveSections.add(polled.sections());
                secTotal += polled.sections().size();
                if (secTotal >= MAX_SECTIONS_PER_BATCH) {
                    break;
                }
            }
            if (waveJobs.isEmpty()) {
                return;
            }
            this.wavesDispatched.incrementAndGet();
            final boolean[] preferDirect = new boolean[waveJobs.size()];
            for (int i = 0; i < waveJobs.size(); i++) {
                preferDirect[i] = waveJobs.get(i).preferDirectWireBuffer();
            }
            try {
                final List<ChunkWireResult> rawResults = executeChunksBatch(
                    waveSections,
                    preferDirect,
                    this.computeService,
                    this.arbiter,
                    this.circuitBreaker,
                    this.minBatchSections,
                    System.nanoTime()
                );
                final long doneNanos = System.nanoTime();
                boolean anyGpu = false;
                for (int i = 0; i < waveJobs.size(); i++) {
                    final ChunkWireJob job = waveJobs.get(i);
                    final ChunkWireResult raw = rawResults.get(i);
                    if (raw.executedOnGpu()) {
                        anyGpu = true;
                    }
                    final ChunkWireResult timed = new ChunkWireResult(
                        raw.chunkWireBytes(),
                        raw.claimDirectWireBuffer(),
                        raw.sectionPathTypeNibbles(),
                        raw.executedOnGpu(),
                        raw.spillReason(),
                        Math.max(0L, doneNanos - job.submittedNanos())
                    );
                    TOTAL_ASYNC_CHUNKS_COMPLETED.incrementAndGet();
                    try {
                        job.onComplete().accept(timed);
                    } catch (final Throwable cbErr) {
                        timed.releaseDirectWireBuffer();
                        LOGGER.warn("[GoldLeaf-GpuWirePipe S-004] Chunk completion callback threw", cbErr);
                        try {
                            job.onError().accept(cbErr);
                        } catch (final Throwable errCbErr) {
                            LOGGER.warn("[GoldLeaf-GpuWirePipe S-004] Chunk error callback threw", errCbErr);
                        }
                    }
                }
                if (anyGpu) {
                    this.gpuWavesDispatched.incrementAndGet();
                }
            } catch (final Throwable waveErr) {
                LOGGER.warn("[GoldLeaf-GpuWirePipe S-004] Async wire wave failed; notifying callers", waveErr);
                for (final ChunkWireJob job : waveJobs) {
                    try {
                        job.onError().accept(waveErr);
                    } catch (final Throwable errCbErr) {
                        LOGGER.warn("[GoldLeaf-GpuWirePipe S-004] Chunk error callback threw", errCbErr);
                    }
                }
            }
        }

        @Override
        public void close() {
            if (!this.running.compareAndSet(true, false)) {
                return;
            }
            LockSupport.unpark(this.worker);
            try {
                this.worker.join(5_000L);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
