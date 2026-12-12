package dev.leafcraft.goldleaf.worldgen;

import com.mojang.logging.LogUtils;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.util.valueproviders.ClampedNormalFloat;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.FloatProvider;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.util.valueproviders.TrapezoidFloat;
import net.minecraft.util.valueproviders.UniformFloat;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.util.valueproviders.VeryBiasedToBottomInt;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Off-tick native C11 {@code CaveWorldCarver} + {@code CanyonWorldCarver} mask accelerator
 * bridging {@code NoiseBasedChunkGenerator#generateCarversLazy} to
 * {@link NativeCpuWorldgenBridge#invokeCarverMaskChunk}.
 *
 * <p>Packs uniform carver descriptors into fixed 192-byte {@code GlCarverSpec} structs cached per
 * {@code (carverList, baseSeed, minGenY, genDepth)} and fails closed ({@code return false}) on any
 * unsupported custom carver or value provider ({@code S-004}).
 *
 * @governedBy goldleaf-ADR-029
 * @governedBy goldleaf-ADR-028
 * @trace S-002
 * @trace S-004
 * @trace S-005
 */
public final class NativeCpuCarverAccelerator {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    private static final int CARVER_SPEC_BYTES = 192;
    private static final int MAX_SPEC_COUNT = 16;

    private static final int KIND_CAVE = 0;
    private static final int KIND_CANYON = 1;

    private static final int INT_PROV_CONST = 0;
    private static final int INT_PROV_UNIFORM = 1;
    private static final int INT_PROV_VERY_BIASED = 2;

    private static final int FLT_PROV_CONST = 0;
    private static final int FLT_PROV_UNIFORM = 1;
    private static final int FLT_PROV_TRAPEZOID = 2;
    private static final int FLT_PROV_CLAMPED_NORMAL = 3;

    private static final int FLAG_WEIRD_THICKNESS_BIAS = 1;

    private record SpecCacheKey(int listIdentity, long baseSeed, int minGenY, int genDepth) {
    }

    private record CachedSpecs(boolean supported, int specCount, byte @Nullable [] packedBytes) {
        static final CachedSpecs UNSUPPORTED = new CachedSpecs(false, 0, null);

        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof CachedSpecs other
                && this.supported == other.supported
                && this.specCount == other.specCount
                && java.util.Arrays.equals(this.packedBytes, other.packedBytes));
        }

        @Override
        public int hashCode() {
            int result = Boolean.hashCode(this.supported);
            result = 31 * result + Integer.hashCode(this.specCount);
            result = 31 * result + java.util.Arrays.hashCode(this.packedBytes);
            return result;
        }

        @Override
        public String toString() {
            return "CachedSpecs[supported=" + this.supported
                + ", specCount=" + this.specCount
                + ", packedBytesLen=" + (this.packedBytes != null ? this.packedBytes.length : -1) + "]";
        }
    }

    private static final ConcurrentHashMap<SpecCacheKey, CachedSpecs> SPEC_CACHE = new ConcurrentHashMap<>(16);

    private static final ThreadLocal<CarverScratch> THREAD_SCRATCH = ThreadLocal.withInitial(CarverScratch::new);

    /**
     * Releases the calling thread's direct-buffer scratch arena ({@code S-002}).
     */
    public static void clearCurrentThreadScratch() {
        THREAD_SCRATCH.remove();
    }

    private static final class CarverScratch {
        final ByteBuffer specsBuf = ByteBuffer.allocateDirect(MAX_SPEC_COUNT * CARVER_SPEC_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        final MemorySegment specsSeg = MemorySegment.ofBuffer(this.specsBuf);
        final ByteBuffer anyCarvedBuf = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        final MemorySegment anyCarvedSeg = MemorySegment.ofBuffer(this.anyCarvedBuf);
        ByteBuffer colMaskBuf = ByteBuffer.allocateDirect(256 * 16 * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer colMaskInts = this.colMaskBuf.asIntBuffer();
        MemorySegment colMaskSeg = MemorySegment.ofBuffer(this.colMaskBuf);

        void ensureColMaskInts(final int neededInts) {
            final int neededBytes = neededInts * Integer.BYTES;
            if (this.colMaskBuf.capacity() < neededBytes) {
                this.colMaskBuf = ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.LITTLE_ENDIAN);
                this.colMaskInts = this.colMaskBuf.asIntBuffer();
                this.colMaskSeg = MemorySegment.ofBuffer(this.colMaskBuf);
            }
        }
    }

    private NativeCpuCarverAccelerator() {
    }

    /**
     * Attempts to populate {@code mask} natively via {@code gl_wg_carver_mask_chunk}.
     * Returns {@code true} if handled bit-exactly in C11, or {@code false} to fall back to Java.
     */
    public static boolean tryComputeCarverMask(
        final List<WorldCarver> uniformCarvers,
        final WorldGenerationContext context,
        final long baseSeed,
        final int chunkX,
        final int chunkZ,
        final CarvingMask mask
    ) {
        if (uniformCarvers == null || context == null || mask == null) {
            return false;
        }
        if (uniformCarvers.isEmpty()) {
            return true;
        }
        if (!NativeCpuWorldgenBridge.isAvailable()) {
            return false;
        }
        final int minGenY = context.getMinGenY();
        final int genDepth = context.getGenDepth();
        if (genDepth <= 0 || genDepth > 512) {
            return false;
        }
        final int specCount = uniformCarvers.size();
        if (specCount > MAX_SPEC_COUNT) {
            return false;
        }
        final SpecCacheKey key = new SpecCacheKey(System.identityHashCode(uniformCarvers), baseSeed, minGenY, genDepth);
        CachedSpecs cached = SPEC_CACHE.get(key);
        if (cached == null) {
            cached = compileSpecs(uniformCarvers, context, baseSeed);
            if (SPEC_CACHE.size() > 256) {
                SPEC_CACHE.clear();
            }
            SPEC_CACHE.put(key, cached);
        }
        if (!cached.supported() || cached.packedBytes() == null) {
            return false;
        }

        final int wordsPerCol = (genDepth + 31) >>> 5;
        final CarverScratch scratch = THREAD_SCRATCH.get();
        scratch.ensureColMaskInts(256 * wordsPerCol);
        scratch.specsBuf.clear();
        scratch.specsBuf.put(cached.packedBytes());
        scratch.anyCarvedBuf.putInt(0, 0);

        final boolean ok = NativeCpuWorldgenBridge.invokeCarverMaskChunk(
            scratch.specsSeg,
            cached.specCount(),
            chunkX,
            chunkZ,
            minGenY,
            genDepth,
            mask.minY(),
            mask.maxY(),
            wordsPerCol,
            scratch.colMaskSeg,
            scratch.anyCarvedSeg
        );
        if (!ok) {
            return false;
        }
        if (scratch.anyCarvedBuf.getInt(0) != 0) {
            mask.goldleaf$installFromColumnMasks(scratch.colMaskInts, minGenY, wordsPerCol);
        }
        return true;
    }

    private static CachedSpecs compileSpecs(
        final List<WorldCarver> uniformCarvers,
        final WorldGenerationContext context,
        final long baseSeed
    ) {
        final int count = uniformCarvers.size();
        final byte[] out = new byte[count * CARVER_SPEC_BYTES];
        final ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            final WorldCarver carver = uniformCarvers.get(i);
            final int baseOff = i * CARVER_SPEC_BYTES;
            final long carverSeed = baseSeed + i;
            final long[] scales = computeLargeFeatureScales(carverSeed);
            bb.putLong(baseOff, carverSeed);
            bb.putLong(baseOff + 8, scales[0]);
            bb.putLong(baseOff + 16, scales[1]);
            if (carver instanceof CaveWorldCarver cave) {
                if (cave.getRange() != 4) {
                    return CachedSpecs.UNSUPPORTED;
                }
                final int[] yBounds = resolveUniformHeight(cave.y(), context);
                final int[] countProv = encodeIntProvider(cave.count());
                if (yBounds == null || countProv == null) {
                    return CachedSpecs.UNSUPPORTED;
                }
                bb.putInt(baseOff + 24, KIND_CAVE);
                bb.putInt(baseOff + 28, (cave.getRange() * 2 - 1) * 16);
                bb.putFloat(baseOff + 32, cave.probability());
                bb.putInt(baseOff + 36, yBounds[0]);
                bb.putInt(baseOff + 40, yBounds[1]);
                bb.putInt(baseOff + 44, cave.weirdThicknessBias() ? FLAG_WEIRD_THICKNESS_BIAS : 0);
                bb.putInt(baseOff + 48, countProv[0]);
                bb.putInt(baseOff + 52, countProv[1]);
                bb.putInt(baseOff + 56, countProv[2]);
                bb.putInt(baseOff + 60, 0);
                bb.putFloat(baseOff + 64, 0.0f);
                bb.putFloat(baseOff + 68, 0.0f);
                if (!writeFloatProvider(bb, baseOff + 72, cave.horizontalRadiusMultiplier())
                    || !writeFloatProvider(bb, baseOff + 92, cave.verticalRadiusMultiplier())
                    || !writeFloatProvider(bb, baseOff + 112, cave.startVerticalRadiusMultiplier())
                    || !writeFloatProvider(bb, baseOff + 132, cave.floorLevel())
                    || !writeFloatProvider(bb, baseOff + 152, cave.roomVerticalRadiusMultiplier())
                    || !writeFloatProvider(bb, baseOff + 172, cave.thickness())) {
                    return CachedSpecs.UNSUPPORTED;
                }
            } else if (carver instanceof CanyonWorldCarver canyon) {
                if (canyon.getRange() != 4) {
                    return CachedSpecs.UNSUPPORTED;
                }
                final int[] yBounds = resolveUniformHeight(canyon.y(), context);
                if (yBounds == null) {
                    return CachedSpecs.UNSUPPORTED;
                }
                final CanyonWorldCarver.Shape shape = canyon.shape();
                if (shape.widthSmoothness() <= 0) {
                    return CachedSpecs.UNSUPPORTED;
                }
                bb.putInt(baseOff + 24, KIND_CANYON);
                bb.putInt(baseOff + 28, (canyon.getRange() * 2 - 1) * 16);
                bb.putFloat(baseOff + 32, canyon.probability());
                bb.putInt(baseOff + 36, yBounds[0]);
                bb.putInt(baseOff + 40, yBounds[1]);
                bb.putInt(baseOff + 44, 0);
                bb.putInt(baseOff + 48, 0);
                bb.putInt(baseOff + 52, 0);
                bb.putInt(baseOff + 56, 0);
                bb.putInt(baseOff + 60, shape.widthSmoothness());
                bb.putFloat(baseOff + 64, shape.verticalRadiusDefaultFactor());
                bb.putFloat(baseOff + 68, shape.verticalRadiusCenterFactor());
                if (!writeFloatProvider(bb, baseOff + 72, canyon.verticalRotation())
                    || !writeFloatProvider(bb, baseOff + 92, shape.yScale())
                    || !writeFloatProvider(bb, baseOff + 112, shape.thickness())
                    || !writeFloatProvider(bb, baseOff + 132, shape.distanceFactor())
                    || !writeFloatProvider(bb, baseOff + 152, shape.horizontalRadiusFactor())) {
                    return CachedSpecs.UNSUPPORTED;
                }
            } else {
                LOGGER.debug("[GoldLeaf-NativeCPU] Unsupported WorldCarver type '{}'; falling back to Java", carver.getClass().getName());
                return CachedSpecs.UNSUPPORTED;
            }
        }
        return new CachedSpecs(true, count, out);
    }

    private static long[] computeLargeFeatureScales(final long baseSeed) {
        final net.minecraft.world.level.levelgen.WorldgenRandom r =
            new net.minecraft.world.level.levelgen.WorldgenRandom(new net.minecraft.world.level.levelgen.LegacyRandomSource(0L));
        r.setSeed(baseSeed);
        return new long[] { r.nextLong(), r.nextLong() };
    }

    private static int @Nullable [] resolveUniformHeight(final HeightProvider hp, final WorldGenerationContext ctx) {
        if (hp instanceof UniformHeight uh) {
            return new int[] {
                uh.goldleaf$minInclusive().resolveY(ctx),
                uh.goldleaf$maxInclusive().resolveY(ctx)
            };
        }
        return null;
    }

    private static int @Nullable [] encodeIntProvider(final IntProvider ip) {
        if (ip instanceof ConstantInt ci) {
            return new int[] { INT_PROV_CONST, ci.value(), ci.value() };
        }
        if (ip instanceof UniformInt ui) {
            return new int[] { INT_PROV_UNIFORM, ui.minInclusive(), ui.maxInclusive() };
        }
        if (ip instanceof VeryBiasedToBottomInt vb) {
            return new int[] { INT_PROV_VERY_BIASED, vb.minInclusive(), vb.maxInclusive() };
        }
        return null;
    }

    private static boolean writeFloatProvider(final ByteBuffer bb, final int off, final FloatProvider fp) {
        if (fp instanceof ConstantFloat cf) {
            bb.putInt(off, FLT_PROV_CONST);
            bb.putFloat(off + 4, cf.value());
            bb.putFloat(off + 8, 0.0f);
            bb.putFloat(off + 12, 0.0f);
            bb.putFloat(off + 16, 0.0f);
            return true;
        }
        if (fp instanceof UniformFloat uf) {
            bb.putInt(off, FLT_PROV_UNIFORM);
            bb.putFloat(off + 4, uf.min());
            bb.putFloat(off + 8, uf.max() - uf.min());
            bb.putFloat(off + 12, 0.0f);
            bb.putFloat(off + 16, 0.0f);
            return true;
        }
        if (fp instanceof TrapezoidFloat tf) {
            bb.putInt(off, FLT_PROV_TRAPEZOID);
            bb.putFloat(off + 4, tf.min());
            bb.putFloat(off + 8, tf.max());
            bb.putFloat(off + 12, tf.plateau());
            bb.putFloat(off + 16, 0.0f);
            return true;
        }
        if (fp instanceof ClampedNormalFloat cnf) {
            bb.putInt(off, FLT_PROV_CLAMPED_NORMAL);
            bb.putFloat(off + 4, cnf.mean());
            bb.putFloat(off + 8, cnf.deviation());
            bb.putFloat(off + 12, cnf.min());
            bb.putFloat(off + 16, cnf.max());
            return true;
        }
        return false;
    }
}
