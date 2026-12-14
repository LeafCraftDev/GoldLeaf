package dev.leafcraft.goldleaf.nativeaccel;

import com.mojang.logging.LogUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;

/**
 * Tier 1 native C11/SIMD accelerator bridge over JDK 25 FFM ({@code goldleaf-ADR-028}).
 *
 * <p>Uses a once-only {@link ReentrantLock}-guarded initializer to load {@code libgoldleaf_native.so}
 * into {@link Arena#global()}, validate {@code goldleaf_native_abi_version() == EXPECTED_ABI_VERSION},
 * and bind {@link Linker.Option#critical(boolean) critical(true)} leaf downcalls bounded to a single
 * {@code 4,096}-voxel section ({@code <= 50 us}). On any missing library, denied native access, ABI
 * mismatch, or downcall error, logs a single explicit {@code WARNING} and fails closed to the
 * bit-exact Java reference path ({@code S-002}, {@code S-004}).</p>
 */
public final class GoldLeafNativeBridge {

    public static final int EXPECTED_ABI_VERSION = 3;
    public static final int GL_OK = 0;
    public static final int GL_ERR_NULL = -1;
    public static final int GL_ERR_INVALID_ARG = -2;
    public static final int GL_ERR_BOUNDS = -3;
    public static final int GL_ERR_OUTPUT_TOO_SMALL = -4;
    public static final int GL_ERR_UNAVAILABLE = -5;
    public static final int GL_ERR_CORRUPT = -6;

    public static final int ISA_AUTO = -1;
    public static final int ISA_SCALAR = 0;
    public static final int ISA_AVX2 = 1;
    public static final int ISA_NEON = 2;
    public static final int ISA_NEON_DOTPROD = 3;
    public static final int ISA_AVX512 = 4;
    public static final int ISA_AVX512_VNNI = 5;

    public static final int GL_INT8_CAP_SCALAR = 1 << 0;
    public static final int GL_INT8_CAP_AVX2 = 1 << 1;
    public static final int GL_INT8_CAP_AVX512 = 1 << 2;
    public static final int GL_INT8_CAP_AVX512_VNNI = 1 << 3;
    public static final int GL_INT8_CAP_NEON = 1 << 4;
    public static final int GL_INT8_CAP_NEON_SDOT = 1 << 5;
    public static final int GL_INT8_CAP_XDNA_XRT = 1 << 6;
    public static final int GL_INT8_CAP_INTEL_NPU = 1 << 7;
    public static final int GL_INT8_CAP_COREML = 1 << 8;

    /* Single-pass direct off-heap MC 26.3 wire encoder constants (goldleaf-ADR-045 ZCR-05). */
    public static final int GL_WIRE_SEC_UNIFORM = 0;
    public static final int GL_WIRE_SEC_FLAT_BITPACK = 1;
    public static final int GL_WIRE_SEC_DELTA_ROARING = 2;
    public static final int GL_WIRE_SEC_HOT_LONGS = 3;

    public static final int GL_WIRE_AX_NONE = 0;
    public static final int GL_WIRE_AX_MODE1 = 1;
    public static final int GL_WIRE_AX_MODE2 = 2;

    public static final int GL_WIRE_AX_FLAG_ASSUME_BOUNDARY_OPAQUE = 1 << 0;
    public static final int GL_WIRE_AX_FLAG_USE_BORDER_HALO_192 = 1 << 1;
    public static final int GL_WIRE_DESC_BYTES = 128;

    /* Unified io_uring-style off-heap SQ/CQ Native Compute Ring constants (goldleaf-ADR-049 TICKLESS-05..07). */
    public static final int GL_OP_NOP = 0x00;
    public static final int GL_OP_MOB_STEP = 0x01;
    public static final int GL_OP_KINEMATIC_STEP = 0x02;
    public static final int GL_OP_VOXEL_ASTAR = 0x03;
    public static final int GL_OP_TRACKER_DELTA = 0x04;
    public static final int GL_OP_K4_INT8_INFER = 0x05;

    public static final int GL_SQE_FLAG_NONE = 0;
    public static final int GL_SQE_FLAG_SLAB_K1K2K3 = 1 << 0;
    public static final int GL_SQE_FLAG_SLAB_BUILD_CELLS = 1 << 1;
    public static final int GL_SQE_FLAG_SINGLE_GRID_ASTAR = 1 << 2;

    public static final int GL_RING_FLAG_NONE = 0;
    public static final int GL_RING_FLAG_SINGLE_PRODUCER = 1 << 0;
    public static final int GL_RING_FLAG_STOP_ON_ERROR = 1 << 1;

    public static final int GL_COMPUTE_SQE_BYTES = 64;
    public static final int GL_COMPUTE_CQE_BYTES = 16;
    public static final int GL_COMPUTE_RING_BYTES = 64;
    public static final int GL_SLAB_EVAL_AUX_BYTES = 48;
    public static final int GL_K4_MODEL_DESC_BYTES = 80;

    public static String isaDisplayName(final int isa) {
        return switch (isa) {
            case ISA_SCALAR -> "SCALAR";
            case ISA_AVX2 -> "AVX2+BMI2";
            case ISA_NEON -> "NEON";
            case ISA_NEON_DOTPROD -> "NEON+DOTPROD";
            case ISA_AVX512 -> "AVX-512";
            case ISA_AVX512_VNNI -> "AVX-512+VNNI";
            default -> "UNKNOWN(" + isa + ")";
        };
    }

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final ReentrantLock INIT_LOCK = new ReentrantLock();
    private static final AtomicBoolean WARNED_FAILURE = new AtomicBoolean();

    private static volatile boolean initialized;
    private static volatile Handles handles;

    private static final ThreadLocal<MaskScratch> MASK_SCRATCH = ThreadLocal.withInitial(MaskScratch::new);
    private static final ThreadLocal<DeflateScratch> DEFLATE_SCRATCH = ThreadLocal.withInitial(DeflateScratch::new);
    private static final int DEFLATE_SCRATCH_MAX_BYTES = 4 * 1024 * 1024;

    private GoldLeafNativeBridge() {
    }

    private record Handles(
        int abiVersion,
        MethodHandle activeIsa,
        MethodHandle setIsaOverride,
        MethodHandle antixrayOctreeMask64,
        MethodHandle antixrayObfuscateMode1,
        MethodHandle antixrayObfuscateMode2,
        MethodHandle lcaEncodeFlatBitpack,
        MethodHandle lcaPackOrdinalsFlatBitpack,
        MethodHandle lcaUnpackFlatOrdinals,
        MethodHandle oreRasterizeVeinsBatch,
        MethodHandle lightComputeChunk,
        MethodHandle lcaUnpackDeltaRoaring,
        MethodHandle entitySlabEvalK1K2K3,
        MethodHandle entitySlabBuildCells,
        MethodHandle entitySlabEvalK1K2K3Range,
        MethodHandle voxelAStarWalk,
        MethodHandle entityK4MlpEvalBatch,
        MethodHandle entityTrackerEvalBatch,
        MethodHandle parallelMobStepRange,
        MethodHandle parallelKinematicStepRange,
        MethodHandle sparseVoxelAStarWalkRange,
        MethodHandle sampleLiveDescBatch,
        MethodHandle deflateAvailable,
        MethodHandle deflateCompressBound,
        MethodHandle deflateCompress,
        MethodHandle deflateDecompress,
        MethodHandle int8AccelProbe,
        MethodHandle lcaEncodeChunkSectionsDirect,
        MethodHandle computeRingSubmit
    ) {
    }

    private static final class DeflateScratch {
        private Arena arena;
        private MemorySegment srcSeg;
        private MemorySegment dstSeg;
        private MemorySegment outLenSeg;

        MemorySegment ensureOutLen() {
            if (this.arena == null) {
                this.arena = Arena.ofAuto();
                this.outLenSeg = this.arena.allocate(ValueLayout.JAVA_INT);
            }
            return this.outLenSeg;
        }

        void ensureCapacity(final int srcCap, final int dstCap) {
            this.ensureOutLen();
            if (this.srcSeg == null || this.srcSeg.byteSize() < srcCap) {
                final int alloc = Math.max(4096, Integer.highestOneBit(Math.max(1, srcCap - 1)) << 1);
                this.srcSeg = this.arena.allocate(alloc);
            }
            if (this.dstSeg == null || this.dstSeg.byteSize() < dstCap) {
                final int alloc = Math.max(4096, Integer.highestOneBit(Math.max(1, dstCap - 1)) << 1);
                this.dstSeg = this.arena.allocate(alloc);
            }
        }
    }

    private static final class MaskScratch {
        byte[] hiddenBytes = new byte[0];
        byte[] opaqueBytes = new byte[0];
        final long[] outLong1 = new long[1];
        final int[] outStats3 = new int[3];

        byte[] hiddenMaskBytes(final boolean[] mask) {
            if (this.hiddenBytes.length != mask.length) {
                this.hiddenBytes = new byte[mask.length];
            }
            for (int i = 0; i < mask.length; i++) {
                this.hiddenBytes[i] = mask[i] ? (byte) 1 : (byte) 0;
            }
            return this.hiddenBytes;
        }

        byte[] opaqueMaskBytes(final boolean[] mask) {
            if (this.opaqueBytes.length != mask.length) {
                this.opaqueBytes = new byte[mask.length];
            }
            for (int i = 0; i < mask.length; i++) {
                this.opaqueBytes[i] = mask[i] ? (byte) 1 : (byte) 0;
            }
            return this.opaqueBytes;
        }
    }

    public static boolean isDisabledByProperty() {
        return Boolean.getBoolean("goldleaf.native.disable");
    }

    public static boolean isAvailable() {
        if (isDisabledByProperty()) {
            return false;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.nativeAccel != null && !cfg.nativeAccel.enabled) {
            return false;
        }
        return ensureInitialized() != null;
    }

    public static boolean isAntiXrayEnabled() {
        if (!isAvailable()) {
            return false;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg == null || cfg.nativeAccel == null || cfg.nativeAccel.antiXray;
    }

    public static boolean isLcaCodecEnabled() {
        if (!isAvailable()) {
            return false;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg == null || cfg.nativeAccel == null || cfg.nativeAccel.lcaCodec;
    }

    /**
     * Computes exact intra-chunk sky+block lighting and Starlight {@code byte[2048]} nibble arrays
     * via non-critical JDK 25 FFM ({@code goldleaf-ADR-028}, {@code S-002}, {@code S-004}).
     *
     * @return {@code true} on {@link #GL_OK}; {@code false} if native is disabled or fails closed
     */
    public static boolean lightComputeChunk(
        final MemorySegment voxelInfo,
        final int activeSecs,
        final boolean hasBlk,
        final MemorySegment scratchLightGrid,
        final int scratchLen,
        final MemorySegment outSkyNibbles,
        final MemorySegment outBlkNibbles,
        final MemorySegment outSecFlags
    ) {
        if (!isAvailable()) {
            return false;
        }
        if (voxelInfo == null || scratchLightGrid == null || outSkyNibbles == null || outSecFlags == null
            || activeSecs <= 0 || scratchLen < activeSecs * 4096) {
            return false;
        }
        if (hasBlk && (outBlkNibbles == null || outBlkNibbles.equals(MemorySegment.NULL))) {
            return false;
        }
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final MemorySegment blkArg = hasBlk ? outBlkNibbles : MemorySegment.NULL;
            final int rc = (int) h.lightComputeChunk().invokeExact(
                voxelInfo,
                activeSecs,
                hasBlk ? 1 : 0,
                scratchLightGrid,
                scratchLen,
                outSkyNibbles,
                blkArg,
                outSecFlags
            );
            return rc == GL_OK;
        } catch (final Throwable t) {
            warnOnce("gl_light_compute_chunk FFM invocation failed; falling back to Java Starlight", t);
            return false;
        }
    }

    /**
     * Unpacks all 4,096 YZX palette ordinals from a {@code BLOCK_MODE_DELTA_ROARING} `.lca` section
     * payload via {@code Linker.Option.critical(true)} FFM ({@code goldleaf-ADR-028}).
     */
    public static int lcaUnpackDeltaRoaring(
        final byte[] payload,
        final short[] containerOffsets,
        final int curveId,
        final long octreeMask64,
        final int[] curveToYzx4096,
        final int[] outYzx4096
    ) {
        if (!isLcaCodecEnabled()) {
            return GL_ERR_INVALID_ARG;
        }
        if (payload == null || containerOffsets == null || curveToYzx4096 == null || outYzx4096 == null
            || curveToYzx4096.length < 4096 || outYzx4096.length < 4096) {
            return GL_ERR_INVALID_ARG;
        }
        final Handles h = ensureInitialized();
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.lcaUnpackDeltaRoaring().invokeExact(
                MemorySegment.ofArray(payload),
                payload.length,
                MemorySegment.ofArray(containerOffsets),
                containerOffsets.length,
                curveId,
                octreeMask64,
                MemorySegment.ofArray(curveToYzx4096),
                curveToYzx4096.length,
                MemorySegment.ofArray(outYzx4096),
                outYzx4096.length
            );
        } catch (final Throwable t) {
            warnOnce("gl_lca_unpack_delta_roaring FFM invocation failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    /**
     * Rasterizes a batch of vanilla {@code OreFeature} veins via non-critical JDK 25 FFM into
     * compacted region-relative packed voxels ({@code rx | (rz << 6) | (ry << 12)}).
     *
     * @return {@code true} on {@link #GL_OK}; {@code false} if native is disabled or fails closed ({@code S-004})
     */
    public static boolean oreRasterizeVeinsBatch(
        final MemorySegment veinMeta4,
        final MemorySegment veinRel6,
        final MemorySegment veinSeeds2,
        final int veinCount,
        final int regionMinX,
        final int regionMinZ,
        final int minBuildY,
        final int maxBuildY,
        final MemorySegment outSlices2,
        final MemorySegment outVoxels,
        final int outMaxVoxels,
        final MemorySegment outTotalVoxels
    ) {
        if (!isAvailable()) {
            return false;
        }
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final int rc = (int) h.oreRasterizeVeinsBatch.invokeExact(
                veinMeta4, veinRel6, veinSeeds2,
                veinCount, regionMinX, regionMinZ, minBuildY, maxBuildY,
                outSlices2, outVoxels, outMaxVoxels, outTotalVoxels
            );
            return rc == GL_OK;
        } catch (final Throwable t) {
            warnOnce("gl_ore_rasterize_veins_batch downcall failed; falling back to pure Java", t);
            return false;
        }
    }

    public static int abiVersion() {
        final Handles h = ensureInitialized();
        return h != null ? h.abiVersion() : -1;
    }

    public static int activeIsa() {
        final Handles h = ensureInitialized();
        if (h == null) {
            return -1;
        }
        try {
            return (int) h.activeIsa().invokeExact();
        } catch (final Throwable t) {
            warnOnce("goldleaf_native_active_isa failed", t);
            return -1;
        }
    }

    /**
     * Queries dense {@code INT8} accelerator capabilities ({@code goldleaf-ADR-035} §2.4):
     * CPU SIMD ({@code AVX2}/{@code AVX-512 VNNI}/{@code ARMv8.2-A SDOT}) and optional NPU runtimes
     * ({@code AMD XDNA XRT}, {@code Intel Level-Zero NPU}, {@code Apple CoreML}).
     */
    public static int int8AccelCaps() {
        final Handles h = ensureInitialized();
        if (h == null || h.int8AccelProbe() == null) {
            return GL_INT8_CAP_SCALAR;
        }
        try {
            return (int) h.int8AccelProbe().invokeExact();
        } catch (final Throwable t) {
            warnOnce("gl_int8_accel_probe failed", t);
            return GL_INT8_CAP_SCALAR;
        }
    }

    public static String int8AccelSummary() {
        final int caps = int8AccelCaps();
        final StringBuilder sb = new StringBuilder();
        if ((caps & GL_INT8_CAP_XDNA_XRT) != 0) sb.append("XDNA_XRT,");
        if ((caps & GL_INT8_CAP_INTEL_NPU) != 0) sb.append("INTEL_NPU,");
        if ((caps & GL_INT8_CAP_COREML) != 0) sb.append("COREML,");
        if ((caps & GL_INT8_CAP_AVX512_VNNI) != 0) sb.append("AVX512_VNNI,");
        else if ((caps & GL_INT8_CAP_AVX512) != 0) sb.append("AVX512,");
        else if ((caps & GL_INT8_CAP_AVX2) != 0) sb.append("AVX2,");
        if ((caps & GL_INT8_CAP_NEON_SDOT) != 0) sb.append("NEON_SDOT,");
        else if ((caps & GL_INT8_CAP_NEON) != 0) sb.append("NEON,");
        sb.append("SCALAR");
        return sb.toString();
    }

    public static int setIsaOverride(final int isa) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.setIsaOverride().invokeExact(isa);
        } catch (final Throwable t) {
            warnOnce("goldleaf_native_set_isa_override failed", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int antixrayOctreeMask64(final int[] blockIds, final int airId, final long[] outMask1) {
        final Handles h = isAntiXrayEnabled() ? ensureInitialized() : null;
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.antixrayOctreeMask64().invokeExact(
                MemorySegment.ofArray(blockIds),
                blockIds.length,
                airId,
                MemorySegment.ofArray(outMask1)
            );
        } catch (final Throwable t) {
            warnOnce("gl_antixray_octree_mask64 downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int antixrayObfuscateMode1(
        final int[] srcIds,
        final int[] dstIds,
        final long octreeMask64,
        final boolean[] hiddenOreMask,
        final boolean[] opaqueMask,
        final int replacementId,
        final boolean assumeBoundaryOpaque,
        final int[] outStats3
    ) {
        final Handles h = isAntiXrayEnabled() ? ensureInitialized() : null;
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        final MaskScratch scratch = MASK_SCRATCH.get();
        final byte[] hiddenBytes = scratch.hiddenMaskBytes(hiddenOreMask);
        final byte[] opaqueBytes = scratch.opaqueMaskBytes(opaqueMask);
        try {
            return (int) h.antixrayObfuscateMode1().invokeExact(
                MemorySegment.ofArray(srcIds),
                MemorySegment.ofArray(dstIds),
                srcIds.length,
                octreeMask64,
                MemorySegment.ofArray(hiddenBytes),
                hiddenBytes.length,
                MemorySegment.ofArray(opaqueBytes),
                opaqueBytes.length,
                replacementId,
                assumeBoundaryOpaque ? 1 : 0,
                MemorySegment.ofArray(outStats3)
            );
        } catch (final Throwable t) {
            warnOnce("gl_antixray_obfuscate_mode1 downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int antixrayObfuscateMode2(
        final int[] srcIds,
        final int[] dstIds,
        final long octreeMask64,
        final boolean[] opaqueMask,
        final int[] replacementIds,
        final boolean assumeBoundaryOpaque,
        final int[] outStats3
    ) {
        final Handles h = isAntiXrayEnabled() ? ensureInitialized() : null;
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        final MaskScratch scratch = MASK_SCRATCH.get();
        final byte[] opaqueBytes = scratch.opaqueMaskBytes(opaqueMask);
        try {
            return (int) h.antixrayObfuscateMode2().invokeExact(
                MemorySegment.ofArray(srcIds),
                MemorySegment.ofArray(dstIds),
                srcIds.length,
                octreeMask64,
                MemorySegment.ofArray(opaqueBytes),
                opaqueBytes.length,
                MemorySegment.ofArray(replacementIds),
                replacementIds.length,
                assumeBoundaryOpaque ? 1 : 0,
                MemorySegment.ofArray(outStats3)
            );
        } catch (final Throwable t) {
            warnOnce("gl_antixray_obfuscate_mode2 downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int lcaEncodeFlatBitpack(
        final long[] storageRaw,
        final int storageBits,
        final int flatBits,
        final int palLen,
        final int[] yzxToOctant6,
        final byte[] outBuf,
        final int outOffset,
        final long[] outOctreeMask1
    ) {
        final Handles h = isLcaCodecEnabled() ? ensureInitialized() : null;
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.lcaEncodeFlatBitpack().invokeExact(
                MemorySegment.ofArray(storageRaw),
                storageRaw.length,
                storageBits,
                flatBits,
                palLen,
                MemorySegment.ofArray(yzxToOctant6),
                yzxToOctant6.length,
                MemorySegment.ofArray(outBuf),
                outOffset,
                outBuf.length,
                MemorySegment.ofArray(outOctreeMask1)
            );
        } catch (final Throwable t) {
            warnOnce("gl_lca_encode_flat_bitpack downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int lcaPackOrdinalsFlatBitpack(
        final int[] yzxOrdinals,
        final int flatBits,
        final int palLen,
        final int @org.jspecify.annotations.Nullable [] yzxToOctant6,
        final MemorySegment outBuf,
        final int outOffset,
        final int outBufLen,
        final long @org.jspecify.annotations.Nullable [] outOctreeMask1
    ) {
        final Handles h = isLcaCodecEnabled() ? ensureInitialized() : null;
        if (h == null || yzxOrdinals == null || outBuf == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            final MemorySegment octSeg = yzxToOctant6 != null ? MemorySegment.ofArray(yzxToOctant6) : MemorySegment.NULL;
            final MemorySegment maskSeg = outOctreeMask1 != null ? MemorySegment.ofArray(outOctreeMask1) : MemorySegment.NULL;
            return (int) h.lcaPackOrdinalsFlatBitpack().invokeExact(
                MemorySegment.ofArray(yzxOrdinals),
                yzxOrdinals.length,
                flatBits,
                palLen,
                octSeg,
                yzxToOctant6 != null ? yzxToOctant6.length : 0,
                outBuf,
                outOffset,
                outBufLen,
                maskSeg
            );
        } catch (final Throwable t) {
            warnOnce("gl_lca_pack_ordinals_flat_bitpack downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int lcaUnpackFlatOrdinals(
        final byte[] flatPayload,
        final int flatBits,
        final int palLen,
        final int[] outYzx4096
    ) {
        final Handles h = isLcaCodecEnabled() ? ensureInitialized() : null;
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.lcaUnpackFlatOrdinals().invokeExact(
                MemorySegment.ofArray(flatPayload),
                flatPayload.length,
                flatBits,
                palLen,
                MemorySegment.ofArray(outYzx4096),
                outYzx4096.length
            );
        } catch (final Throwable t) {
            warnOnce("gl_lca_unpack_flat_ordinals downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int entitySlabEvalK1K2K3(
        final MemorySegment inBuf,
        final MemorySegment outBuf,
        final int cap,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || inBuf == null || outBuf == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.entitySlabEvalK1K2K3().invokeExact(
                inBuf,
                outBuf,
                cap,
                nEntities,
                nPlayers,
                nArchetypes,
                modeFlags
            );
        } catch (final Throwable t) {
            warnOnce("gl_entity_slab_eval_k1k2k3 downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int entitySlabBuildCells(
        final MemorySegment inBuf,
        final int cap,
        final int nEntities,
        final int modeFlags,
        final MemorySegment outCellHead,
        final MemorySegment outCellNext,
        final MemorySegment outBucketMask
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || inBuf == null || outCellHead == null || outCellNext == null || outBucketMask == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.entitySlabBuildCells().invokeExact(
                inBuf,
                cap,
                nEntities,
                modeFlags,
                outCellHead,
                outCellNext,
                outBucketMask
            );
        } catch (final Throwable t) {
            warnOnce("gl_entity_slab_build_cells downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int entitySlabEvalK1K2K3Range(
        final MemorySegment inBuf,
        final MemorySegment outBuf,
        final int cap,
        final int nEntities,
        final int startIdx,
        final int endIdx,
        final int nPlayers,
        final int nArchetypes,
        final int modeFlags,
        final MemorySegment extCellHead,
        final MemorySegment extCellNext,
        final int extBucketMask,
        final MemorySegment optVoxelGrid
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || inBuf == null || outBuf == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            final MemorySegment cellHeadArg = extCellHead != null ? extCellHead : MemorySegment.NULL;
            final MemorySegment cellNextArg = extCellNext != null ? extCellNext : MemorySegment.NULL;
            final MemorySegment voxelGridArg = optVoxelGrid != null ? optVoxelGrid : MemorySegment.NULL;
            return (int) h.entitySlabEvalK1K2K3Range().invokeExact(
                inBuf,
                outBuf,
                cap,
                nEntities,
                startIdx,
                endIdx,
                nPlayers,
                nArchetypes,
                modeFlags,
                cellHeadArg,
                cellNextArg,
                extBucketMask,
                voxelGridArg
            );
        } catch (final Throwable t) {
            warnOnce("gl_entity_slab_eval_k1k2k3_range downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static final int GL_ASTAR_OK = 0;
    public static final int GL_ASTAR_NO_PATH = 1;
    public static final int GL_ASTAR_FALLBACK_SPECIAL = 2;
    public static final int GL_ASTAR_FALLBACK_BOUNDS = 3;

    public static int voxelAStarWalk(
        final MemorySegment gridView,
        final int startX, final int startY, final int startZ,
        final int goalX, final int goalY, final int goalZ,
        final float mobWidth, final float mobHeight, final int maxFall,
        final int maxNodes, final int reachDist,
        final MemorySegment outXyz, final int maxOutNodes, final MemorySegment outLen
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || gridView == null || outXyz == null || outLen == null) {
            return GL_ASTAR_FALLBACK_SPECIAL;
        }
        try {
            return (int) h.voxelAStarWalk().invokeExact(
                gridView,
                startX, startY, startZ,
                goalX, goalY, goalZ,
                mobWidth, mobHeight, maxFall,
                maxNodes, reachDist,
                outXyz, maxOutNodes, outLen
            );
        } catch (final Throwable t) {
            warnOnce("gl_voxel_astar_walk downcall failed; falling back to Java", t);
            return GL_ASTAR_FALLBACK_SPECIAL;
        }
    }

    public static int entityK4MlpEvalBatch(
        final MemorySegment xIn,
        final MemorySegment w1,
        final MemorySegment b1,
        final MemorySegment w2,
        final MemorySegment b2,
        final MemorySegment w3,
        final MemorySegment b3,
        final MemorySegment outLogits,
        final MemorySegment outPacked,
        final int n,
        final int dIn,
        final int h1,
        final int h2,
        final int dOut,
        final int m1,
        final int sh1,
        final int m2,
        final int sh2
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || xIn == null || w1 == null || b1 == null || w2 == null || b2 == null
            || w3 == null || b3 == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            final MemorySegment outLogitsArg = outLogits != null ? outLogits : MemorySegment.NULL;
            final MemorySegment outPackedArg = outPacked != null ? outPacked : MemorySegment.NULL;
            return (int) h.entityK4MlpEvalBatch().invokeExact(
                xIn,
                w1,
                b1,
                w2,
                b2,
                w3,
                b3,
                outLogitsArg,
                outPackedArg,
                n,
                dIn,
                h1,
                h2,
                dOut,
                m1,
                sh1,
                m2,
                sh2
            );
        } catch (final Throwable t) {
            warnOnce("gl_entity_k4_mlp_eval_batch downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int entityTrackerEvalBatch(
        final MemorySegment inRecords64,
        final MemorySegment outFlags,
        final int count
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || inRecords64 == null || outFlags == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.entityTrackerEvalBatch().invokeExact(
                inRecords64,
                outFlags,
                count
            );
        } catch (final Throwable t) {
            warnOnce("gl_entity_tracker_eval_batch downcall failed; falling back to Java", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static final int GL_MOB_FLAG_HOSTILE = 1 << 0;
    public static final int GL_MOB_FLAG_ON_GROUND = 1 << 1;
    public static final int GL_MOB_FLAG_SUN_SENSITIVE = 1 << 2;
    public static final int GL_MOB_FLAG_HAS_GOAL_POS = 1 << 3;

    public static final int GL_MOB_OUT_COMMIT_OK = 1 << 0;
    public static final int GL_MOB_OUT_DEFER_TO_SERIAL = 1 << 1;
    public static final int GL_MOB_OUT_ON_GROUND = 1 << 2;
    public static final int GL_MOB_OUT_ACQUIRED_TARGET = 1 << 3;
    public static final int GL_MOB_OUT_CROSSED_CHUNK = 1 << 4;
    public static final int GL_MOB_OUT_GOAL_UPDATED = 1 << 5;

    public static final int GL_PLAYER_FLAG_TARGETABLE = 1 << 0;

    public static final long GL_SPARSE_KEY_EMPTY = Long.MIN_VALUE;
    public static final int GL_SPARSE_VOXEL_GRID_BYTES = 24;
    public static final int GL_LIVE_SECTION_DESC_BYTES = 32;
    public static final int GL_PARALLEL_MOB_IN_BYTES = 96;
    public static final int GL_PARALLEL_MOB_OUT_BYTES = 80;
    public static final int GL_PARALLEL_PLAYER_BYTES = 32;

    public static final int GL_KIN_KIND_ITEM = 1;
    public static final int GL_KIN_KIND_XP_ORB = 2;
    public static final int GL_KIN_KIND_ARROW_IN_GROUND = 3;

    public static final int GL_KIN_FLAG_ON_GROUND = 1 << 0;
    public static final int GL_KIN_FLAG_STATIONARY_ITEM = 1 << 1;

    public static final int GL_KIN_OUT_COMMIT_OK = 1 << 0;
    public static final int GL_KIN_OUT_DEFER_TO_SERIAL = 1 << 1;
    public static final int GL_KIN_OUT_ON_GROUND = 1 << 2;
    public static final int GL_KIN_OUT_VERTICAL_BELOW = 1 << 3;
    public static final int GL_KIN_OUT_CROSSED_CHUNK = 1 << 4;

    public static final int GL_PARALLEL_KINEMATIC_IN_BYTES = 64;
    public static final int GL_PARALLEL_KINEMATIC_OUT_BYTES = 48;

    public static final int GL_SPARSE_PATH_REQ_BYTES = 48;
    public static final int GL_SPARSE_PATH_RES_BYTES = 8;

    /**
     * Bit-identical 64-bit packed section key matching C11 {@code gl_pack_section_key}
     * across signed Minecraft world coordinates ({@code ±30,000,000}).
     */
    public static long packSparseSectionKey(final int secX, final int secY, final int secZ) {
        final long ux = Integer.toUnsignedLong(secX) & 0x3FFFFFL;
        final long uz = Integer.toUnsignedLong(secZ) & 0x3FFFFFL;
        final long uy = Integer.toUnsignedLong(secY) & 0xFFFFFL;
        long k = (ux << 42) | (uz << 20) | uy;
        if (k == GL_SPARSE_KEY_EMPTY) {
            k ^= 1L;
        }
        return k;
    }

    public static int parallelMobStepRange(
        final MemorySegment inMobs,
        final MemorySegment outMobs,
        final int startIdx,
        final int endIdx,
        final MemorySegment players,
        final int nPlayers,
        final MemorySegment sparseGrid,
        final int worldMinY,
        final int worldMaxY,
        final int daytimeSunFlag
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || inMobs == null || outMobs == null || sparseGrid == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            final MemorySegment playersArg = players != null ? players : MemorySegment.NULL;
            return (int) h.parallelMobStepRange().invokeExact(
                inMobs,
                outMobs,
                startIdx,
                endIdx,
                playersArg,
                nPlayers,
                sparseGrid,
                worldMinY,
                worldMaxY,
                daytimeSunFlag
            );
        } catch (final Throwable t) {
            warnOnce("gl_parallel_mob_step_range downcall failed; falling back to serial vanilla tick", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int parallelKinematicStepRange(
        final MemorySegment inEntities,
        final MemorySegment outEntities,
        final int startIdx,
        final int endIdx,
        final MemorySegment players,
        final int nPlayers,
        final MemorySegment sparseGrid,
        final int worldMinY,
        final int worldMaxY
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || inEntities == null || outEntities == null || sparseGrid == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            final MemorySegment playersArg = players != null ? players : MemorySegment.NULL;
            return (int) h.parallelKinematicStepRange().invokeExact(
                inEntities,
                outEntities,
                startIdx,
                endIdx,
                playersArg,
                nPlayers,
                sparseGrid,
                worldMinY,
                worldMaxY
            );
        } catch (final Throwable t) {
            warnOnce("gl_parallel_kinematic_step_range downcall failed; falling back to serial vanilla tick", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    public static int sparseVoxelAStarWalkRange(
        final MemorySegment sparseGrid,
        final int worldMinY,
        final int worldMaxY,
        final MemorySegment reqs,
        final MemorySegment results,
        final MemorySegment outXyzPool,
        final int strideNodes,
        final int startIdx,
        final int endIdx
    ) {
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || h.sparseVoxelAStarWalkRange() == null
            || sparseGrid == null || reqs == null || results == null || outXyzPool == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.sparseVoxelAStarWalkRange().invokeExact(
                sparseGrid,
                worldMinY,
                worldMaxY,
                reqs,
                results,
                outXyzPool,
                strideNodes,
                startIdx,
                endIdx
            );
        } catch (final Throwable t) {
            warnOnce("gl_sparse_voxel_astar_walk_range downcall failed; falling back to Java PathFinder", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    /**
     * Evaluates all 4,096 YZX voxel classification flags for a single {@code GlLiveSectionDesc}
     * via {@code gl_sample_live_desc_batch} (for differential parity testing across
     * {@code UNIFORM}, {@code LIVE_FLAT_BITPACK}, {@code LIVE_DELTA_ROARING}, and {@code NIBBLE_2KIB}).
     */
    public static int sampleLiveDescBatch(
        final MemorySegment desc,
        final MemorySegment outFlags4096
    ) {
        if (!isAvailable() || desc == null || outFlags4096 == null) {
            return GL_ERR_INVALID_ARG;
        }
        final Handles h = ensureInitialized();
        if (h == null) {
            return GL_ERR_INVALID_ARG;
        }
        try {
            return (int) h.sampleLiveDescBatch().invokeExact(desc, outFlags4096);
        } catch (final Throwable t) {
            warnOnce("gl_sample_live_desc_batch FFM invocation failed", t);
            return GL_ERR_INVALID_ARG;
        }
    }

    /**
     * Returns {@code true} when {@code libdeflate} is loaded inside {@code libgoldleaf_native}
     * ({@code goldleaf-ADR-031}, {@code S-004}).
     */
    public static boolean isDeflateAvailable() {
        if (!isAvailable()) {
            return false;
        }
        final Handles h = ensureInitialized();
        if (h == null || h.deflateAvailable() == null) {
            return false;
        }
        try {
            return (int) h.deflateAvailable().invokeExact() != 0;
        } catch (final Throwable t) {
            warnOnce("gl_deflate_available FFM invocation failed", t);
            return false;
        }
    }

    /**
     * Returns the upper-bound zlib compressed byte length for {@code srcLen} bytes at {@code level}.
     */
    public static int deflateCompressBound(final int srcLen, final int level) {
        if (srcLen < 0 || level < 0 || level > 12) {
            return 0;
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h != null && h.deflateCompressBound() != null) {
            try {
                final int bound = (int) h.deflateCompressBound().invokeExact(srcLen, level);
                if (bound > 0) {
                    return bound;
                }
            } catch (final Throwable t) {
                warnOnce("gl_deflate_compress_bound FFM invocation failed", t);
            }
        }
        final long blocks = (Integer.toUnsignedLong(srcLen) / 65535L) + 1L;
        final long conservative = Integer.toUnsignedLong(srcLen) + (blocks * 5L) + 18L;
        return conservative > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) conservative;
    }

    /**
     * Compresses {@code src[srcOff .. srcOff+srcLen)} into RFC 1950 zlib bytes in
     * {@code dst[dstOff .. dstOff+dstCap)} via native {@code libdeflate}.
     *
     * @return non-negative compressed byte length on success, or negative {@code GL_ERR_*} code
     */
    public static int deflateCompress(
        final byte[] src,
        final int srcOff,
        final int srcLen,
        final byte[] dst,
        final int dstOff,
        final int dstCap,
        final int level
    ) {
        if (dst == null || (srcLen > 0 && src == null)) {
            return GL_ERR_NULL;
        }
        if (srcOff < 0 || srcLen < 0 || dstOff < 0 || dstCap < 0 || level < 0 || level > 12) {
            return GL_ERR_INVALID_ARG;
        }
        if ((src != null && srcOff + srcLen > src.length) || dstOff + dstCap > dst.length) {
            return GL_ERR_BOUNDS;
        }
        if (dstCap == 0) {
            return GL_ERR_OUTPUT_TOO_SMALL;
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || h.deflateCompress() == null) {
            return GL_ERR_UNAVAILABLE;
        }
        try {
            if (srcLen <= DEFLATE_SCRATCH_MAX_BYTES && dstCap <= DEFLATE_SCRATCH_MAX_BYTES) {
                final DeflateScratch scratch = DEFLATE_SCRATCH.get();
                scratch.ensureCapacity(Math.max(1, srcLen), dstCap);
                if (srcLen > 0) {
                    MemorySegment.copy(src, srcOff, scratch.srcSeg, ValueLayout.JAVA_BYTE, 0L, srcLen);
                }
                final int rc = (int) h.deflateCompress().invokeExact(
                    scratch.srcSeg, srcLen, scratch.dstSeg, dstCap, level, scratch.outLenSeg
                );
                if (rc != GL_OK) {
                    return rc;
                }
                final int outLen = scratch.outLenSeg.get(ValueLayout.JAVA_INT, 0L);
                if (outLen < 0 || outLen > dstCap) {
                    return GL_ERR_BOUNDS;
                }
                MemorySegment.copy(scratch.dstSeg, ValueLayout.JAVA_BYTE, 0L, dst, dstOff, outLen);
                return outLen;
            }
            try (Arena confined = Arena.ofConfined()) {
                final MemorySegment srcSeg = confined.allocate(Math.max(1L, srcLen));
                final MemorySegment dstSeg = confined.allocate(dstCap);
                final MemorySegment outLenSeg = confined.allocate(ValueLayout.JAVA_INT);
                if (srcLen > 0) {
                    MemorySegment.copy(src, srcOff, srcSeg, ValueLayout.JAVA_BYTE, 0L, srcLen);
                }
                final int rc = (int) h.deflateCompress().invokeExact(
                    srcSeg, srcLen, dstSeg, dstCap, level, outLenSeg
                );
                if (rc != GL_OK) {
                    return rc;
                }
                final int outLen = outLenSeg.get(ValueLayout.JAVA_INT, 0L);
                if (outLen < 0 || outLen > dstCap) {
                    return GL_ERR_BOUNDS;
                }
                MemorySegment.copy(dstSeg, ValueLayout.JAVA_BYTE, 0L, dst, dstOff, outLen);
                return outLen;
            }
        } catch (final Throwable t) {
            warnOnce("gl_deflate_compress FFM invocation failed; falling back to JDK Deflater", t);
            return GL_ERR_UNAVAILABLE;
        }
    }

    /**
     * Decompresses RFC 1950 zlib bytes {@code src[srcOff .. srcOff+srcLen)} into
     * {@code dst[dstOff .. dstOff+dstCap)} via native {@code libdeflate}.
     *
     * @return non-negative decompressed byte length on success, or negative {@code GL_ERR_*} code
     */
    public static int deflateDecompress(
        final byte[] src,
        final int srcOff,
        final int srcLen,
        final byte[] dst,
        final int dstOff,
        final int dstCap
    ) {
        if (src == null || (dstCap > 0 && dst == null)) {
            return GL_ERR_NULL;
        }
        if (srcOff < 0 || srcLen < 0 || dstOff < 0 || dstCap < 0) {
            return GL_ERR_INVALID_ARG;
        }
        if (srcOff + srcLen > src.length || (dst != null && dstOff + dstCap > dst.length)) {
            return GL_ERR_BOUNDS;
        }
        if (srcLen == 0) {
            return GL_ERR_CORRUPT;
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || h.deflateDecompress() == null) {
            return GL_ERR_UNAVAILABLE;
        }
        try {
            if (srcLen <= DEFLATE_SCRATCH_MAX_BYTES && dstCap <= DEFLATE_SCRATCH_MAX_BYTES) {
                final DeflateScratch scratch = DEFLATE_SCRATCH.get();
                scratch.ensureCapacity(srcLen, Math.max(1, dstCap));
                MemorySegment.copy(src, srcOff, scratch.srcSeg, ValueLayout.JAVA_BYTE, 0L, srcLen);
                final int rc = (int) h.deflateDecompress().invokeExact(
                    scratch.srcSeg, srcLen, scratch.dstSeg, dstCap, scratch.outLenSeg
                );
                if (rc != GL_OK) {
                    return rc;
                }
                final int outLen = scratch.outLenSeg.get(ValueLayout.JAVA_INT, 0L);
                if (outLen < 0 || outLen > dstCap) {
                    return GL_ERR_BOUNDS;
                }
                if (outLen > 0) {
                    MemorySegment.copy(scratch.dstSeg, ValueLayout.JAVA_BYTE, 0L, dst, dstOff, outLen);
                }
                return outLen;
            }
            try (Arena confined = Arena.ofConfined()) {
                final MemorySegment srcSeg = confined.allocate(srcLen);
                final MemorySegment dstSeg = confined.allocate(Math.max(1L, dstCap));
                final MemorySegment outLenSeg = confined.allocate(ValueLayout.JAVA_INT);
                MemorySegment.copy(src, srcOff, srcSeg, ValueLayout.JAVA_BYTE, 0L, srcLen);
                final int rc = (int) h.deflateDecompress().invokeExact(
                    srcSeg, srcLen, dstSeg, dstCap, outLenSeg
                );
                if (rc != GL_OK) {
                    return rc;
                }
                final int outLen = outLenSeg.get(ValueLayout.JAVA_INT, 0L);
                if (outLen < 0 || outLen > dstCap) {
                    return GL_ERR_BOUNDS;
                }
                if (outLen > 0) {
                    MemorySegment.copy(dstSeg, ValueLayout.JAVA_BYTE, 0L, dst, dstOff, outLen);
                }
                return outLen;
            }
        } catch (final Throwable t) {
            warnOnce("gl_deflate_decompress FFM invocation failed; falling back to JDK Inflater", t);
            return GL_ERR_UNAVAILABLE;
        }
    }

    /**
     * Zero-copy direct-to-direct RFC 1950 zlib compression over off-heap native
     * {@link MemorySegment}s via {@code libdeflate} ({@code goldleaf-ADR-045} ZCR-06).
     *
     * @return non-negative compressed byte length on success, or negative {@code GL_ERR_*} code
     */
    public static int deflateCompressDirect(
        final MemorySegment src,
        final int srcLen,
        final MemorySegment dst,
        final int dstCap,
        final int level
    ) {
        if (dst == null || (srcLen > 0 && src == null)) {
            return GL_ERR_NULL;
        }
        if (srcLen < 0 || dstCap < 0 || level < 0 || level > 12) {
            return GL_ERR_INVALID_ARG;
        }
        if ((srcLen > 0 && !src.isNative()) || !dst.isNative()) {
            return GL_ERR_INVALID_ARG;
        }
        if ((src != null && srcLen > src.byteSize()) || dstCap > dst.byteSize()) {
            return GL_ERR_BOUNDS;
        }
        if (dstCap == 0) {
            return GL_ERR_OUTPUT_TOO_SMALL;
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || h.deflateCompress() == null) {
            return GL_ERR_UNAVAILABLE;
        }
        try {
            final MemorySegment outLenSeg = DEFLATE_SCRATCH.get().ensureOutLen();
            final MemorySegment inSeg = srcLen == 0 ? MemorySegment.NULL : src;
            final int rc = (int) h.deflateCompress().invokeExact(
                inSeg, srcLen, dst, dstCap, level, outLenSeg
            );
            if (rc != GL_OK) {
                return rc;
            }
            final int outLen = outLenSeg.get(ValueLayout.JAVA_INT, 0L);
            return (outLen >= 0 && outLen <= dstCap) ? outLen : GL_ERR_BOUNDS;
        } catch (final Throwable t) {
            warnOnce("gl_deflate_compress direct FFM invocation failed; falling back to JDK Deflater", t);
            return GL_ERR_UNAVAILABLE;
        }
    }

    /**
     * Zero-copy direct-to-direct RFC 1950 zlib decompression over off-heap native
     * {@link MemorySegment}s via {@code libdeflate} ({@code goldleaf-ADR-045} ZCR-06).
     *
     * @return non-negative decompressed byte length on success, or negative {@code GL_ERR_*} code
     */
    public static int deflateDecompressDirect(
        final MemorySegment src,
        final int srcLen,
        final MemorySegment dst,
        final int dstCap
    ) {
        if (src == null || (dstCap > 0 && dst == null)) {
            return GL_ERR_NULL;
        }
        if (srcLen < 0 || dstCap < 0) {
            return GL_ERR_INVALID_ARG;
        }
        if (!src.isNative() || (dstCap > 0 && !dst.isNative())) {
            return GL_ERR_INVALID_ARG;
        }
        if (srcLen > src.byteSize() || (dst != null && dstCap > dst.byteSize())) {
            return GL_ERR_BOUNDS;
        }
        if (srcLen == 0) {
            return GL_ERR_CORRUPT;
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || h.deflateDecompress() == null) {
            return GL_ERR_UNAVAILABLE;
        }
        try {
            final MemorySegment outLenSeg = DEFLATE_SCRATCH.get().ensureOutLen();
            final MemorySegment outSeg = dstCap == 0 ? MemorySegment.NULL : dst;
            final int rc = (int) h.deflateDecompress().invokeExact(
                src, srcLen, outSeg, dstCap, outLenSeg
            );
            if (rc != GL_OK) {
                return rc;
            }
            final int outLen = outLenSeg.get(ValueLayout.JAVA_INT, 0L);
            return (outLen >= 0 && outLen <= dstCap) ? outLen : GL_ERR_BOUNDS;
        } catch (final Throwable t) {
            warnOnce("gl_deflate_decompress direct FFM invocation failed; falling back to JDK Inflater", t);
            return GL_ERR_UNAVAILABLE;
        }
    }

    /**
     * Single-pass direct off-heap MC 26.3 chunk-section wire encoder
     * ({@code goldleaf-ADR-045} ZCR-05, non-critical FFM downcall).
     *
     * @return {@link #GL_OK} on success (writing exact byte count into {@code outWritten[0]}),
     *         or negative {@code GL_ERR_*} code on error
     */
    public static int lcaEncodeChunkSectionsDirect(
        final MemorySegment sectionDescs,
        final int sectionCount,
        final MemorySegment outBuf,
        final int outCap,
        final MemorySegment outWritten
    ) {
        if (outWritten == null) {
            return GL_ERR_NULL;
        }
        if (sectionCount == 0) {
            if (!outWritten.isNative() || outWritten.byteSize() < 4L) {
                return GL_ERR_INVALID_ARG;
            }
            outWritten.set(ValueLayout.JAVA_INT, 0L, 0);
            return GL_OK;
        }
        if (sectionDescs == null || (outCap > 0 && outBuf == null)) {
            return GL_ERR_NULL;
        }
        if (sectionCount < 0 || sectionCount > 128 || outCap < 0) {
            return GL_ERR_INVALID_ARG;
        }
        if (!sectionDescs.isNative() || !outWritten.isNative() || (outCap > 0 && !outBuf.isNative())) {
            return GL_ERR_INVALID_ARG;
        }
        if (sectionDescs.byteSize() < (long) sectionCount * GL_WIRE_DESC_BYTES
            || (outBuf != null && outBuf.byteSize() < outCap)
            || outWritten.byteSize() < 4L) {
            return GL_ERR_BOUNDS;
        }
        final Handles h = isLcaCodecEnabled() ? ensureInitialized() : null;
        if (h == null || h.lcaEncodeChunkSectionsDirect() == null) {
            return GL_ERR_UNAVAILABLE;
        }
        try {
            final MemorySegment outArg = outCap == 0 ? MemorySegment.NULL : outBuf;
            return (int) h.lcaEncodeChunkSectionsDirect().invokeExact(
                sectionDescs,
                sectionCount,
                outArg,
                outCap,
                outWritten
            );
        } catch (final Throwable t) {
            warnOnce("gl_lca_encode_chunk_sections_direct FFM invocation failed; falling back to Java", t);
            return GL_ERR_UNAVAILABLE;
        }
    }

    /**
     * Rings the single non-critical FFM doorbell submitting {@code [ring->sq_head, sqTail)} on an
     * off-heap {@code GlComputeRing} ({@code goldleaf-ADR-049} {@code TICKLESS-05}).
     *
     * @return {@link #GL_OK} if the ring wave executed (individual SQE outcomes live in CQEs),
     *         or a negative {@code GL_ERR_*} code on header/ABI/bounds failure
     */
    public static int computeRingSubmit(
        final MemorySegment ringHeader,
        final int sqTail
    ) {
        if (ringHeader == null) {
            return GL_ERR_NULL;
        }
        if (!ringHeader.isNative() || ringHeader.byteSize() < GL_COMPUTE_RING_BYTES) {
            return GL_ERR_INVALID_ARG;
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        if (h == null || h.computeRingSubmit() == null) {
            return GL_ERR_UNAVAILABLE;
        }
        try {
            return (int) h.computeRingSubmit().invokeExact(ringHeader, sqTail);
        } catch (final Throwable t) {
            warnOnce("gl_compute_ring_submit FFM invocation failed; falling back to Java", t);
            return GL_ERR_UNAVAILABLE;
        }
    }

    public static long[] threadLocalLong1() {
        return MASK_SCRATCH.get().outLong1;
    }

    public static int[] threadLocalStats3() {
        return MASK_SCRATCH.get().outStats3;
    }

    private static Handles ensureInitialized() {
        if (initialized) {
            return handles;
        }
        INIT_LOCK.lock();
        try {
            if (initialized) {
                return handles;
            }
            handles = loadAndBindOnce();
            initialized = true;
            return handles;
        } finally {
            INIT_LOCK.unlock();
        }
    }

    private static Handles loadAndBindOnce() {
        try {
            final NativeLibraryFallbackCompiler.LoadedLibrary<SymbolLookup> loaded = loadNativeLookup();
            if (loaded == null) {
                warnOnce("Bundled libgoldleaf_native shared library unavailable for this platform; using pure-Java fallback", null);
                return null;
            }
            final Path libPath = loaded.path();
            final SymbolLookup lookup = loaded.handle();
            final Linker linker = Linker.nativeLinker();
            final Linker.Option criticalHeap = Linker.Option.critical(true);

            final MethodHandle abiFn = bindRequired(
                linker, lookup, "goldleaf_native_abi_version",
                FunctionDescriptor.of(ValueLayout.JAVA_INT), false
            );
            final int abi = (int) abiFn.invokeExact();
            if (abi != EXPECTED_ABI_VERSION) {
                warnOnce(
                    "libgoldleaf_native ABI version mismatch: expected " + EXPECTED_ABI_VERSION
                        + ", got " + abi + " from " + libPath + "; using pure-Java fallback",
                    null
                );
                return null;
            }

            final MethodHandle activeIsaFn = bindRequired(
                linker, lookup, "goldleaf_native_active_isa",
                FunctionDescriptor.of(ValueLayout.JAVA_INT), false
            );
            final MethodHandle setIsaFn = bindRequired(
                linker, lookup, "goldleaf_native_set_isa_override",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), false
            );

            final String isaProp = System.getProperty("goldleaf.native.isa");
            if (isaProp != null && !isaProp.isBlank()) {
                final String norm = isaProp.trim().toLowerCase(Locale.ROOT);
                final int requested = switch (norm) {
                    case "auto" -> ISA_AUTO;
                    case "scalar" -> ISA_SCALAR;
                    case "avx2" -> ISA_AVX2;
                    case "avx512", "avx-512" -> ISA_AVX512;
                    case "avx512-vnni", "avx512_vnni", "avx-512-vnni" -> ISA_AVX512_VNNI;
                    case "neon" -> ISA_NEON;
                    case "neon-dotprod", "neon_dotprod", "dotprod" -> ISA_NEON_DOTPROD;
                    default -> Integer.MIN_VALUE;
                };
                if (requested == Integer.MIN_VALUE) {
                    LOGGER.warn("[GoldLeafNative] Ignoring unknown -Dgoldleaf.native.isa='{}'", isaProp);
                } else {
                    final int applied = (int) setIsaFn.invokeExact(requested);
                    if (applied < 0) {
                        LOGGER.warn("[GoldLeafNative] Requested ISA '{}' unsupported on host CPU; keeping detected ISA", isaProp);
                    }
                }
            }

            final MethodHandle octreeFn = bindRequired(
                linker, lookup, "gl_antixray_octree_mask64",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                true, criticalHeap
            );
            final MethodHandle mode1Fn = bindRequired(
                linker, lookup, "gl_antixray_obfuscate_mode1",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                true, criticalHeap
            );
            final MethodHandle mode2Fn = bindRequired(
                linker, lookup, "gl_antixray_obfuscate_mode2",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                true, criticalHeap
            );
            final MethodHandle lcaEncFn = bindRequired(
                linker, lookup, "gl_lca_encode_flat_bitpack",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                true, criticalHeap
            );
            final MethodHandle lcaPackOrdinalsFn = bindRequired(
                linker, lookup, "gl_lca_pack_ordinals_flat_bitpack",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                true, criticalHeap
            );
            final MethodHandle lcaUnpackFn = bindRequired(
                linker, lookup, "gl_lca_unpack_flat_ordinals",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT
                ),
                true, criticalHeap
            );
            // Non-critical FFM downcall: multi-vein chunk batches (~30-80 us) stay in _thread_in_native with zero GC TTSP risk.
            final MethodHandle oreRasterFn = bindRequired(
                linker, lookup, "gl_ore_rasterize_veins_batch",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                false
            );
            // Non-critical FFM downcall: chunk-scale light propagation (~50-150 us) stays in _thread_in_native.
            final MethodHandle lightComputeFn = bindRequired(
                linker, lookup, "gl_light_compute_chunk",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS
                ),
                false
            );
            final MethodHandle lcaDeltaRoaringFn = bindRequired(
                linker, lookup, "gl_lca_unpack_delta_roaring",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT
                ),
                true, criticalHeap
            );
            // Non-critical FFM downcall: region entity slab K1+K2+K3 evaluation on off-heap pinned buffers.
            final MethodHandle entitySlabEvalFn = bindRequired(
                linker, lookup, "gl_entity_slab_eval_k1k2k3",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT
                ),
                false
            );
            final MethodHandle entitySlabBuildCellsFn = bindRequired(
                linker, lookup, "gl_entity_slab_build_cells",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS
                ),
                false
            );
            final MethodHandle entitySlabEvalRangeFn = bindRequired(
                linker, lookup, "gl_entity_slab_eval_k1k2k3_range",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                false
            );
            final MethodHandle voxelAStarWalkFn = bindRequired(
                linker, lookup, "gl_voxel_astar_walk",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                ),
                false
            );
            // Non-critical FFM downcall: Tier-2 Hybrid K4 INT8 MLP single/batch evaluator.
            final MethodHandle entityK4MlpFn = bindRequired(
                linker, lookup, "gl_entity_k4_mlp_eval_batch",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT
                ),
                false
            );

            final MethodHandle entityTrackerEvalFn = bindRequired(
                linker, lookup, "gl_entity_tracker_eval_batch",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT
                ),
                false
            );

            final MethodHandle parallelMobStepRangeFn = bindRequired(
                linker, lookup, "gl_parallel_mob_step_range",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT
                ),
                false
            );

            final MethodHandle parallelKinematicStepRangeFn = bindRequired(
                linker, lookup, "gl_parallel_kinematic_step_range",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT
                ),
                false
            );

            final MethodHandle sparseVoxelAStarWalkRangeFn = bindRequired(
                linker, lookup, "gl_sparse_voxel_astar_walk_range",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT
                ),
                false
            );

            final MethodHandle sampleLiveDescBatchFn = bindRequired(
                linker, lookup, "gl_sample_live_desc_batch",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS
                ),
                false
            );

            final MethodHandle deflateAvailableFn = bindOptional(
                linker, lookup, "gl_deflate_available",
                FunctionDescriptor.of(ValueLayout.JAVA_INT)
            );
            final MethodHandle deflateCompressBoundFn = bindOptional(
                linker, lookup, "gl_deflate_compress_bound",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
            );
            final MethodHandle deflateCompressFn = bindOptional(
                linker, lookup, "gl_deflate_compress",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS
                )
            );
            final MethodHandle deflateDecompressFn = bindOptional(
                linker, lookup, "gl_deflate_decompress",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS
                )
            );
            final MethodHandle int8AccelProbeFn = bindOptional(
                linker, lookup, "gl_int8_accel_probe",
                FunctionDescriptor.of(ValueLayout.JAVA_INT)
            );
            // Non-critical FFM downcall: multi-section wire + Anti-Xray encode must not stall JVM GC safepoints (ADR-028, ADR-045).
            final MethodHandle lcaEncodeChunkSectionsDirectFn = bindRequired(
                linker, lookup, "gl_lca_encode_chunk_sections_direct",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS
                ),
                false
            );
            // Non-critical FFM downcall: unified io_uring-style SQ/CQ compute ring doorbell (goldleaf-ADR-049 TICKLESS-05).
            final MethodHandle computeRingSubmitFn = bindRequired(
                linker, lookup, "gl_compute_ring_submit",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT
                ),
                false
            );

            final int detectedIsa = (int) activeIsaFn.invokeExact();
            LOGGER.info(
                "[GoldLeafNative] Loaded libgoldleaf_native (abi={}, isa={}, path={})",
                abi, isaDisplayName(detectedIsa), libPath
            );
            return new Handles(
                abi, activeIsaFn, setIsaFn, octreeFn, mode1Fn, mode2Fn,
                lcaEncFn, lcaPackOrdinalsFn, lcaUnpackFn, oreRasterFn, lightComputeFn, lcaDeltaRoaringFn,
                entitySlabEvalFn, entitySlabBuildCellsFn, entitySlabEvalRangeFn,
                voxelAStarWalkFn, entityK4MlpFn, entityTrackerEvalFn, parallelMobStepRangeFn,
                parallelKinematicStepRangeFn, sparseVoxelAStarWalkRangeFn, sampleLiveDescBatchFn,
                deflateAvailableFn, deflateCompressBoundFn, deflateCompressFn, deflateDecompressFn,
                int8AccelProbeFn, lcaEncodeChunkSectionsDirectFn, computeRingSubmitFn
            );
        } catch (final Throwable t) {
            warnOnce("Failed to initialize libgoldleaf_native via JDK 25 FFM; using pure-Java fallback", t);
            return null;
        }
    }

    private static MethodHandle bindRequired(
        final Linker linker,
        final SymbolLookup lookup,
        final String symbolName,
        final FunctionDescriptor descriptor,
        final boolean critical,
        final Linker.Option... options
    ) {
        final MemorySegment symbol = lookup.find(symbolName)
            .orElseThrow(() -> new UnsatisfiedLinkError("Missing native symbol: " + symbolName));
        return critical ? linker.downcallHandle(symbol, descriptor, options)
            : linker.downcallHandle(symbol, descriptor);
    }

    private static MethodHandle bindOptional(
        final Linker linker,
        final SymbolLookup lookup,
        final String symbolName,
        final FunctionDescriptor descriptor
    ) {
        return lookup.find(symbolName)
            .map(symbol -> linker.downcallHandle(symbol, descriptor))
            .orElse(null);
    }

    /**
     * Resolves the classpath resource path for the bundled {@code goldleaf_native} shared library
     * matching the given {@code osName} and {@code osArch}, or {@code null} if unsupported.
     */
    public static String resolveBundledResourcePath(final String osName, final String osArch) {
        return NativeLibraryFallbackCompiler.resolveBundledResourcePath("goldleaf_native", osName, osArch);
    }

    private static NativeLibraryFallbackCompiler.LoadedLibrary<SymbolLookup> loadNativeLookup() throws IOException {
        final String override = System.getProperty("goldleaf.native.lib");
        if (override != null && !override.isBlank()) {
            final Path p = Path.of(override.trim());
            if (Files.isRegularFile(p)) {
                return new NativeLibraryFallbackCompiler.LoadedLibrary<>(
                    p,
                    SymbolLookup.libraryLookup(p, Arena.global()),
                    false
                );
            }
        }
        return NativeLibraryFallbackCompiler.loadWithSourceFallback(
            "goldleaf_native",
            GoldLeafNativeBridge.class,
            System.getProperty("os.name", ""),
            System.getProperty("os.arch", ""),
            path -> SymbolLookup.libraryLookup(path, Arena.global())
        );
    }

    /**
     * Extracts a bundled native library into a content-addressed cache directory so Windows
     * servers (which lock loaded {@code .dll} files against {@code deleteOnExit()}) reuse the
     * same verified file across restarts without leaking temp files.
     */
    public static Path extractToDeterministicCache(final byte[] bytes, final String fileName) throws IOException {
        return NativeLibraryFallbackCompiler.extractToDeterministicCache(bytes, fileName);
    }

    private static void warnOnce(final String message, final Throwable cause) {
        if (WARNED_FAILURE.compareAndSet(false, true)) {
            if (cause != null) {
                LOGGER.warn("[GoldLeafNative] {}", message, cause);
            } else {
                LOGGER.warn("[GoldLeafNative] {}", message);
            }
        }
    }

    public static void clearThreadLocalScratch() {
        MASK_SCRATCH.remove();
        DEFLATE_SCRATCH.remove();
    }
}
