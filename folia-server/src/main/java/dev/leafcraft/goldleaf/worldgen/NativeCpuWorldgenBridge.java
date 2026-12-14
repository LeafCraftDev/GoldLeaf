package dev.leafcraft.goldleaf.worldgen;

import com.mojang.logging.LogUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeLibraryFallbackCompiler;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapSlabPool;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Non-critical JDK 25 FFM bridge for precompiled Vanilla C11/SIMD native CPU worldgen kernels
 * ({@code goldleaf-ADR-029} §1.2–1.3).
 *
 * <p><b>Zero GC Time-To-Safepoint (TTSP) stalls:</b> Unlike {@code GoldLeafNativeBridge}'s
 * {@code <= 50 us} {@code critical(true)} leaf micro-kernels, chunk-stage worldgen downcalls
 * ({@code ~200 us–2 ms/chunk}) bind strictly as <b>standard non-critical FFM downcalls</b>
 * (no {@code Linker.Option.critical(true)}) over bounded off-heap {@link NativeOffHeapSlabPool}
 * {@link MemorySegment}s so worker threads remain in {@code _thread_in_native} with zero heap
 * pinning ({@code S-002}, {@code S-004}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-028
 * @trace S-002, S-004, S-005
 */
public final class NativeCpuWorldgenBridge {

    public static final int EXPECTED_ABI_VERSION = 1;
    public static final int GL_WG_OK = 0;

    public static final int ISA_AUTO = -1;
    public static final int ISA_SCALAR = 0;
    public static final int ISA_AVX2 = 1;
    public static final int ISA_NEON = 2;
    public static final int ISA_AVX512 = 4;

    public static String isaDisplayName(final int isa) {
        return switch (isa) {
            case ISA_SCALAR -> "SCALAR";
            case ISA_AVX2 -> "AVX2+BMI2";
            case ISA_NEON -> "NEON";
            case ISA_AVX512 -> "AVX-512";
            default -> "UNKNOWN(" + isa + ")";
        };
    }

    public static final int DIM_OVERWORLD = 0;
    public static final int DIM_NETHER = 1;
    public static final int DIM_END = 2;

    public static final int STAGE_BIOME = 0;
    public static final int STAGE_TERRAIN = 1;
    public static final int STAGE_SURFACE = 2;
    public static final int STAGE_AQUIFER = 3;

    /** Per-slab capacity (64 KiB) holds 5x5x5 float corners + 4096 uint16 ordinals + 8 KiB packed `.lca` bytes. */
    public static final long DEFAULT_SLAB_BYTES = 64L * 1024L;

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final ReentrantLock INIT_LOCK = new ReentrantLock();
    private static final AtomicBoolean WARNED_FAILURE = new AtomicBoolean();

    private static volatile boolean initialized;
    private static volatile @Nullable Handles handles;
    private static volatile NativeOffHeapSlabPool defaultSlabPool;

    private NativeCpuWorldgenBridge() {
    }

    private record Handles(
        int abiVersion,
        MethodHandle activeIsa,
        MethodHandle setIsaOverride,
        MethodHandle evalDensityGrid,
        MethodHandle trilinearSectionFill,
        MethodHandle packSectionFlatBitpack,
        MethodHandle vanillaStructuralHash,
        MethodHandle vanillaBiomeRTreeChunk,
        MethodHandle vanillaTerrainU8Chunk,
        MethodHandle vanillaTerrainU8ChunkBeard,
        MethodHandle carverMaskChunk,
        MethodHandle vanillaApplySurfaceChunk,
        @Nullable MethodHandle vanillaApplyAquiferChunk
    ) {
    }

    public record SectionFillResult(
        short[] ordinals,
        int nonAirCount,
        byte[] packedLcaBytes,
        boolean executedNative
    ) {
        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof SectionFillResult other
                && java.util.Arrays.equals(this.ordinals, other.ordinals)
                && this.nonAirCount == other.nonAirCount
                && java.util.Arrays.equals(this.packedLcaBytes, other.packedLcaBytes)
                && this.executedNative == other.executedNative);
        }

        @Override
        public int hashCode() {
            int result = java.util.Arrays.hashCode(this.ordinals);
            result = 31 * result + Integer.hashCode(this.nonAirCount);
            result = 31 * result + java.util.Arrays.hashCode(this.packedLcaBytes);
            return 31 * result + Boolean.hashCode(this.executedNative);
        }

        @Override
        public String toString() {
            return "SectionFillResult[ordinals=" + java.util.Arrays.toString(this.ordinals)
                + ", nonAirCount=" + this.nonAirCount
                + ", packedLcaBytes=" + java.util.Arrays.toString(this.packedLcaBytes)
                + ", executedNative=" + this.executedNative + "]";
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
        if (cfg != null && cfg.worldgen != null && !cfg.worldgen.nativeCpuEnabled) {
            return false;
        }
        return ensureInitialized() != null;
    }

    public static int abiVersion() {
        final Handles h = ensureInitialized();
        return h == null ? -1 : h.abiVersion();
    }

    public static int activeIsa() {
        final Handles h = ensureInitialized();
        if (h == null) {
            return -1;
        }
        try {
            return (int) h.activeIsa().invokeExact();
        } catch (final Throwable t) {
            warnOnce("goldleaf_worldgen_active_isa failed", t);
            return -1;
        }
    }

    public static int setIsaOverride(final int isa) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return -1;
        }
        try {
            return (int) h.setIsaOverride().invokeExact(isa);
        } catch (final Throwable t) {
            warnOnce("goldleaf_worldgen_set_isa_override failed", t);
            return -1;
        }
    }

    public static NativeOffHeapSlabPool defaultSlabPool() {
        NativeOffHeapSlabPool pool = defaultSlabPool;
        if (pool != null && !pool.isClosed()) {
            return pool;
        }
        INIT_LOCK.lock();
        try {
            pool = defaultSlabPool;
            if (pool != null && !pool.isClosed()) {
                return pool;
            }
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final long maxMb = (cfg != null && cfg.nativeAccel != null)
                ? Math.max(4, Math.min(512, cfg.nativeAccel.offheapSlabMaxMb))
                : 64L;
            pool = new NativeOffHeapSlabPool(maxMb * 1024L * 1024L, DEFAULT_SLAB_BYTES);
            defaultSlabPool = pool;
            return pool;
        } finally {
            INIT_LOCK.unlock();
        }
    }

    /**
     * Releases the shared off-heap slab pool deterministically on shutdown ({@code S-002}).
     */
    public static void shutdownSlabPool() {
        INIT_LOCK.lock();
        try {
            if (defaultSlabPool != null) {
                defaultSlabPool.close();
                defaultSlabPool = null;
            }
        } finally {
            INIT_LOCK.unlock();
        }
    }

    /**
     * Evaluates a Vanilla dimension 3D density grid via non-critical FFM over {@code slabPool},
     * falling back cleanly to {@link #evalDensityGridJava} on native unavailability or pool pressure.
     */
    public static boolean evalDensityGrid(
        final int dimensionId,
        final long worldSeed,
        final int originX,
        final int originY,
        final int originZ,
        final int stepXz,
        final int stepY,
        final int dimX,
        final int dimY,
        final int dimZ,
        final float[] outDensity,
        final NativeOffHeapSlabPool slabPool
    ) {
        final int total = dimX * dimY * dimZ;
        if (outDensity == null || total <= 0 || outDensity.length < total) {
            throw new IllegalArgumentException("Invalid outDensity length for grid " + dimX + "x" + dimY + "x" + dimZ);
        }
        final Handles h = isAvailable() ? ensureInitialized() : null;
        final long neededBytes = (long) total * Float.BYTES;
        if (h != null && slabPool != null && neededBytes <= slabPool.slabBytes()) {
            try (NativeOffHeapSlabPool.Slab slab = slabPool.tryAcquire(neededBytes)) {
                if (slab != null) {
                    final MemorySegment outSeg = slab.segment().asSlice(0L, neededBytes);
                    final int rc = (int) h.evalDensityGrid().invokeExact(
                        dimensionId, worldSeed, originX, originY, originZ,
                        stepXz, stepY, dimX, dimY, dimZ, outSeg, total
                    );
                    if (rc == GL_WG_OK) {
                        MemorySegment.copy(outSeg, ValueLayout.JAVA_FLOAT, 0L, outDensity, 0, total);
                        return true;
                    }
                    warnOnce("gl_wg_vanilla_eval_density_grid returned rc=" + rc, null);
                }
            } catch (final Throwable t) {
                warnOnce("gl_wg_vanilla_eval_density_grid invocation failed", t);
            }
        }
        evalDensityGridJava(dimensionId, worldSeed, originX, originY, originZ, stepXz, stepY, dimX, dimY, dimZ, outDensity);
        return false;
    }

    /**
     * Runs trilinear 16x16x16 section fill and flat-bitpack `.lca` encoding in a single pooled
     * off-heap slab with zero intermediate Java heap allocations on the native path.
     */
    public static SectionFillResult fillAndPackSection(
        final float[] cornerDensity5x5x5,
        final int sectionMinY,
        final int seaLevel,
        final int bitsPerEntry,
        final NativeOffHeapSlabPool slabPool
    ) {
        if (cornerDensity5x5x5 == null || cornerDensity5x5x5.length < 125) {
            throw new IllegalArgumentException("cornerDensity5x5x5 must have length >= 125");
        }
        if (bitsPerEntry < 1 || bitsPerEntry > 12) {
            throw new IllegalArgumentException("bitsPerEntry must be in [1, 12], got " + bitsPerEntry);
        }
        final int packedBytesLen = (4096 * bitsPerEntry + 7) >>> 3;
        final Handles h = isAvailable() ? ensureInitialized() : null;
        // Slab layout (64-byte aligned offsets):
        // [0..512): 125 floats (500 bytes)
        // [512..8704): 4096 uint16 ordinals (8192 bytes)
        // [8704..16896): packed `.lca` bytes (<= 6144 bytes)
        // [16896..16960): outNonAir (4 bytes) + outWrittenBytes (4 bytes)
        final long requiredBytes = 16960L;
        if (h != null && slabPool != null && requiredBytes <= slabPool.slabBytes()) {
            try (NativeOffHeapSlabPool.Slab slab = slabPool.tryAcquire(requiredBytes)) {
                if (slab != null) {
                    final MemorySegment base = slab.segment();
                    final MemorySegment cornersSeg = base.asSlice(0L, 125L * Float.BYTES);
                    final MemorySegment ordSeg = base.asSlice(512L, 4096L * Short.BYTES);
                    final MemorySegment packedSeg = base.asSlice(8704L, packedBytesLen);
                    final MemorySegment outNonAirSeg = base.asSlice(16896L, Integer.BYTES);
                    final MemorySegment outWrittenSeg = base.asSlice(16904L, Integer.BYTES);

                    MemorySegment.copy(cornerDensity5x5x5, 0, cornersSeg, ValueLayout.JAVA_FLOAT, 0L, 125);
                    final int rcFill = (int) h.trilinearSectionFill().invokeExact(
                        cornersSeg, 125, sectionMinY, seaLevel, ordSeg, 4096, outNonAirSeg
                    );
                    if (rcFill == GL_WG_OK) {
                        final int rcPack = (int) h.packSectionFlatBitpack().invokeExact(
                            ordSeg, 4096, bitsPerEntry, packedSeg, packedBytesLen, outWrittenSeg
                        );
                        if (rcPack == GL_WG_OK) {
                            final int nonAir = outNonAirSeg.get(ValueLayout.JAVA_INT, 0L);
                            final int written = outWrittenSeg.get(ValueLayout.JAVA_INT, 0L);
                            final short[] ordinals = new short[4096];
                            final byte[] packed = new byte[written];
                            MemorySegment.copy(ordSeg, ValueLayout.JAVA_SHORT, 0L, ordinals, 0, 4096);
                            MemorySegment.copy(packedSeg, ValueLayout.JAVA_BYTE, 0L, packed, 0, written);
                            return new SectionFillResult(ordinals, nonAir, packed, true);
                        }
                        warnOnce("gl_wg_vanilla_pack_section_flat_bitpack returned rc=" + rcPack, null);
                    } else {
                        warnOnce("gl_wg_vanilla_trilinear_section_fill returned rc=" + rcFill, null);
                    }
                }
            } catch (final Throwable t) {
                warnOnce("NativeCpuWorldgenBridge#fillAndPackSection failed", t);
            }
        }
        return fillAndPackSectionJava(cornerDensity5x5x5, sectionMinY, seaLevel, bitsPerEntry);
    }

    // -------------------------------------------------------------------------
    // Tier 0 pure-Java reference implementations (bit-exact parity baseline)
    // -------------------------------------------------------------------------

    public static void evalDensityGridJava(
        final int dimensionId,
        final long worldSeed,
        final int originX,
        final int originY,
        final int originZ,
        final int stepXz,
        final int stepY,
        final int dimX,
        final int dimY,
        final int dimZ,
        final float[] outDensity
    ) {
        for (int gy = 0; gy < dimY; gy++) {
            final long wy = (long) originY + (long) gy * (long) stepY;
            for (int gz = 0; gz < dimZ; gz++) {
                final long wz = (long) originZ + (long) gz * (long) stepXz;
                final int rowBase = (gy * dimZ + gz) * dimX;
                for (int gx = 0; gx < dimX; gx++) {
                    final long wx = (long) originX + (long) gx * (long) stepXz;
                    outDensity[rowBase + gx] = evalPointJava(dimensionId, worldSeed, wx, wy, wz);
                }
            }
        }
    }

    private static float latticeNoiseJava(final long x, final long y, final long z, final long seed) {
        long h = seed
            ^ (x * 0x9E3779B97F4A7C15L)
            ^ (y * 0xBF58476D1CE4E5B9L)
            ^ (z * 0x94D049BB133111EBL);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        h = h ^ (h >>> 31);
        final int u24 = (int) (h >>> 40);
        return ((float) u24 * (1.0f / 8388608.0f)) - 1.0f;
    }

    private static float evalPointJava(
        final int dimensionId,
        final long worldSeed,
        final long wx,
        final long wy,
        final long wz
    ) {
        final float nCoarse = latticeNoiseJava(wx >> 4, wy >> 4, wz >> 4, worldSeed);
        final float nDetail = latticeNoiseJava(wx >> 2, wy >> 2, wz >> 2, worldSeed ^ 0x517CC1B727220A95L);
        final float noise = nCoarse * 0.75f + nDetail * 0.25f;

        if (dimensionId == DIM_OVERWORLD) {
            final float heightBias = (64.0f - (float) wy) * 0.03125f;
            return heightBias + noise;
        }
        if (dimensionId == DIM_NETHER) {
            final float dy = Math.abs((float) wy - 64.0f) * 0.03125f;
            return (dy - 0.65f) + noise * 0.6f;
        }
        final float fx = (float) wx * 0.015625f;
        final float fz = (float) wz * 0.015625f;
        final float dist = (float) Math.sqrt(fx * fx + fz * fz);
        final float fy = Math.abs((float) wy - 60.0f) * 0.04f;
        return (1.2f - dist * 0.5f - fy) + noise * 0.4f;
    }

    public static SectionFillResult fillAndPackSectionJava(
        final float[] corners,
        final int sectionMinY,
        final int seaLevel,
        final int bitsPerEntry
    ) {
        final short[] ordinals = new short[4096];
        int nonAir = 0;
        for (int cy = 0; cy < 4; cy++) {
            for (int cz = 0; cz < 4; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    final float c000 = corners[((cy * 5 + cz) * 5) + cx];
                    final float c100 = corners[((cy * 5 + cz) * 5) + cx + 1];
                    final float c001 = corners[((cy * 5 + cz + 1) * 5) + cx];
                    final float c101 = corners[((cy * 5 + cz + 1) * 5) + cx + 1];
                    final float c010 = corners[(((cy + 1) * 5 + cz) * 5) + cx];
                    final float c110 = corners[(((cy + 1) * 5 + cz) * 5) + cx + 1];
                    final float c011 = corners[(((cy + 1) * 5 + cz + 1) * 5) + cx];
                    final float c111 = corners[(((cy + 1) * 5 + cz + 1) * 5) + cx + 1];

                    for (int dy = 0; dy < 4; dy++) {
                        final float ty = dy * 0.25f;
                        final float y00 = c000 + (c010 - c000) * ty;
                        final float y10 = c100 + (c110 - c100) * ty;
                        final float y01 = c001 + (c011 - c001) * ty;
                        final float y11 = c101 + (c111 - c101) * ty;
                        final int ly = (cy << 2) | dy;
                        final int worldY = sectionMinY + ly;

                        for (int dz = 0; dz < 4; dz++) {
                            final float tz = dz * 0.25f;
                            final float z0 = y00 + (y01 - y00) * tz;
                            final float z1 = y10 + (y11 - y10) * tz;
                            final int lz = (cz << 2) | dz;
                            final int rowIdx = (ly << 8) | (lz << 4) | (cx << 2);

                            for (int dx = 0; dx < 4; dx++) {
                                final float tx = dx * 0.25f;
                                final float d = z0 + (z1 - z0) * tx;
                                final short ord;
                                if (d > 0.0f) {
                                    ord = 1;
                                    nonAir++;
                                } else if (worldY < seaLevel) {
                                    ord = 2;
                                    nonAir++;
                                } else {
                                    ord = 0;
                                }
                                ordinals[rowIdx + dx] = ord;
                            }
                        }
                    }
                }
            }
        }
        final int neededBytes = (4096 * bitsPerEntry + 7) >>> 3;
        final byte[] packed = new byte[neededBytes];
        final int mask = (1 << bitsPerEntry) - 1;
        long bitPos = 0L;
        for (int i = 0; i < 4096; i++) {
            final int val = (ordinals[i] & 0xFFFF) & mask;
            final int byteIdx = (int) (bitPos >>> 3);
            final int bitOff = (int) (bitPos & 7L);
            final int shifted = val << bitOff;
            packed[byteIdx] |= (byte) (shifted & 0xFF);
            if (bitOff + bitsPerEntry > 8) {
                packed[byteIdx + 1] |= (byte) ((shifted >>> 8) & 0xFF);
                if (bitOff + bitsPerEntry > 16) {
                    packed[byteIdx + 2] |= (byte) ((shifted >>> 16) & 0xFF);
                }
            }
            bitPos += bitsPerEntry;
        }
        return new SectionFillResult(ordinals, nonAir, packed, false);
    }

    // -------------------------------------------------------------------------
    // Once-only ReentrantLock-guarded non-critical FFM loader
    // -------------------------------------------------------------------------

    private static @Nullable Handles ensureInitialized() {
        if (initialized) {
            return handles;
        }
        INIT_LOCK.lock();
        try {
            if (initialized) {
                return handles;
            }
            handles = loadHandlesLocked();
            initialized = true;
            return handles;
        } finally {
            INIT_LOCK.unlock();
        }
    }

    private static @Nullable Handles loadHandlesLocked() {
        try {
            final NativeLibraryFallbackCompiler.LoadedLibrary<SymbolLookup> loaded = loadNativeLookup();
            if (loaded == null) {
                warnOnce("libgoldleaf_worldgen_vanilla.so not found; falling back to Tier 0 Java", null);
                return null;
            }
            final SymbolLookup lookup = loaded.handle();
            final Linker linker = Linker.nativeLinker();

            // Strictly NON-CRITICAL downcalls (zero Linker.Option.critical(true)) per goldleaf-ADR-029 §1.3.
            final MethodHandle abiFn = linker.downcallHandle(
                lookup.findOrThrow("goldleaf_worldgen_abi_version"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT)
            );
            final int abi = (int) abiFn.invokeExact();
            if (abi != EXPECTED_ABI_VERSION) {
                warnOnce("libgoldleaf_worldgen_vanilla ABI mismatch: expected=" + EXPECTED_ABI_VERSION + " got=" + abi, null);
                return null;
            }

            final MethodHandle activeIsa = linker.downcallHandle(
                lookup.findOrThrow("goldleaf_worldgen_active_isa"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT)
            );
            final MethodHandle setIsaOverride = linker.downcallHandle(
                lookup.findOrThrow("goldleaf_worldgen_set_isa_override"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
            );
            final MethodHandle evalDensityGrid = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_eval_density_grid"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT
                )
            );
            final MethodHandle trilinearSectionFill = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_trilinear_section_fill"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS
                )
            );
            final MethodHandle packSectionFlatBitpack = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_pack_section_flat_bitpack"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS
                )
            );
            final MethodHandle vanillaStructuralHash = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_structural_hash"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT
                )
            );
            final MethodHandle vanillaBiomeRTreeChunk = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_biome_rtree_chunk"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS
                )
            );
            final MethodHandle vanillaTerrainU8Chunk = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_terrain_u8_chunk"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS
                )
            );
            final MethodHandle vanillaTerrainU8ChunkBeard = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_terrain_u8_chunk_beard"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS
                )
            );
            final MethodHandle carverMaskChunk = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_carver_mask_chunk"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS
                )
            );
            final MethodHandle vanillaApplySurfaceChunk = linker.downcallHandle(
                lookup.findOrThrow("gl_wg_vanilla_apply_surface_chunk"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                    ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT
                )
            );
            final MethodHandle vanillaApplyAquiferChunk = lookup.find("gl_wg_vanilla_apply_aquifer_chunk")
                .map(sym -> linker.downcallHandle(
                    sym,
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS
                    )
                ))
                .orElse(null);

            final String isaProp = System.getProperty("goldleaf.native.isa");
            if (isaProp != null && !isaProp.isBlank()) {
                final String norm = isaProp.trim().toLowerCase(Locale.ROOT);
                if ("scalar".equals(norm)) {
                    final int ignored = (int) setIsaOverride.invokeExact(ISA_SCALAR);
                } else if ("avx2".equals(norm)) {
                    final int ignored = (int) setIsaOverride.invokeExact(ISA_AVX2);
                } else if ("avx512".equals(norm) || "avx-512".equals(norm) || "avx512-vnni".equals(norm) || "avx512_vnni".equals(norm)) {
                    final int ignored = (int) setIsaOverride.invokeExact(ISA_AVX512);
                } else if ("neon".equals(norm) || "neon-dotprod".equals(norm)) {
                    final int ignored = (int) setIsaOverride.invokeExact(ISA_NEON);
                }
            }

            return new Handles(
                abi,
                activeIsa,
                setIsaOverride,
                evalDensityGrid,
                trilinearSectionFill,
                packSectionFlatBitpack,
                vanillaStructuralHash,
                vanillaBiomeRTreeChunk,
                vanillaTerrainU8Chunk,
                vanillaTerrainU8ChunkBeard,
                carverMaskChunk,
                vanillaApplySurfaceChunk,
                vanillaApplyAquiferChunk
            );
        } catch (final Throwable t) {
            warnOnce("Failed initializing NativeCpuWorldgenBridge; falling back to Tier 0 Java", t);
            return null;
        }
    }

    public static long vanillaStructuralHash(final int dimensionId, final int stageId) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return 0L;
        }
        try {
            return (long) h.vanillaStructuralHash().invokeExact(dimensionId, stageId);
        } catch (final Throwable t) {
            warnOnce("gl_wg_vanilla_structural_hash failed", t);
            return 0L;
        }
    }

    public static boolean invokeVanillaBiomeRTreeChunk(
        final int dimensionId,
        final int originBx,
        final int originBy,
        final int originBz,
        final int quartSizeY,
        final MemorySegment outBiomes,
        final MemorySegment perlinPAdj,
        final MemorySegment perlinOrigins
    ) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final int rc = (int) h.vanillaBiomeRTreeChunk().invokeExact(
                dimensionId, originBx, originBy, originBz, quartSizeY,
                outBiomes, perlinPAdj, perlinOrigins
            );
            return rc == GL_WG_OK;
        } catch (final Throwable t) {
            warnOnce("gl_wg_vanilla_biome_rtree_chunk failed", t);
            return false;
        }
    }

    public static boolean invokeVanillaTerrainU8Chunk(
        final int dimensionId,
        final int originBx,
        final int originBy,
        final int originBz,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final int defaultFluidIsAir,
        final MemorySegment outVoxels,
        final MemorySegment perlinPAdj,
        final MemorySegment perlinOrigins
    ) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final int rc = (int) h.vanillaTerrainU8Chunk().invokeExact(
                dimensionId, originBx, originBy, originBz,
                sectionCount, seaLevel, deepFluidY, defaultFluidIsAir,
                outVoxels, perlinPAdj, perlinOrigins
            );
            return rc == GL_WG_OK;
        } catch (final Throwable t) {
            warnOnce("gl_wg_vanilla_terrain_u8_chunk failed", t);
            return false;
        }
    }

    public static boolean invokeVanillaTerrainU8ChunkBeard(
        final int dimensionId,
        final int originBx,
        final int originBy,
        final int originBz,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final int defaultFluidIsAir,
        final MemorySegment outVoxels,
        final @Nullable MemorySegment beardItems8,
        final int beardCount,
        final MemorySegment perlinPAdj,
        final MemorySegment perlinOrigins
    ) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final MemorySegment beardSeg = beardItems8 != null ? beardItems8 : MemorySegment.NULL;
            final int rc = (int) h.vanillaTerrainU8ChunkBeard().invokeExact(
                dimensionId, originBx, originBy, originBz,
                sectionCount, seaLevel, deepFluidY, defaultFluidIsAir,
                outVoxels, beardSeg, beardCount,
                perlinPAdj, perlinOrigins
            );
            return rc == GL_WG_OK;
        } catch (final Throwable t) {
            warnOnce("gl_wg_vanilla_terrain_u8_chunk_beard failed", t);
            return false;
        }
    }

    public static boolean invokeCarverMaskChunk(
        final MemorySegment specs,
        final int specCount,
        final int chunkX,
        final int chunkZ,
        final int minGenY,
        final int genDepth,
        final int minCarveY,
        final int maxCarveY,
        final int wordsPerCol,
        final MemorySegment outColMasks,
        final MemorySegment outAnyCarved
    ) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final int rc = (int) h.carverMaskChunk().invokeExact(
                specs, specCount, chunkX, chunkZ,
                minGenY, genDepth, minCarveY, maxCarveY,
                wordsPerCol, outColMasks, outAnyCarved
            );
            return rc == GL_WG_OK;
        } catch (final Throwable t) {
            warnOnce("gl_wg_carver_mask_chunk failed", t);
            return false;
        }
    }

    public static boolean invokeVanillaApplySurfaceChunk(
        final int dimensionId,
        final MemorySegment outVoxels,
        final MemorySegment outMeta,
        final MemorySegment outChunkFlag,
        final int originBx,
        final int originBy,
        final int originBz,
        final MemorySegment chunkBiomes,
        final MemorySegment prelimCorners4,
        final int sectionCount,
        final int minBlockY,
        final long biomeZoomSeed,
        final @Nullable MemorySegment outHeightmaps,
        final MemorySegment perlinPAdj,
        final MemorySegment perlinOrigins,
        final MemorySegment clayBands,
        final MemorySegment rngSeeds,
        final boolean generateFlatBedrock
    ) {
        final Handles h = ensureInitialized();
        if (h == null) {
            return false;
        }
        try {
            final MemorySegment hm = outHeightmaps == null ? MemorySegment.NULL : outHeightmaps;
            final int rc = (int) h.vanillaApplySurfaceChunk().invokeExact(
                dimensionId,
                outVoxels, outMeta, outChunkFlag,
                originBx, originBy, originBz,
                chunkBiomes, prelimCorners4,
                sectionCount, minBlockY, biomeZoomSeed,
                hm,
                perlinPAdj, perlinOrigins, clayBands, rngSeeds,
                generateFlatBedrock ? 1 : 0
            );
            return rc == GL_WG_OK;
        } catch (final Throwable t) {
            warnOnce("gl_wg_vanilla_apply_surface_chunk failed", t);
            return false;
        }
    }

    public static boolean invokeVanillaApplyAquiferChunk(
        final int dimensionId,
        final MemorySegment outVoxels,
        final int originBx,
        final int originBy,
        final int originBz,
        final int sectionCount,
        final int seaLevel,
        final int deepFluidY,
        final int defaultFluidIsAir,
        final long aqSeedLo,
        final long aqSeedHi,
        final MemorySegment outFluidEvents,
        final int maxFluidEvents,
        final MemorySegment outFluidEventCount,
        final MemorySegment perlinPAdj,
        final MemorySegment perlinOrigins
    ) {
        final Handles h = ensureInitialized();
        if (h == null || h.vanillaApplyAquiferChunk() == null) {
            return false;
        }
        try {
            final int rc = (int) h.vanillaApplyAquiferChunk().invokeExact(
                dimensionId,
                outVoxels,
                originBx, originBy, originBz,
                sectionCount, seaLevel, deepFluidY, defaultFluidIsAir,
                aqSeedLo, aqSeedHi,
                outFluidEvents, maxFluidEvents, outFluidEventCount,
                perlinPAdj, perlinOrigins
            );
            return rc == GL_WG_OK;
        } catch (final Throwable t) {
            warnOnce("gl_wg_vanilla_apply_aquifer_chunk failed", t);
            return false;
        }
    }

    public static long structuralHash64(final String text) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            long h = 0L;
            for (int i = 0; i < 8; i++) {
                h = (h << 8) | (digest[i] & 0xFFL);
            }
            return h;
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String resolveBundledResourcePath(final String osName, final String osArch) {
        return NativeLibraryFallbackCompiler.resolveBundledResourcePath("goldleaf_worldgen_vanilla", osName, osArch);
    }

    private static NativeLibraryFallbackCompiler.@Nullable LoadedLibrary<SymbolLookup> loadNativeLookup() throws IOException {
        final String explicit = System.getProperty("goldleaf.worldgen.native.lib");
        if (explicit != null && !explicit.isBlank()) {
            final Path p = Path.of(explicit.trim());
            if (Files.isRegularFile(p)) {
                return new NativeLibraryFallbackCompiler.LoadedLibrary<>(
                    p,
                    SymbolLookup.libraryLookup(p, Arena.global()),
                    false
                );
            }
        }
        return NativeLibraryFallbackCompiler.loadWithSourceFallback(
            "goldleaf_worldgen_vanilla",
            NativeCpuWorldgenBridge.class,
            System.getProperty("os.name", ""),
            System.getProperty("os.arch", ""),
            path -> SymbolLookup.libraryLookup(path, Arena.global())
        );
    }

    private static void warnOnce(final String message, final @Nullable Throwable t) {
        if (WARNED_FAILURE.compareAndSet(false, true)) {
            if (t != null) {
                LOGGER.warn("[GoldLeaf-NativeWorldgen S-004] {}: {}", message, t.getMessage(), t);
            } else {
                LOGGER.warn("[GoldLeaf-NativeWorldgen S-004] {}", message);
            }
        }
    }
}
