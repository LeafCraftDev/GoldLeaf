package dev.leafcraft.goldleaf.worldgen;

import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass;
import io.github.dailystruggle.bytecode.transpile.CpuSimdCBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.OpenClBackendEmitter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.condition.AbovePreliminarySurfaceCondition;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.HoleCondition;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NoiseThresholdCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.condition.TemperatureCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.WaterCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BandlandsRule;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.jspecify.annotations.Nullable;

/**
 * Compiles Mojang's live {@code finalDensity} + {@link MaterialRule} AST ({@code Overworld},
 * {@code Nether}, {@code End}, and datapack rules) into a single vanilla-exact OpenCL C99 kernel
 * ({@code fill_vanilla_surface_batch_u8}).
 *
 * <p>Uses exact {@code Xoroshiro128++} positional PRNG, exact {@code BiomeManager} 8-corner zoom
 * over a {@code 6×6} halo of chunk quart biomes, exact {@code MaterialSystem#buildSurface} column
 * state tracking, and shared-LUT {@code INT64_Q32_FP32} noise evaluation. Chunks containing
 * {@code ERODED_BADLANDS}, {@code FROZEN_OCEAN}, or {@code DEEP_FROZEN_OCEAN} surface columns set
 * bit 0 in {@code out_chunk_flags} so CPU runs the rare pillar/iceberg extension cleanly.</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017, leafgen-ADR-008
 * @trace S-004
 */
public final class GpuVanillaSurfaceCompiler {

    public static final String TERRAIN_KERNEL_NAME = "fill_terrain_u8";
    public static final String SURFACE_KERNEL_NAME = "apply_vanilla_surface_u8";
    public static final String PACK_KERNEL_NAME = "pack_sections_u8";
    public static final int UNREFERENCED_BIOME_ID = 255;
    private static final int MAX_BLOCK_PALETTE = 255;
    private static final int MAX_BIOME_PALETTE = 254;
    private static final java.util.regex.Pattern LEADING_INLINE_RE =
        java.util.regex.Pattern.compile("(?m)^(?:static\\s+)?inline\\s+");
    private static final ConceptOptimizerPass.OptimizationConfig NON_INLINE_OPT_CONFIG =
        new ConceptOptimizerPass.OptimizationConfig(false, true, true, true, true);

    private GpuVanillaSurfaceCompiler() {
    }

    public record CompiledVanillaSurfaceProgram(
        OpenClBackendEmitter.DensityVolumeProgram terrainProgram,
        OpenClBackendEmitter.DensityVolumeProgram surfaceProgram,
        OpenClBackendEmitter.DensityVolumeProgram packProgram,
        BlockState[] blockPalette,
        Map<ResourceKey<Biome>, Integer> biomeKeyToId,
        int specialExtensionBiomeCount,
        java.util.concurrent.ConcurrentHashMap<Holder<Biome>, Byte> holderIdCache
    ) {
        public CompiledVanillaSurfaceProgram(
            final OpenClBackendEmitter.DensityVolumeProgram terrainProgram,
            final OpenClBackendEmitter.DensityVolumeProgram surfaceProgram,
            final OpenClBackendEmitter.DensityVolumeProgram packProgram,
            final BlockState[] blockPalette,
            final Map<ResourceKey<Biome>, Integer> biomeKeyToId,
            final int specialExtensionBiomeCount
        ) {
            this(terrainProgram, surfaceProgram, packProgram, blockPalette, biomeKeyToId, specialExtensionBiomeCount,
                new java.util.concurrent.ConcurrentHashMap<>(128));
        }

        public byte mapBiomeByte(final Holder<Biome> biome) {
            final Byte cached = this.holderIdCache.get(biome);
            if (cached != null) {
                return cached;
            }
            int mapped = UNREFERENCED_BIOME_ID;
            final var keyOpt = biome.unwrapKey();
            if (keyOpt.isPresent()) {
                final Integer id = this.biomeKeyToId.get(keyOpt.get());
                if (id != null) {
                    mapped = id;
                }
            }
            final byte b = (byte) mapped;
            this.holderIdCache.putIfAbsent(biome, b);
            return b;
        }

        public int mapBiome(final Holder<Biome> biome) {
            return mapBiomeByte(biome) & 0xFF;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof CompiledVanillaSurfaceProgram other)) {
                return false;
            }
            return this.specialExtensionBiomeCount == other.specialExtensionBiomeCount
                && Objects.equals(this.terrainProgram, other.terrainProgram)
                && Objects.equals(this.surfaceProgram, other.surfaceProgram)
                && Objects.equals(this.packProgram, other.packProgram)
                && Arrays.equals(this.blockPalette, other.blockPalette)
                && Objects.equals(this.biomeKeyToId, other.biomeKeyToId)
                && Objects.equals(this.holderIdCache, other.holderIdCache);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.terrainProgram,
                this.surfaceProgram,
                this.packProgram,
                this.biomeKeyToId,
                this.specialExtensionBiomeCount,
                this.holderIdCache
            );
            return 31 * result + Arrays.hashCode(this.blockPalette);
        }

        @Override
        public String toString() {
            return "CompiledVanillaSurfaceProgram[terrainProgram=" + this.terrainProgram
                + ", surfaceProgram=" + this.surfaceProgram
                + ", packProgram=" + this.packProgram
                + ", blockPalette=" + Arrays.toString(this.blockPalette)
                + ", biomeKeyToId=" + this.biomeKeyToId
                + ", specialExtensionBiomeCount=" + this.specialExtensionBiomeCount
                + ", holderIdCache=" + this.holderIdCache + "]";
        }
    }

    /**
     * Host C11 surface program reusing {@link GpuVanillaSurfaceCompiler}'s exact {@code MaterialRule}
     * helpers, {@code BlockState} palette, and biome ID table for {@link NativeCpuTerrainAccelerator}.
     */
    record CompiledCpuSurfaceProgram(
        String c11Source,
        String entrySymbol,
        BlockState[] blockPalette,
        Map<ResourceKey<Biome>, Integer> biomeKeyToId,
        boolean defaultFluidIsAir,
        boolean hasHeightmaps,
        java.util.concurrent.ConcurrentHashMap<Holder<Biome>, Byte> holderIdCache,
        DensityFunctionIrLowerer.@Nullable SeedTables seedTables,
        byte[] clayBands192,
        long[] rngSeeds
    ) {
        CompiledCpuSurfaceProgram(
            final String c11Source,
            final String entrySymbol,
            final BlockState[] blockPalette,
            final Map<ResourceKey<Biome>, Integer> biomeKeyToId,
            final boolean defaultFluidIsAir,
            final boolean hasHeightmaps
        ) {
            this(c11Source, entrySymbol, blockPalette, biomeKeyToId, defaultFluidIsAir, hasHeightmaps,
                new java.util.concurrent.ConcurrentHashMap<>(128), null, new byte[192], new long[2]);
        }

        CompiledCpuSurfaceProgram(
            final String c11Source,
            final String entrySymbol,
            final BlockState[] blockPalette,
            final Map<ResourceKey<Biome>, Integer> biomeKeyToId,
            final boolean defaultFluidIsAir,
            final boolean hasHeightmaps,
            final DensityFunctionIrLowerer.@Nullable SeedTables seedTables,
            final byte[] clayBands192,
            final long[] rngSeeds
        ) {
            this(c11Source, entrySymbol, blockPalette, biomeKeyToId, defaultFluidIsAir, hasHeightmaps,
                new java.util.concurrent.ConcurrentHashMap<>(128), seedTables, clayBands192, rngSeeds);
        }

        byte mapBiomeByte(final Holder<Biome> biome) {
            final Byte cached = this.holderIdCache.get(biome);
            if (cached != null) {
                return cached;
            }
            int mapped = UNREFERENCED_BIOME_ID;
            final var keyOpt = biome.unwrapKey();
            if (keyOpt.isPresent()) {
                final Integer id = this.biomeKeyToId.get(keyOpt.get());
                if (id != null) {
                    mapped = id;
                }
            }
            final byte b = (byte) mapped;
            this.holderIdCache.putIfAbsent(biome, b);
            return b;
        }

        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof CompiledCpuSurfaceProgram other
                && Objects.equals(this.c11Source, other.c11Source)
                && Objects.equals(this.entrySymbol, other.entrySymbol)
                && Arrays.equals(this.blockPalette, other.blockPalette)
                && Objects.equals(this.biomeKeyToId, other.biomeKeyToId)
                && this.defaultFluidIsAir == other.defaultFluidIsAir
                && this.hasHeightmaps == other.hasHeightmaps
                && Objects.equals(this.holderIdCache, other.holderIdCache)
                && Objects.equals(this.seedTables, other.seedTables)
                && Arrays.equals(this.clayBands192, other.clayBands192)
                && Arrays.equals(this.rngSeeds, other.rngSeeds));
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.c11Source,
                this.entrySymbol,
                this.biomeKeyToId,
                this.defaultFluidIsAir,
                this.hasHeightmaps,
                this.holderIdCache,
                this.seedTables
            );
            result = 31 * result + Arrays.hashCode(this.blockPalette);
            result = 31 * result + Arrays.hashCode(this.clayBands192);
            return 31 * result + Arrays.hashCode(this.rngSeeds);
        }

        @Override
        public String toString() {
            return "CompiledCpuSurfaceProgram[c11Source=" + this.c11Source
                + ", entrySymbol=" + this.entrySymbol
                + ", blockPalette=" + Arrays.toString(this.blockPalette)
                + ", biomeKeyToId=" + this.biomeKeyToId
                + ", defaultFluidIsAir=" + this.defaultFluidIsAir
                + ", hasHeightmaps=" + this.hasHeightmaps
                + ", holderIdCache=" + this.holderIdCache
                + ", seedTables=" + this.seedTables
                + ", clayBands192=" + Arrays.toString(this.clayBands192)
                + ", rngSeeds=" + Arrays.toString(this.rngSeeds) + "]";
        }
    }

    private record PositionalRngSpec(boolean isLegacy, long seedLo, long seedHi) {
        private static final String LEGACY_PREFIX = "LegacyPositionalRandomFactory{";

        static @Nullable PositionalRngSpec from(final PositionalRandomFactory rng) {
            if (rng instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory xor) {
                return new PositionalRngSpec(false, xor.goldleaf$seedLo(), xor.goldleaf$seedHi());
            }
            if (rng instanceof LegacyRandomSource.LegacyPositionalRandomFactory legacy) {
                final StringBuilder sb = new StringBuilder(64);
                legacy.parityConfigString(sb);
                final String cfg = sb.toString();
                if (!cfg.startsWith(LEGACY_PREFIX) || !cfg.endsWith("}")) {
                    return null;
                }
                try {
                    final long seed = Long.parseLong(cfg.substring(LEGACY_PREFIX.length(), cfg.length() - 1));
                    return new PositionalRngSpec(true, seed, 0L);
                } catch (final NumberFormatException ex) {
                    return null;
                }
            }
            return null;
        }
    }

    private static final class CompilationContext {
        final RandomState randomState;
        final WorldGenerationContext worldGenContext;
        final boolean generateFlatBedrock;
        final MaterialSystem materialSystem;
        final int seaLevel;
        final boolean defaultFluidIsAir;
        final boolean defaultFluidIsFluid;
        final List<BlockState> blockPalette = new ArrayList<>(32);
        final Map<BlockState, Integer> blockToId = new IdentityHashMap<>();
        final Map<ResourceKey<Biome>, Integer> biomeKeyToId = new LinkedHashMap<>();
        int allocatedBiomeIds = 0;
        final float[] biomeBaseTemp = new float[256];
        final long[] biomeFrozenMask = new long[4];
        final Map<Long, Integer> tempClassToId = new HashMap<>();
        final List<DensityFunction> auxDensityFunctions = new ArrayList<>(16);
        final Map<DensityFunction, Integer> auxDensityDedup = new IdentityHashMap<>();
        final Map<ResourceKey<NormalNoise>, Integer> noise2dToAuxIdx = new LinkedHashMap<>();
        final Map<ResourceKey<NormalNoise>, Integer> noise3dToAuxIdx = new LinkedHashMap<>();
        final Map<OreVeinRule, int[]> customOreVeinAuxIdx = new IdentityHashMap<>();
        boolean hasOreVeinRules = false;
        int surfaceNoiseAuxIdx = -1;
        int surfaceSecondaryAuxIdx = -1;
        int clayBandsOffsetAuxIdx = -1;
        int oreVeininessAuxIdx = -1;
        int oreVeinAAuxIdx = -1;
        int oreVeinBAuxIdx = -1;
        int oreGapAuxIdx = -1;
        int badlandsSurfaceAuxIdx = -1;
        int badlandsPillarAuxIdx = -1;
        int badlandsPillarRoofAuxIdx = -1;
        int icebergSurfaceAuxIdx = -1;
        int icebergPillarAuxIdx = -1;
        int icebergPillarRoofAuxIdx = -1;
        int snowBlockId = -1;
        int packedIceId = -1;
        @Nullable PositionalRngSpec oreRng = null;
        boolean usesClayBands = false;
        boolean usesSurfaceSecondary = false;
        boolean usesPrelimSurface = false;
        boolean usesTemperature = false;
        boolean usesFrozenTemperature = false;
        boolean dynamicSeedTables = false;
        final List<Long> dynamicRngSeeds = new ArrayList<>(16);
        boolean unsupported = false;
        String unsupportedReason = "";

        int allocDynamicRngSlot(final PositionalRngSpec spec) {
            final int slot = this.dynamicRngSeeds.size();
            this.dynamicRngSeeds.add(spec.seedLo());
            this.dynamicRngSeeds.add(spec.seedHi());
            return slot;
        }

        long[] dynamicRngSeedsArray() {
            if (this.dynamicRngSeeds.isEmpty()) {
                return new long[] { 0L, 0L };
            }
            final long[] out = new long[this.dynamicRngSeeds.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = this.dynamicRngSeeds.get(i);
            }
            return out;
        }

        byte[] extractClayBands192() {
            final byte[] out = new byte[192];
            if (this.usesClayBands) {
                final BlockState[] bands = this.materialSystem.goldleaf$clayBands();
                for (int i = 0; i < 192; i++) {
                    out[i] = (byte) this.blockToId.getOrDefault(bands[i % bands.length], 1).intValue();
                }
            }
            return out;
        }

        CompilationContext(
            final RandomState randomState,
            final WorldGenerationContext worldGenContext,
            final NoiseGeneratorSettings settings,
            final boolean generateFlatBedrock
        ) {
            this.randomState = randomState;
            this.worldGenContext = worldGenContext;
            this.generateFlatBedrock = generateFlatBedrock;
            this.materialSystem = randomState.surfaceSystem();
            this.seaLevel = settings.seaLevel();
            Arrays.fill(this.biomeBaseTemp, 0.8f);
            // Unconditionally reserve fixed header slots [0..3] so End (defaultFluid=AIR) and
            // Nether (defaultFluid=LAVA) never shift user BlockRule states into fluid/lava slot 2/3.
            final BlockState airState = Blocks.AIR.defaultBlockState();
            final BlockState defaultBlock = settings.defaultBlock();
            final BlockState defaultFluid = settings.defaultFluid();
            final BlockState lavaState = Blocks.LAVA.defaultBlockState();
            this.defaultFluidIsAir = defaultFluid.isAir();
            this.defaultFluidIsFluid = !defaultFluid.getFluidState().isEmpty();
            this.blockPalette.add(airState);       // 0
            this.blockPalette.add(defaultBlock);   // 1
            this.blockPalette.add(defaultFluid);   // 2
            this.blockPalette.add(lavaState);      // 3
            this.blockToId.putIfAbsent(airState, 0);
            this.blockToId.putIfAbsent(defaultBlock, 1);
            this.blockToId.putIfAbsent(defaultFluid, 2);
            this.blockToId.putIfAbsent(lavaState, 3);
        }

        void recordBiomeTemperature(final int id, final float baseTemp, final boolean isFrozen) {
            if (id < 0 || id >= 256) {
                return;
            }
            this.biomeBaseTemp[id] = baseTemp;
            if (isFrozen) {
                this.biomeFrozenMask[id >> 6] |= (1L << (id & 63));
                this.usesFrozenTemperature = true;
            } else {
                this.biomeFrozenMask[id >> 6] &= ~(1L << (id & 63));
            }
        }

        void registerPossibleBiome(final Holder<Biome> holder) {
            if (this.unsupported) {
                return;
            }
            if (holder == null || !holder.isBound() || holder.unwrapKey().isEmpty()) {
                this.unsupported = true;
                this.unsupportedReason = "Unkeyed or unbound biome in possibleBiomes under TemperatureCondition";
                return;
            }
            final var keyOpt = holder.unwrapKey();
            final ResourceKey<Biome> key = keyOpt.get();
            final Biome biome = holder.value();
            final float baseTemp = biome.climateSettings.temperature();
            final boolean isFrozen = biome.climateSettings.temperatureModifier() == Biome.TemperatureModifier.FROZEN;
            final Integer existing = this.biomeKeyToId.get(key);
            if (existing != null) {
                recordBiomeTemperature(existing, baseTemp, isFrozen);
                return;
            }
            // Deduplicate unreferenced biomes by (baseTempBits, isFrozen) into shared temperature-class IDs.
            final long tempClassKey = ((long) Float.floatToIntBits(baseTemp) << 1) | (isFrozen ? 1L : 0L);
            Integer sharedId = this.tempClassToId.get(tempClassKey);
            if (sharedId == null) {
                if (this.allocatedBiomeIds >= MAX_BIOME_PALETTE) {
                    this.unsupported = true;
                    this.unsupportedReason = "Biome palette exceeded " + MAX_BIOME_PALETTE;
                    return;
                }
                sharedId = this.allocatedBiomeIds++;
                recordBiomeTemperature(sharedId, baseTemp, isFrozen);
                this.tempClassToId.put(tempClassKey, sharedId);
            }
            this.biomeKeyToId.put(key, sharedId);
        }

        int addBlock(final BlockState state) {
            final Integer existing = this.blockToId.get(state);
            if (existing != null) {
                return existing;
            }
            if (this.blockPalette.size() >= MAX_BLOCK_PALETTE) {
                this.unsupported = true;
                this.unsupportedReason = "BlockState palette exceeded " + MAX_BLOCK_PALETTE;
                return 0;
            }
            final int id = this.blockPalette.size();
            this.blockPalette.add(state);
            this.blockToId.put(state, id);
            return id;
        }

        int addBiomeKey(final ResourceKey<Biome> key) {
            final Integer existing = this.biomeKeyToId.get(key);
            if (existing != null) {
                return existing;
            }
            if (this.allocatedBiomeIds >= MAX_BIOME_PALETTE) {
                this.unsupported = true;
                this.unsupportedReason = "Biome palette exceeded " + MAX_BIOME_PALETTE;
                return UNREFERENCED_BIOME_ID;
            }
            final int id = this.allocatedBiomeIds++;
            this.biomeKeyToId.put(key, id);
            return id;
        }

        int addAuxDensity(final DensityFunction fn) {
            final Integer existing = this.auxDensityDedup.get(fn);
            if (existing != null) {
                return existing;
            }
            final int idx = this.auxDensityFunctions.size();
            this.auxDensityFunctions.add(fn);
            this.auxDensityDedup.put(fn, idx);
            return idx;
        }

        int getOrAddNoise2d(final ResourceKey<NormalNoise> key) {
            final Integer existing = this.noise2dToAuxIdx.get(key);
            if (existing != null) {
                return existing;
            }
            final Holder<NormalNoise> holder = this.randomState.goldleaf$noises().getOrThrow(key);
            final int idx = addAuxDensity(DensityFunctions.noise(holder, 1.0, 1.0));
            this.noise2dToAuxIdx.put(key, idx);
            return idx;
        }

        int getOrAddNoise3d(final ResourceKey<NormalNoise> key) {
            final Integer existing = this.noise3dToAuxIdx.get(key);
            if (existing != null) {
                return existing;
            }
            final Holder<NormalNoise> holder = this.randomState.goldleaf$noises().getOrThrow(key);
            final int idx = addAuxDensity(DensityFunctions.noise(holder, 1.0, 1.0));
            this.noise3dToAuxIdx.put(key, idx);
            return idx;
        }
    }

    public static @Nullable CompiledVanillaSurfaceProgram compile(
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext worldGenContext,
        final OpenClBackendEmitter openClEmitter,
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode,
        final String moduleBaseName
    ) {
        return compile(settings, randomState, worldGenContext, false, openClEmitter, arithmeticMode, moduleBaseName);
    }

    public static @Nullable CompiledVanillaSurfaceProgram compile(
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext worldGenContext,
        final boolean generateFlatBedrock,
        final OpenClBackendEmitter openClEmitter,
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode,
        final String moduleBaseName
    ) {
        return compile(
            settings,
            randomState,
            worldGenContext,
            generateFlatBedrock,
            false,
            false,
            openClEmitter,
            arithmeticMode,
            moduleBaseName
        );
    }

    public static @Nullable CompiledVanillaSurfaceProgram compile(
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext worldGenContext,
        final boolean generateFlatBedrock,
        final boolean macroNoiseOctaves,
        final boolean includeFeatureBlocks,
        final OpenClBackendEmitter openClEmitter,
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode,
        final String moduleBaseName
    ) {
        return compile(
            settings,
            randomState,
            worldGenContext,
            generateFlatBedrock,
            macroNoiseOctaves,
            includeFeatureBlocks,
            null,
            openClEmitter,
            arithmeticMode,
            moduleBaseName
        );
    }

    public static @Nullable CompiledVanillaSurfaceProgram compile(
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext worldGenContext,
        final boolean generateFlatBedrock,
        final boolean macroNoiseOctaves,
        final boolean includeFeatureBlocks,
        final @Nullable Collection<Holder<Biome>> possibleBiomes,
        final OpenClBackendEmitter openClEmitter,
        final ConceptBackendEmitter.GpuExactArithmeticMode arithmeticMode,
        final String moduleBaseName
    ) {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(randomState, "randomState");
        Objects.requireNonNull(worldGenContext, "worldGenContext");
        Objects.requireNonNull(openClEmitter, "openClEmitter");

        final PositionalRandomFactory noiseRandom = randomState.surfaceSystem().goldleaf$noiseRandom();
        final PositionalRngSpec noiseRng = PositionalRngSpec.from(noiseRandom);
        if (noiseRng == null) {
            org.slf4j.LoggerFactory.getLogger(GpuVanillaSurfaceCompiler.class).info(
                "[GoldLeaf-OpenCL] Vanilla surface compiler skipped '{}': noiseRandom is {}",
                moduleBaseName, noiseRandom.getClass().getSimpleName()
            );
            return null;
        }

        final CompilationContext ctx = new CompilationContext(randomState, worldGenContext, settings, generateFlatBedrock);
        // Reserve special extension biomes first (indices 0, 1, 2)
        final int erodedBadlandsId = ctx.addBiomeKey(Biomes.ERODED_BADLANDS);
        final int frozenOceanId = ctx.addBiomeKey(Biomes.FROZEN_OCEAN);
        final int deepFrozenOceanId = ctx.addBiomeKey(Biomes.DEEP_FROZEN_OCEAN);
        ctx.recordBiomeTemperature(erodedBadlandsId, 2.0f, false);
        ctx.recordBiomeTemperature(frozenOceanId, 0.0f, true);
        ctx.recordBiomeTemperature(deepFrozenOceanId, 0.5f, true);

        // Mandatory surface noise (for surfaceDepth)
        ctx.surfaceNoiseAuxIdx = ctx.addAuxDensity(
            DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.SURFACE), 1.0, 1.0)
        );

        final MaterialRule rootRule = settings.materialRule().value();
        collectRuleResources(rootRule, ctx);
        if (includeFeatureBlocks && !ctx.unsupported) {
            for (final BlockState fb : GpuFeaturePassCompiler.featureBlocks()) {
                ctx.addBlock(fb);
            }
            for (final ResourceKey<Biome> biomeKey : GpuFeaturePassCompiler.featureBiomes()) {
                ctx.addBiomeKey(biomeKey);
            }
        }
        if (ctx.usesTemperature && possibleBiomes != null && !ctx.unsupported) {
            final List<Holder<Biome>> sortedBiomes = new ArrayList<>(possibleBiomes);
            sortedBiomes.sort(java.util.Comparator.comparing(h -> h.unwrapKey().map(k -> k.identifier().toString()).orElse("")));
            for (final Holder<Biome> b : sortedBiomes) {
                ctx.registerPossibleBiome(b);
            }
        }
        if (ctx.unsupported) {
            org.slf4j.LoggerFactory.getLogger(GpuVanillaSurfaceCompiler.class).info(
                "[GoldLeaf-OpenCL] Vanilla surface compiler skipped '{}': {}",
                moduleBaseName, ctx.unsupportedReason
            );
            return null;
        }

        if (ctx.hasOreVeinRules) {
            ctx.oreVeininessAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_VEININESS), 1.5, 1.5)
            );
            ctx.oreVeinAAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_VEIN_A), 4.0, 4.0)
            );
            ctx.oreVeinBAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_VEIN_B), 4.0, 4.0)
            );
            ctx.oreGapAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_GAP), 1.0, 1.0)
            );
        }
        if (ctx.usesSurfaceSecondary) {
            ctx.surfaceSecondaryAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.SURFACE_SECONDARY), 1.0, 1.0)
            );
        }
        if (ctx.usesClayBands) {
            ctx.clayBandsOffsetAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.CLAY_BANDS_OFFSET), 1.0, 1.0)
            );
            ctx.badlandsSurfaceAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.BADLANDS_SURFACE), 1.0, 1.0)
            );
            ctx.badlandsPillarAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.BADLANDS_PILLAR), 0.2, 0.2)
            );
            ctx.badlandsPillarRoofAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.BADLANDS_PILLAR_ROOF), 0.75, 0.75)
            );
            ctx.icebergSurfaceAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ICEBERG_SURFACE), 1.0, 1.0)
            );
            ctx.icebergPillarAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ICEBERG_PILLAR), 1.28, 1.28)
            );
            ctx.icebergPillarRoofAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ICEBERG_PILLAR_ROOF), 1.17, 1.17)
            );
            ctx.snowBlockId = ctx.addBlock(Blocks.SNOW_BLOCK.defaultBlockState());
            ctx.packedIceId = ctx.addBlock(Blocks.PACKED_ICE.defaultBlockState());
            for (final BlockState band : ctx.materialSystem.goldleaf$clayBands()) {
                ctx.addBlock(band);
            }
            if (ctx.unsupported) {
                return null;
            }
        }

        // Lower primary finalDensity with coarse 5x49x5 split
        final DensityFunction.CompileContext compileCtx = randomState.paper$compileContext();
        final DensityFunctionIrLowerer.SplitLoweringResult primarySplit = DensityFunctionIrLowerer.lowerSplitForSectionFill(
            settings.noiseRouter().finalDensity(),
            compileCtx,
            moduleBaseName + "_final",
            macroNoiseOctaves
        );
        if (!primarySplit.isSupported() || primarySplit.module() == null) {
            org.slf4j.LoggerFactory.getLogger(GpuVanillaSurfaceCompiler.class).info(
                "[GoldLeaf-OpenCL] Vanilla surface compiler skipped '{}': primarySplit unsupported ({})",
                moduleBaseName, primarySplit.unsupportedReason()
            );
            return null;
        }

        final ConceptBackendEmitter.EmitOptions emitOptions = ConceptBackendEmitter.EmitOptions.of(
            arithmeticMode,
            ConceptBackendEmitter.BatchLayout.SECTION_PALETTE_FILL_U2
        );
        final BytecodeConceptIr.ConceptModule primaryOptimized = primarySplit.coarseSpec() != null
            ? ConceptOptimizerPass.optimize(primarySplit.module(), NON_INLINE_OPT_CONFIG)
            : ConceptOptimizerPass.optimize(primarySplit.module(), emitOptions);

        // Lower all auxiliary DensityFunctions into ONE shared ConceptModule with
        // assumeAlignedCoarseGrid=false (so unlifted InterpolatedFunction fails closed cleanly, S-004)
        // and NON_INLINE_OPT_CONFIG so all 80+ MaterialRule noises share ONE gl_perlin_padj_all LUT
        // and ONE gl_perlin_3d device helper instead of emitting N duplicate copies.
        final DensityFunctionIrLowerer.MultiLoweringResult auxLowered = DensityFunctionIrLowerer.lowerMulti(
            ctx.auxDensityFunctions,
            compileCtx,
            moduleBaseName + "_aux_shared",
            false
        );
        if (!auxLowered.isSupported() || auxLowered.module() == null) {
            org.slf4j.LoggerFactory.getLogger(GpuVanillaSurfaceCompiler.class).info(
                "[GoldLeaf-OpenCL] Vanilla surface compiler skipped '{}': shared aux unsupported ({})",
                moduleBaseName, auxLowered.unsupportedReason()
            );
            return null;
        }
        final BytecodeConceptIr.ConceptModule auxOptimized = ConceptOptimizerPass.optimize(
            auxLowered.module(),
            NON_INLINE_OPT_CONFIG
        );

        // 1. Emit lean primary terrain program (fill_terrain_u8, batchCount * sectionCount workgroups -> 100% SM occupancy)
        final OpenClBackendEmitter.CoarseInterpSpec coarseSpec = primarySplit.coarseSpec();
        final OpenClBackendEmitter.DensityVolumeProgram primaryFillProg = coarseSpec != null
            ? openClEmitter.emitInterpolatedSectionPaletteFillProgram(primaryOptimized, emitOptions, coarseSpec)
            : openClEmitter.emitSectionPaletteFillProgram(primaryOptimized, emitOptions);
        final String primarySrc = primaryFillProg.sourceCode();
        final int kernelIdx = primarySrc.indexOf("__kernel void fill_section_palette_batch_u2(");
        if (kernelIdx < 0) {
            org.slf4j.LoggerFactory.getLogger(GpuVanillaSurfaceCompiler.class).info(
                "[GoldLeaf-OpenCL] Vanilla surface compiler skipped '{}': primary kernel entry not found",
                moduleBaseName
            );
            return null;
        }
        final String primaryPrefix = primarySrc.substring(0, kernelIdx);
        final String combinerCallExpr = coarseSpec != null
            ? buildCombinerCallExpr(primaryPrefix, coarseSpec)
            : buildSingleAuxCallExpr(primaryPrefix);
        if (combinerCallExpr == null) {
            org.slf4j.LoggerFactory.getLogger(GpuVanillaSurfaceCompiler.class).info(
                "[GoldLeaf-OpenCL] Vanilla surface compiler skipped '{}': combiner eval function not found",
                moduleBaseName
            );
            return null;
        }

        final StringBuilder terrainSb = new StringBuilder(primaryPrefix.length() + 4096);
        terrainSb.append(primaryPrefix);
        emitTerrainU8Kernel(terrainSb, primaryPrefix, coarseSpec, combinerCallExpr, ctx.defaultFluidIsAir);
        final String terrainSource = terrainSb.toString();
        final int[] terrainSpill = primaryFillProg.spilledLutWords();
        final OpenClBackendEmitter.DensityVolumeProgram terrainProg = new OpenClBackendEmitter.DensityVolumeProgram(
            TERRAIN_KERNEL_NAME,
            terrainSource,
            sha256(arithmeticMode.name() + "\n" + terrainSource, terrainSpill),
            terrainSpill,
            primaryFillProg.usedConstantBytes(),
            primaryFillProg.spilledLutCount(),
            primaryFillProg.deduplicatedLutCount()
        );

        // 2. Emit lean surface-only program (apply_vanilla_surface_u8, ZERO finalDensity bloat,
        //    ONE shared gl_perlin_3d helper + ONE shared gl_perlin_padj_all LUT!)
        final OpenClBackendEmitter.MultiEntryHelpersProgram surfMulti = openClEmitter.emitMultiEntryHelpers(
            auxOptimized,
            auxLowered.entryFunctionNames(),
            emitOptions
        );
        final List<String> allAuxCalls = surfMulti.entryCallExprs();
        final String rawHelpers = surfMulti.helpersSource();
        final int helperSplitIdx = findPreambleSplitIndex(rawHelpers);
        final String surfPreamble = rawHelpers.substring(0, helperSplitIdx);
        final String auxHelpersNonInline = LEADING_INLINE_RE
            .matcher(rawHelpers.substring(helperSplitIdx))
            .replaceAll("static ");
        final StringBuilder surfSb = new StringBuilder(rawHelpers.length() + 16384);
        surfSb.append(surfPreamble);
        surfSb.append("\n// === Auxiliary MaterialRule Noise Helpers ===\n");
        surfSb.append(auxHelpersNonInline);
        surfSb.append('\n');

        emitXoroshiroAndBiomeHelpers(surfSb, ctx, erodedBadlandsId, frozenOceanId, deepFrozenOceanId, false);
        emitMaterialRuleEvaluator(surfSb, rootRule, ctx, allAuxCalls, false);
        emitSurfaceApplyKernel(
            surfSb,
            ctx,
            allAuxCalls,
            noiseRng
        );

        final String surfSource = surfSb.toString();
        final int[] surfSpill = surfMulti.spilledLutWords();
        final OpenClBackendEmitter.DensityVolumeProgram surfaceProg = new OpenClBackendEmitter.DensityVolumeProgram(
            SURFACE_KERNEL_NAME,
            surfSource,
            sha256(arithmeticMode.name() + "\n" + surfSource, surfSpill),
            surfSpill,
            surfMulti.usedConstantBytes(),
            surfMulti.spilledLutCount(),
            surfMulti.deduplicatedLutCount()
        );
        final OpenClBackendEmitter.DensityVolumeProgram packProg = buildPackSectionsProgram(ctx.blockPalette, ctx.defaultFluidIsAir, ctx.defaultFluidIsFluid);
        return new CompiledVanillaSurfaceProgram(
            terrainProg,
            surfaceProg,
            packProg,
            ctx.blockPalette.toArray(new BlockState[0]),
            Map.copyOf(ctx.biomeKeyToId),
            3
        );
    }

    /**
     * Compiles Mojang's live {@link MaterialRule} AST directly into pure standard C ({@code Java -> IR -> C})
     * via {@link CpuSimdCBackendEmitter#emitMultiEntryHelpers} (zero OpenCL, zero {@code gl_lut_spill},
     * zero {@code INT64_Q32_FP32}/{@code mul_hi} shims) exporting
     * {@value OpenClToCpuC11Adapter#SURFACE_CPU_KERNEL_NAME} ({@code goldleaf-ADR-029}).
     */
    static @Nullable CompiledCpuSurfaceProgram compileForCpu(
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext worldGenContext,
        final boolean generateFlatBedrock,
        final @Nullable Collection<Holder<Biome>> possibleBiomes,
        final CpuSimdCBackendEmitter cEmitter,
        final ConceptBackendEmitter.EmitOptions emitOptions,
        final String moduleBaseName
    ) {
        return compileForCpu(
            settings, randomState, worldGenContext, generateFlatBedrock,
            possibleBiomes, cEmitter, emitOptions, moduleBaseName,
            CpuSimdCBackendEmitter.DynamicSeedConfig.NONE
        );
    }

    static @Nullable CompiledCpuSurfaceProgram compileForCpu(
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext worldGenContext,
        final boolean generateFlatBedrock,
        final @Nullable Collection<Holder<Biome>> possibleBiomes,
        final CpuSimdCBackendEmitter cEmitter,
        final ConceptBackendEmitter.EmitOptions emitOptions,
        final String moduleBaseName,
        final CpuSimdCBackendEmitter.DynamicSeedConfig dynamicSeed
    ) {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(randomState, "randomState");
        Objects.requireNonNull(worldGenContext, "worldGenContext");
        Objects.requireNonNull(cEmitter, "cEmitter");
        Objects.requireNonNull(emitOptions, "emitOptions");
        Objects.requireNonNull(dynamicSeed, "dynamicSeed");
        final boolean dyn = dynamicSeed.enabled();
        final String kernelName = dynamicSeed.symbolPrefix() + OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME;

        final PositionalRandomFactory noiseRandom = randomState.surfaceSystem().goldleaf$noiseRandom();
        final PositionalRngSpec noiseRng = PositionalRngSpec.from(noiseRandom);
        if (noiseRng == null) {
            return null;
        }

        final CompilationContext ctx = new CompilationContext(randomState, worldGenContext, settings, generateFlatBedrock);
        ctx.dynamicSeedTables = dyn;
        final int erodedBadlandsId = ctx.addBiomeKey(Biomes.ERODED_BADLANDS);
        final int frozenOceanId = ctx.addBiomeKey(Biomes.FROZEN_OCEAN);
        final int deepFrozenOceanId = ctx.addBiomeKey(Biomes.DEEP_FROZEN_OCEAN);
        ctx.recordBiomeTemperature(erodedBadlandsId, 2.0f, false);
        ctx.recordBiomeTemperature(frozenOceanId, 0.0f, true);
        ctx.recordBiomeTemperature(deepFrozenOceanId, 0.5f, true);

        ctx.surfaceNoiseAuxIdx = ctx.addAuxDensity(
            DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.SURFACE), 1.0, 1.0)
        );
        final MaterialRule rootRule = settings.materialRule().value();
        collectRuleResources(rootRule, ctx);
        if (ctx.usesTemperature && possibleBiomes != null && !ctx.unsupported) {
            final List<Holder<Biome>> sortedBiomes = new ArrayList<>(possibleBiomes);
            sortedBiomes.sort(java.util.Comparator.comparing(h -> h.unwrapKey().map(k -> k.identifier().toString()).orElse("")));
            for (final Holder<Biome> b : sortedBiomes) {
                ctx.registerPossibleBiome(b);
            }
        }
        if (ctx.unsupported) {
            return null;
        }

        if (ctx.hasOreVeinRules) {
            ctx.oreVeininessAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_VEININESS), 1.5, 1.5)
            );
            ctx.oreVeinAAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_VEIN_A), 4.0, 4.0)
            );
            ctx.oreVeinBAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_VEIN_B), 4.0, 4.0)
            );
            ctx.oreGapAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ORE_GAP), 1.0, 1.0)
            );
        }
        if (ctx.usesSurfaceSecondary) {
            ctx.surfaceSecondaryAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.SURFACE_SECONDARY), 1.0, 1.0)
            );
        }
        if (ctx.usesClayBands) {
            ctx.clayBandsOffsetAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.CLAY_BANDS_OFFSET), 1.0, 1.0)
            );
            ctx.badlandsSurfaceAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.BADLANDS_SURFACE), 1.0, 1.0)
            );
            ctx.badlandsPillarAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.BADLANDS_PILLAR), 0.2, 0.2)
            );
            ctx.badlandsPillarRoofAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.BADLANDS_PILLAR_ROOF), 0.75, 0.75)
            );
            ctx.icebergSurfaceAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ICEBERG_SURFACE), 1.0, 1.0)
            );
            ctx.icebergPillarAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ICEBERG_PILLAR), 1.28, 1.28)
            );
            ctx.icebergPillarRoofAuxIdx = ctx.addAuxDensity(
                DensityFunctions.noise(randomState.goldleaf$noises().getOrThrow(Noises.ICEBERG_PILLAR_ROOF), 1.17, 1.17)
            );
            ctx.snowBlockId = ctx.addBlock(Blocks.SNOW_BLOCK.defaultBlockState());
            ctx.packedIceId = ctx.addBlock(Blocks.PACKED_ICE.defaultBlockState());
            for (final BlockState band : ctx.materialSystem.goldleaf$clayBands()) {
                ctx.addBlock(band);
            }
            if (ctx.unsupported) {
                return null;
            }
        }

        final DensityFunction.CompileContext compileCtx = randomState.paper$compileContext();
        final DensityFunctionIrLowerer.MultiLoweringResult auxLowered = DensityFunctionIrLowerer.lowerMulti(
            ctx.auxDensityFunctions,
            compileCtx,
            moduleBaseName + "_cpu_aux",
            false,
            dyn
        );
        if (!auxLowered.isSupported() || auxLowered.module() == null) {
            return null;
        }
        final BytecodeConceptIr.ConceptModule auxForOpt = dyn
            ? DensityFunctionIrLowerer.withoutDynamicSeedLuts(auxLowered.module())
            : auxLowered.module();
        final BytecodeConceptIr.ConceptModule auxOptimized = ConceptOptimizerPass.optimize(
            auxForOpt,
            NON_INLINE_OPT_CONFIG
        );
        final CpuSimdCBackendEmitter.MultiEntryHelpersC surfMulti = cEmitter.emitMultiEntryHelpers(
            auxOptimized,
            auxLowered.entryFunctionNames(),
            emitOptions,
            true,
            dynamicSeed
        );
        final List<String> allAuxCalls = surfMulti.entryCallExprs();
        final List<String> allAuxVec8Calls = surfMulti.entryVec8CallExprs();

        final StringBuilder cSb = new StringBuilder(surfMulti.helpersSource().length() + 16384);
        cSb.append(surfMulti.helpersSource());
        cSb.append("\n/* === Direct Host C MaterialRule Helpers (shared with GpuVanillaSurfaceCompiler) === */\n");
        cSb.append("typedef uint8_t uchar;\n");
        cSb.append("typedef uint16_t ushort;\n");
        cSb.append("typedef uint32_t uint;\n");
        cSb.append("typedef uint64_t ulong;\n");
        cSb.append("static inline int gl_host_min_i(int a, int b) { return a < b ? a : b; }\n");
        cSb.append("static inline int gl_host_max_i(int a, int b) { return a > b ? a : b; }\n");
        cSb.append("static inline int gl_host_clamp_i(int x, int lo, int hi) { return x < lo ? lo : (x > hi ? hi : x); }\n");
        cSb.append("static inline float gl_host_clamp_f(float x, float lo, float hi) { return x < lo ? lo : (x > hi ? hi : x); }\n\n");
        emitXoroshiroAndBiomeHelpers(cSb, ctx, erodedBadlandsId, frozenOceanId, deepFrozenOceanId, true);
        emitMaterialRuleEvaluator(cSb, rootRule, ctx, allAuxCalls, true);
        emitCpuSurfaceApplyFunction(cSb, ctx, allAuxCalls, allAuxVec8Calls, noiseRng, kernelName);

        return new CompiledCpuSurfaceProgram(
            cSb.toString(),
            kernelName,
            ctx.blockPalette.toArray(new BlockState[0]),
            Map.copyOf(ctx.biomeKeyToId),
            ctx.defaultFluidIsAir,
            ctx.blockPalette.size() <= 64,
            dyn ? DensityFunctionIrLowerer.SeedTables.extract(auxLowered.module()) : null,
            ctx.extractClayBands192(),
            ctx.dynamicRngSeedsArray()
        );
    }

    private static void collectRuleResources(final MaterialRule rule, final CompilationContext ctx) {
        if (ctx.unsupported) {
            return;
        }
        if (rule instanceof MaterialRule.HolderHolder hh) {
            collectRuleResources(hh.holder().value(), ctx);
        } else if (rule instanceof SequenceRule seq) {
            for (final MaterialRule child : seq.sequence()) {
                collectRuleResources(child, ctx);
            }
        } else if (rule instanceof ConditionRule cond) {
            collectConditionResources(cond.ifTrue(), ctx);
            collectRuleResources(cond.thenRun(), ctx);
        } else if (rule instanceof BlockRule blk) {
            ctx.addBlock(blk.resultState());
        } else if (rule instanceof BandlandsRule) {
            ctx.usesClayBands = true;
        } else if (rule instanceof OreVeinRule ore) {
            ctx.addBlock(ore.oreBlock());
            ctx.addBlock(ore.rawOreBlock());
            ctx.addBlock(ore.fillerBlock());
            final PositionalRandomFactory rng = ctx.randomState.getOrCreateRandomFactory(Identifier.withDefaultNamespace("ore"));
            final PositionalRngSpec spec = PositionalRngSpec.from(rng);
            if (spec == null) {
                ctx.unsupported = true;
                ctx.unsupportedReason = "Unsupported OreVeinRule random factory: " + rng.getClass().getSimpleName();
                return;
            }
            ctx.oreRng = spec;
            if (isVanillaOverworldOreVein(ore, ctx)) {
                ctx.hasOreVeinRules = true;
            } else {
                final int dIdx = ctx.addAuxDensity(ore.density());
                final int rIdx = ctx.addAuxDensity(ore.richness());
                final int gIdx = ctx.addAuxDensity(ore.fillerGap());
                ctx.customOreVeinAuxIdx.put(ore, new int[]{dIdx, rIdx, gIdx});
            }
        } else {
            ctx.unsupported = true;
            ctx.unsupportedReason = "Unsupported MaterialRule: " + rule.getClass().getName();
        }
    }

    private static void collectConditionResources(final MaterialCondition cond, final CompilationContext ctx) {
        if (ctx.unsupported) {
            return;
        }
        if (cond instanceof MaterialCondition.HolderHolder hh) {
            collectConditionResources(hh.holder().value(), ctx);
        } else if (cond instanceof NotCondition not) {
            collectConditionResources(not.target(), ctx);
        } else if (cond instanceof BiomeCondition bc) {
            for (final Holder<Biome> b : bc.biomes()) {
                final var keyOpt = b.unwrapKey();
                if (keyOpt.isPresent()) {
                    final int bid = ctx.addBiomeKey(keyOpt.get());
                    if (b.isBound()) {
                        final Biome biome = b.value();
                        ctx.recordBiomeTemperature(
                            bid,
                            biome.climateSettings.temperature(),
                            biome.climateSettings.temperatureModifier() == Biome.TemperatureModifier.FROZEN
                        );
                    }
                } else {
                    ctx.unsupported = true;
                    ctx.unsupportedReason = "Unkeyed biome holder in BiomeCondition";
                    return;
                }
            }
        } else if (cond instanceof StoneDepthCondition sdc) {
            if (sdc.secondaryDepthRange() != 0) {
                ctx.usesSurfaceSecondary = true;
            }
        } else if (cond instanceof YCondition || cond instanceof WaterCondition
            || cond instanceof SteepCondition || cond instanceof HoleCondition) {
            // No extra resources
        } else if (cond instanceof AbovePreliminarySurfaceCondition) {
            ctx.usesPrelimSurface = true;
        } else if (cond instanceof NoiseThresholdCondition ntc) {
            if (ntc.is3d()) {
                ctx.getOrAddNoise3d(ntc.noise());
            } else {
                ctx.getOrAddNoise2d(ntc.noise());
            }
        } else if (cond instanceof VerticalGradientCondition vgc) {
            final PositionalRandomFactory rng = ctx.randomState.getOrCreateRandomFactory(vgc.randomName());
            if (PositionalRngSpec.from(rng) == null) {
                ctx.unsupported = true;
                ctx.unsupportedReason = "Unsupported VerticalGradientCondition random factory: " + rng.getClass().getSimpleName();
            }
        } else if (cond instanceof io.papermc.paper.world.worldgen.OptionallyFlatBedrockCondition ofb) {
            final PositionalRandomFactory rng = ctx.randomState.getOrCreateRandomFactory(ofb.randomName());
            if (PositionalRngSpec.from(rng) == null) {
                ctx.unsupported = true;
                ctx.unsupportedReason = "Unsupported OptionallyFlatBedrockCondition random factory: " + rng.getClass().getSimpleName();
            }
        } else if (cond instanceof TemperatureCondition) {
            ctx.usesTemperature = true;
        } else {
            ctx.unsupported = true;
            ctx.unsupportedReason = "Unsupported MaterialCondition: " + cond.getClass().getName();
        }
    }

    private static void emitXoroshiroAndBiomeHelpers(
        final StringBuilder sb,
        final CompilationContext ctx,
        final int erodedBadlandsId,
        final int frozenOceanId,
        final int deepFrozenOceanId,
        final boolean hostC
    ) {
        final String gq = hostC ? "" : "__global ";
        final String cq = hostC ? "static const " : "__constant ";
        final String lq = hostC ? "" : "__local ";
        final String rq = hostC ? "GL_RESTRICT" : "restrict";
        final String i64 = hostC ? "int64_t" : "long";
        final String i64Sfx = hostC ? "LL" : "L";
        final String u64Sfx = hostC ? "ULL" : "UL";
        final String clampFn = hostC ? "gl_host_clamp_i" : "clamp";
        sb.append("static inline ulong gl_rotl64(const ulong x, const int k) {\n");
        sb.append("    return (x << k) | (x >> (64 - k));\n");
        sb.append("}\n\n");

        sb.append("static inline ulong gl_mth_get_seed(const int x, const int y, const int z) {\n");
        sb.append("    const ulong ux = (ulong)(").append(i64).append(")(int)((uint)x * 3129871u);\n");
        sb.append("    const ulong uz = (ulong)(").append(i64).append(")z * 116129781").append(u64Sfx).append(";\n");
        sb.append("    const ulong seed = ux ^ uz ^ (ulong)(").append(i64).append(")y;\n");
        sb.append("    const ").append(i64).append(" mixed = (").append(i64).append(")(seed * seed * 42317861").append(u64Sfx).append(" + seed * 11").append(u64Sfx).append(");\n");
        sb.append("    return (ulong)(mixed >> 16);\n");
        sb.append("}\n\n");

        sb.append("static inline ulong gl_xoroshiro_next(ulong* s0_p, ulong* s1_p) {\n");
        sb.append("    ulong s0 = *s0_p;\n");
        sb.append("    ulong s1 = *s1_p;\n");
        sb.append("    if ((s0 | s1) == 0").append(u64Sfx).append(") {\n");
        sb.append("        s0 = 0x9E3779B97F4A7C15").append(u64Sfx).append(";\n");
        sb.append("        s1 = 0x6A09E667F3BCC909").append(u64Sfx).append(";\n");
        sb.append("    }\n");
        sb.append("    ulong res = gl_rotl64(s0 + s1, 17) + s0;\n");
        sb.append("    s1 ^= s0;\n");
        sb.append("    *s0_p = gl_rotl64(s0, 49) ^ s1 ^ (s1 << 21);\n");
        sb.append("    *s1_p = gl_rotl64(s1, 28);\n");
        sb.append("    return res;\n");
        sb.append("}\n\n");

        sb.append("static inline float gl_xoroshiro_next_float(ulong* s0_p, ulong* s1_p) {\n");
        sb.append("    return (float)(gl_xoroshiro_next(s0_p, s1_p) >> 40) * 5.9604645e-8f;\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_xoroshiro_next_int(ulong* s0_p, ulong* s1_p, const uint bound) {\n");
        sb.append("    ulong random_bits = (ulong)(uint)gl_xoroshiro_next(s0_p, s1_p);\n");
        sb.append("    ulong prod = random_bits * (ulong)bound;\n");
        sb.append("    uint frac = (uint)prod;\n");
        sb.append("    if (frac < bound) {\n");
        sb.append("        const uint threshold = (uint)(0u - bound) % bound;\n");
        sb.append("        while (frac < threshold) {\n");
        sb.append("            random_bits = (ulong)(uint)gl_xoroshiro_next(s0_p, s1_p);\n");
        sb.append("            prod = random_bits * (ulong)bound;\n");
        sb.append("            frac = (uint)prod;\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    return (int)(prod >> 32);\n");
        sb.append("}\n\n");

        sb.append("static inline float gl_xoroshiro_next_double_f32(ulong* s0_p, ulong* s1_p) {\n");
        sb.append("    return (float)(gl_xoroshiro_next(s0_p, s1_p) >> 11) * 1.11022302e-16f;\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_vertical_gradient(\n");
        sb.append("    const int bx, const int by, const int bz,\n");
        sb.append("    const int true_y, const int false_y, const float inv_span,\n");
        sb.append("    const ulong seed_lo, const ulong seed_hi)\n");
        sb.append("{\n");
        sb.append("    if (by <= true_y) return 1;\n");
        sb.append("    if (by >= false_y) return 0;\n");
        sb.append("    ulong s0 = gl_mth_get_seed(bx, by, bz) ^ seed_lo;\n");
        sb.append("    ulong s1 = seed_hi;\n");
        sb.append("    const float prob = 1.0f - (float)(by - true_y) * inv_span;\n");
        sb.append("    return gl_xoroshiro_next_float(&s0, &s1) < prob ? 1 : 0;\n");
        sb.append("}\n\n");

        // Exact Java LegacyRandomSource (48-bit LCG, pure FP32, zero FP64) for Nether/End and legacy datapacks
        sb.append("static inline ulong gl_legacy_init(const int x, const int y, const int z, const ulong factory_seed) {\n");
        sb.append("    return ((gl_mth_get_seed(x, y, z) ^ factory_seed) ^ 25214903917").append(u64Sfx).append(") & 281474976710655").append(u64Sfx).append(";\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_legacy_next(ulong* s_p, const int bits) {\n");
        sb.append("    const ulong next_s = ((*s_p) * 25214903917").append(u64Sfx).append(" + 11").append(u64Sfx).append(") & 281474976710655").append(u64Sfx).append(";\n");
        sb.append("    *s_p = next_s;\n");
        sb.append("    return (int)((").append(i64).append(")next_s >> (48 - bits));\n");
        sb.append("}\n\n");

        sb.append("static inline float gl_legacy_next_float(ulong* s_p) {\n");
        sb.append("    return (float)gl_legacy_next(s_p, 24) * 5.9604645e-8f;\n");
        sb.append("}\n\n");

        sb.append("static inline float gl_legacy_next_double_f32(ulong* s_p) {\n");
        sb.append("    const int upper = gl_legacy_next(s_p, 26);\n");
        sb.append("    const int lower = gl_legacy_next(s_p, 27);\n");
        sb.append("    return (float)upper * 1.4901161193847656e-8f + (float)lower * 1.1102230246251565e-16f;\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_legacy_next_int(ulong* s_p, const int bound) {\n");
        sb.append("    if ((bound & (bound - 1)) == 0) {\n");
        sb.append("        return (int)(((").append(i64).append(")bound * (").append(i64).append(")gl_legacy_next(s_p, 31)) >> 31);\n");
        sb.append("    }\n");
        sb.append("    int sample;\n");
        sb.append("    int modulo;\n");
        sb.append("    do {\n");
        sb.append("        sample = gl_legacy_next(s_p, 31);\n");
        sb.append("        modulo = sample % bound;\n");
        sb.append("    } while (sample - modulo + (bound - 1) < 0);\n");
        sb.append("    return modulo;\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_vertical_gradient_legacy(\n");
        sb.append("    const int bx, const int by, const int bz,\n");
        sb.append("    const int true_y, const int false_y, const float inv_span,\n");
        sb.append("    const ulong factory_seed)\n");
        sb.append("{\n");
        sb.append("    if (by <= true_y) return 1;\n");
        sb.append("    if (by >= false_y) return 0;\n");
        sb.append("    ulong s = gl_legacy_init(bx, by, bz, factory_seed);\n");
        sb.append("    const float prob = 1.0f - (float)(by - true_y) * inv_span;\n");
        sb.append("    return gl_legacy_next_float(&s) < prob ? 1 : 0;\n");
        sb.append("}\n\n");

        sb.append("static inline ").append(i64).append(" gl_lcg_next(const ").append(i64).append(" seed, const ").append(i64).append(" salt) {\n");
        sb.append("    const ulong s = (ulong)seed;\n");
        sb.append("    return (").append(i64).append(")(s * (s * 6364136223846793005").append(u64Sfx).append(" + 1442695040888963407").append(u64Sfx).append(") + (ulong)salt);\n");
        sb.append("}\n\n");

        sb.append("static inline float gl_biome_fiddle(const ").append(i64).append(" rval) {\n");
        sb.append("    return (float)(((rval >> 24) & 1023").append(i64Sfx).append(") - 512").append(i64Sfx).append(") * (0.9f / 1024.0f);\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_biome_manager_get(\n");
        sb.append("    const int x, const int y, const int z,\n");
        sb.append("    const ").append(i64).append(" zoom_seed,\n");
        sb.append("    ").append(gq).append("const uchar* ").append(rq).append(" chunk_biomes,\n");
        sb.append("    const int min_qx, const int min_qy, const int min_qz, const int q_size_y)\n");
        sb.append("{\n");
        sb.append("    const int abs_x = x - 2;\n");
        sb.append("    const int abs_y = y - 2;\n");
        sb.append("    const int abs_z = z - 2;\n");
        sb.append("    const int parent_x = abs_x >> 2;\n");
        sb.append("    const int parent_y = abs_y >> 2;\n");
        sb.append("    const int parent_z = abs_z >> 2;\n");
        sb.append("    const float fx = (float)(abs_x & 3) * 0.25f;\n");
        sb.append("    const float fy = (float)(abs_y & 3) * 0.25f;\n");
        sb.append("    const float fz = (float)(abs_z & 3) * 0.25f;\n");
        sb.append("    int min_i = 0;\n");
        sb.append("    float min_dist = 1.0e30f;\n");
        sb.append("    for (int i = 0; i < 8; i++) {\n");
        sb.append("        const int xe = (i & 4) == 0;\n");
        sb.append("        const int ye = (i & 2) == 0;\n");
        sb.append("        const int ze = (i & 1) == 0;\n");
        sb.append("        const int cx = xe ? parent_x : (parent_x + 1);\n");
        sb.append("        const int cy = ye ? parent_y : (parent_y + 1);\n");
        sb.append("        const int cz = ze ? parent_z : (parent_z + 1);\n");
        sb.append("        const float dx = xe ? fx : (fx - 1.0f);\n");
        sb.append("        const float dy = ye ? fy : (fy - 1.0f);\n");
        sb.append("        const float dz = ze ? fz : (fz - 1.0f);\n");
        sb.append("        ").append(i64).append(" rv = zoom_seed;\n");
        sb.append("        rv = gl_lcg_next(rv, (").append(i64).append(")cx);\n");
        sb.append("        rv = gl_lcg_next(rv, (").append(i64).append(")cy);\n");
        sb.append("        rv = gl_lcg_next(rv, (").append(i64).append(")cz);\n");
        sb.append("        rv = gl_lcg_next(rv, (").append(i64).append(")cx);\n");
        sb.append("        rv = gl_lcg_next(rv, (").append(i64).append(")cy);\n");
        sb.append("        rv = gl_lcg_next(rv, (").append(i64).append(")cz);\n");
        sb.append("        const float fidx = gl_biome_fiddle(rv); rv = gl_lcg_next(rv, zoom_seed);\n");
        sb.append("        const float fidy = gl_biome_fiddle(rv); rv = gl_lcg_next(rv, zoom_seed);\n");
        sb.append("        const float fidz = gl_biome_fiddle(rv);\n");
        sb.append("        const float sx = dx + fidx, sy = dy + fidy, sz = dz + fidz;\n");
        sb.append("        const float d = sz * sz + sy * sy + sx * sx;\n");
        sb.append("        if (d < min_dist) { min_dist = d; min_i = i; }\n");
        sb.append("    }\n");
        sb.append("    int qx = ((min_i & 4) == 0 ? parent_x : (parent_x + 1)) - min_qx + 1;\n");
        sb.append("    int qy = ((min_i & 2) == 0 ? parent_y : (parent_y + 1)) - min_qy;\n");
        sb.append("    int qz = ((min_i & 1) == 0 ? parent_z : (parent_z + 1)) - min_qz + 1;\n");
        sb.append("    qx = ").append(clampFn).append("(qx, 0, 5);\n");
        sb.append("    qz = ").append(clampFn).append("(qz, 0, 5);\n");
        sb.append("    qy = ").append(clampFn).append("(qy, 0, q_size_y - 1);\n");
        sb.append("    return (int)chunk_biomes[(qx + qz * 6) * q_size_y + qy];\n");
        sb.append("}\n\n");

        sb.append("static inline int gl_biome_in_mask(\n");
        sb.append("    int* biome_id_p,\n");
        sb.append("    const int x, const int y, const int z,\n");
        sb.append("    const ").append(i64).append(" zoom_seed,\n");
        sb.append("    ").append(gq).append("const uchar* ").append(rq).append(" chunk_biomes,\n");
        sb.append("    const int min_qx, const int min_qy, const int min_qz, const int q_size_y,\n");
        sb.append("    const ulong m0, const ulong m1, const ulong m2, const ulong m3)\n");
        sb.append("{\n");
        sb.append("    int b = *biome_id_p;\n");
        sb.append("    if (b < 0) {\n");
        sb.append("        b = gl_biome_manager_get(x, y, z, zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y);\n");
        sb.append("        *biome_id_p = b;\n");
        sb.append("    }\n");
        sb.append("    if (b < 64) return (int)((m0 >> b) & 1").append(u64Sfx).append(");\n");
        sb.append("    if (b < 128) return (int)((m1 >> (b - 64)) & 1").append(u64Sfx).append(");\n");
        sb.append("    if (b < 192) return (int)((m2 >> (b - 128)) & 1").append(u64Sfx).append(");\n");
        sb.append("    if (b < 254) return (int)((m3 >> (b - 192)) & 1").append(u64Sfx).append(");\n");
        sb.append("    return 0;\n");
        sb.append("}\n\n");

        if (ctx.usesClayBands && !(hostC && ctx.dynamicSeedTables)) {
            final BlockState[] bands = ctx.materialSystem.goldleaf$clayBands();
            sb.append(cq).append("uchar gl_clay_bands[192] = {");
            for (int i = 0; i < 192; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                final int id = ctx.blockToId.getOrDefault(bands[i % bands.length], 1);
                sb.append(id);
            }
            sb.append("};\n\n");
        }
        sb.append("#define GL_BIOME_ERODED_BADLANDS ").append(erodedBadlandsId).append('\n');
        sb.append("#define GL_BIOME_FROZEN_OCEAN ").append(frozenOceanId).append('\n');
        sb.append("#define GL_BIOME_DEEP_FROZEN_OCEAN ").append(deepFrozenOceanId).append("\n\n");

        final boolean needFrozenSimplex = ctx.icebergSurfaceAuxIdx >= 0 || (ctx.usesTemperature && ctx.usesFrozenTemperature);
        if (needFrozenSimplex || ctx.usesTemperature) {
            emitSimplex2dCore(sb, hostC);
        }
        if (needFrozenSimplex) {
            emitFrozenOceanSimplexHelpers(sb, hostC);
        }
        if (ctx.usesTemperature) {
            emitTemperatureConditionHelpers(sb, ctx, hostC);
        }
        if (ctx.hasOreVeinRules) {
            sb.append("static inline float gl_ore_trilinear(").append(lq).append("const float* grid, const int lx, const int by, const int lz) {\n");
            sb.append("    const int rel_y = by + 64;\n");
            sb.append("    const int cx = lx >> 2;\n");
            sb.append("    const int cy = rel_y >> 3;\n");
            sb.append("    const float fx = (float)(lx & 3) * 0.25f;\n");
            sb.append("    const float fz = (float)(lz & 3) * 0.25f;\n");
            sb.append("    const float fy = (float)(rel_y & 7) * 0.125f;\n");
            if (hostC) {
                sb.append("    const int cz = lz >> 2;\n");
                sb.append("    const int b0 = cy * 25 + cz * 5 + cx;\n");
                sb.append("    const int b1 = b0 + 25;\n");
            } else {
                sb.append("    const int b0 = cy * 10 + cx;\n");
                sb.append("    const int b1 = b0 + 10;\n");
            }
            sb.append("    const float x00 = grid[b0] + fx * (grid[b0 + 1] - grid[b0]);\n");
            sb.append("    const float x10 = grid[b1] + fx * (grid[b1 + 1] - grid[b1]);\n");
            sb.append("    const float x01 = grid[b0 + 5] + fx * (grid[b0 + 6] - grid[b0 + 5]);\n");
            sb.append("    const float x11 = grid[b1 + 5] + fx * (grid[b1 + 6] - grid[b1 + 5]);\n");
            sb.append("    const float y0 = x00 + fy * (x10 - x00);\n");
            sb.append("    const float y1 = x01 + fy * (x11 - x01);\n");
            sb.append("    return y0 + fz * (y1 - y0);\n");
            sb.append("}\n\n");
        }
    }

    private static void emitSimplex2dCore(final StringBuilder sb, final boolean hostC) {
        final String cq = hostC ? "static const " : "__constant ";
        final String cpq = hostC ? "const " : "__constant const ";
        sb.append(cq).append("float gl_s2_gx[12] = {1.0f,-1.0f,1.0f,-1.0f,1.0f,-1.0f,1.0f,-1.0f,0.0f,0.0f,0.0f,0.0f};\n");
        sb.append(cq).append("float gl_s2_gy[12] = {1.0f,1.0f,-1.0f,-1.0f,0.0f,0.0f,0.0f,0.0f,1.0f,-1.0f,1.0f,-1.0f};\n");
        sb.append("static inline float gl_simplex_2d(").append(cpq).append("uchar* perm, const float xin, const float yin) {\n");
        sb.append("    const float F2 = 0.3660254037844386f;\n");
        sb.append("    const float G2 = 0.21132486540518713f;\n");
        sb.append("    const float s = (xin + yin) * F2;\n");
        sb.append("    const int i = (int)floor(xin + s);\n");
        sb.append("    const int j = (int)floor(yin + s);\n");
        sb.append("    const float t = (float)(i + j) * G2;\n");
        sb.append("    const float x0 = xin - ((float)i - t);\n");
        sb.append("    const float y0 = yin - ((float)j - t);\n");
        sb.append("    const int i1 = (x0 > y0) ? 1 : 0;\n");
        sb.append("    const int j1 = (x0 > y0) ? 0 : 1;\n");
        sb.append("    const float x1 = x0 - (float)i1 + G2;\n");
        sb.append("    const float y1 = y0 - (float)j1 + G2;\n");
        sb.append("    const float x2 = x0 - 1.0f + 2.0f * G2;\n");
        sb.append("    const float y2 = y0 - 1.0f + 2.0f * G2;\n");
        sb.append("    const int ii = i & 255;\n");
        sb.append("    const int jj = j & 255;\n");
        sb.append("    const int gi0 = (int)perm[(ii + (int)perm[jj]) & 255] % 12;\n");
        sb.append("    const int gi1 = (int)perm[(ii + i1 + (int)perm[(jj + j1) & 255]) & 255] % 12;\n");
        sb.append("    const int gi2 = (int)perm[(ii + 1 + (int)perm[(jj + 1) & 255]) & 255] % 12;\n");
        sb.append("    float n = 0.0f;\n");
        sb.append("    float t0 = 0.5f - x0 * x0 - y0 * y0;\n");
        sb.append("    if (t0 > 0.0f) { t0 *= t0; n += t0 * t0 * (gl_s2_gx[gi0] * x0 + gl_s2_gy[gi0] * y0); }\n");
        sb.append("    float t1 = 0.5f - x1 * x1 - y1 * y1;\n");
        sb.append("    if (t1 > 0.0f) { t1 *= t1; n += t1 * t1 * (gl_s2_gx[gi1] * x1 + gl_s2_gy[gi1] * y1); }\n");
        sb.append("    float t2 = 0.5f - x2 * x2 - y2 * y2;\n");
        sb.append("    if (t2 > 0.0f) { t2 *= t2; n += t2 * t2 * (gl_s2_gx[gi2] * x2 + gl_s2_gy[gi2] * y2); }\n");
        sb.append("    return 70.0f * n;\n");
        sb.append("}\n\n");
    }

    private static void emitTemperatureConditionHelpers(final StringBuilder sb, final CompilationContext ctx, final boolean hostC) {
        final String gq = hostC ? "" : "__global ";
        final String cq = hostC ? "static const " : "__constant ";
        final String rq = hostC ? "GL_RESTRICT" : "restrict";
        final String i64 = hostC ? "int64_t" : "long";
        final String u64Sfx = hostC ? "ULL" : "UL";
        final net.minecraft.world.level.levelgen.WorldgenRandom tempRng =
            new net.minecraft.world.level.levelgen.WorldgenRandom(new net.minecraft.world.level.levelgen.LegacyRandomSource(1234L));
        emitSimplexPermTable(sb, "gl_simplex_temp_perm", buildSimplexPerms(tempRng), hostC);
        sb.append(cq).append("float gl_biome_base_temp[256] = {");
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(formatFloatLiteral(ctx.biomeBaseTemp[i]));
        }
        sb.append("};\n");
        sb.append(cq).append("ulong gl_biome_frozen_mask[4] = {")
            .append(toUnsignedHex(ctx.biomeFrozenMask[0], hostC)).append(',')
            .append(toUnsignedHex(ctx.biomeFrozenMask[1], hostC)).append(',')
            .append(toUnsignedHex(ctx.biomeFrozenMask[2], hostC)).append(',')
            .append(toUnsignedHex(ctx.biomeFrozenMask[3], hostC)).append("};\n");
        final int snowLevel = ctx.seaLevel + 17;
        sb.append("static inline int gl_is_cold_enough_to_snow(\n");
        sb.append("    int* biome_id_cache,\n");
        sb.append("    const int bx, const int by, const int bz,\n");
        sb.append("    const ").append(i64).append(" biome_zoom_seed,\n");
        sb.append("    ").append(gq).append("const uchar* ").append(rq).append(" chunk_biomes,\n");
        sb.append("    const int min_qx, const int min_qy, const int min_qz, const int q_size_y)\n");
        sb.append("{\n");
        sb.append("    int b = *biome_id_cache;\n");
        sb.append("    if (b < 0) {\n");
        sb.append("        b = gl_biome_manager_get(bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y);\n");
        sb.append("        *biome_id_cache = b;\n");
        sb.append("    }\n");
        sb.append("    const int ub = b & 255;\n");
        sb.append("    float temp = gl_biome_base_temp[ub];\n");
        if (ctx.usesFrozenTemperature) {
            sb.append("    if (((gl_biome_frozen_mask[ub >> 6] >> (ub & 63)) & 1").append(u64Sfx).append(") != 0").append(u64Sfx).append(" && gl_frozen_ocean_should_melt(bx, bz) != 0) {\n");
            sb.append("        temp = 0.2f;\n");
            sb.append("    }\n");
        }
        sb.append("    if (by > ").append(snowLevel).append(") {\n");
        sb.append("        const float v = gl_simplex_2d(gl_simplex_temp_perm, (float)bx * 0.125f, (float)bz * 0.125f) * 8.0f;\n");
        sb.append("        temp -= (v + (float)(by - ").append(snowLevel).append(")) * 0.05f / 40.0f;\n");
        sb.append("    }\n");
        sb.append("    return temp < 0.15f ? 1 : 0;\n");
        sb.append("}\n\n");
    }

    private static void emitFrozenOceanSimplexHelpers(final StringBuilder sb, final boolean hostC) {
        final net.minecraft.world.level.levelgen.WorldgenRandom frozenRng =
            new net.minecraft.world.level.levelgen.WorldgenRandom(new net.minecraft.world.level.levelgen.LegacyRandomSource(3456L));
        emitSimplexPermTable(sb, "gl_simplex_f0_perm", buildSimplexPerms(frozenRng), hostC);
        emitSimplexPermTable(sb, "gl_simplex_f1_perm", buildSimplexPerms(frozenRng), hostC);
        emitSimplexPermTable(sb, "gl_simplex_f2_perm", buildSimplexPerms(frozenRng), hostC);
        final net.minecraft.world.level.levelgen.WorldgenRandom infoRng =
            new net.minecraft.world.level.levelgen.WorldgenRandom(new net.minecraft.world.level.levelgen.LegacyRandomSource(2345L));
        emitSimplexPermTable(sb, "gl_simplex_info_perm", buildSimplexPerms(infoRng), hostC);
        sb.append("static inline int gl_frozen_ocean_should_melt(const int bx, const int bz) {\n");
        sb.append("    const float fx = (float)bx * 0.05f;\n");
        sb.append("    const float fz = (float)bz * 0.05f;\n");
        sb.append("    const float fnoise = gl_simplex_2d(gl_simplex_f0_perm, fx, fz) * 0.14285715f\n");
        sb.append("        + gl_simplex_2d(gl_simplex_f1_perm, fx * 0.5f, fz * 0.5f) * 0.2857143f\n");
        sb.append("        + gl_simplex_2d(gl_simplex_f2_perm, fx * 0.25f, fz * 0.25f) * 0.5714286f;\n");
        sb.append("    const float edge = gl_simplex_2d(gl_simplex_info_perm, (float)bx * 0.2f, (float)bz * 0.2f);\n");
        sb.append("    if (fnoise * 7.0f + edge < 0.3f) {\n");
        sb.append("        const float small = gl_simplex_2d(gl_simplex_info_perm, (float)bx * 0.09f, (float)bz * 0.09f);\n");
        sb.append("        if (small < 0.8f) return 1;\n");
        sb.append("    }\n");
        sb.append("    return 0;\n");
        sb.append("}\n\n");
    }

    private static byte[] buildSimplexPerms(final net.minecraft.util.RandomSource random) {
        // Mirror GradientNoise(random, 0.0) constructor RNG consumption
        random.nextDouble();
        random.nextDouble();
        random.nextDouble();
        final byte[] perms = new byte[256];
        for (int i = 0; i < 256; i++) {
            perms[i] = (byte) i;
        }
        for (int i = 0; i < 256; i++) {
            final int offset = random.nextInt(256 - i);
            final byte tmp = perms[i];
            perms[i] = perms[offset + i];
            perms[offset + i] = tmp;
        }
        return perms;
    }

    private static void emitSimplexPermTable(final StringBuilder sb, final String name, final byte[] perms, final boolean hostC) {
        sb.append(hostC ? "static const " : "__constant ").append("uchar ").append(name).append("[256] = {");
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(perms[i] & 0xFF);
        }
        sb.append("};\n");
    }

    private static int findPreambleSplitIndex(final String helpersSource) {
        final int q32Idx = helpersSource.indexOf("q32_to_f32(");
        if (q32Idx >= 0) {
            final int closeIdx = helpersSource.indexOf("}\n", q32Idx);
            if (closeIdx >= 0) {
                return closeIdx + 2;
            }
        }
        final int pragmaIdx = helpersSource.indexOf("#pragma OPENCL FP_CONTRACT OFF");
        if (pragmaIdx >= 0) {
            final int nlIdx = helpersSource.indexOf('\n', pragmaIdx);
            if (nlIdx >= 0) {
                return nlIdx + 1;
            }
        }
        return 0;
    }

    private static void emitLazyNoise2dHelper(
        final StringBuilder sb,
        final CompilationContext ctx,
        final List<String> auxCalls,
        final boolean hostC
    ) {
        final int count = ctx.noise2dToAuxIdx.size();
        if (count == 0) {
            return;
        }
        final String spillDecl = !hostC
            ? ", __global const int* restrict gl_lut_spill"
            : (ctx.dynamicSeedTables ? ", const int32_t* GL_RESTRICT gl_perlin_padj_all, const double* GL_RESTRICT gl_perlin_origins" : "");
        if (count <= 8) {
            sb.append("static float gl_get_n2d(const int slot, const int bx, const int bz, uint* n2d_mask, float* n2d_cache").append(spillDecl).append(") {\n");
            sb.append("    const uint bit = 1u << (uint)slot;\n");
            sb.append("    if ((*n2d_mask & bit) != 0u) {\n");
            sb.append("        return n2d_cache[slot];\n");
            sb.append("    }\n");
        } else {
            sb.append("static float gl_get_n2d(const int slot, const int bx, const int bz, short* n2d_tag, float* n2d_val").append(spillDecl).append(") {\n");
            sb.append("    const int idx = slot & 7;\n");
            sb.append("    if (n2d_tag[idx] == (short)slot) {\n");
            sb.append("        return n2d_val[idx];\n");
            sb.append("    }\n");
        }
        sb.append("    const int by = 0;\n");
        if (hostC) {
            sb.append("    (void)bx; (void)by; (void)bz;\n");
            if (ctx.dynamicSeedTables) {
                sb.append("    (void)gl_perlin_padj_all; (void)gl_perlin_origins;\n");
            }
        }
        sb.append("    float v = 0.0f;\n");
        sb.append("    switch (slot) {\n");
        int slot = 0;
        for (final int auxIdx : ctx.noise2dToAuxIdx.values()) {
            sb.append("        case ").append(slot++).append(": v = ").append(auxCalls.get(auxIdx)).append("; break;\n");
        }
        sb.append("        default: break;\n");
        sb.append("    }\n");
        if (count <= 8) {
            sb.append("    *n2d_mask |= bit;\n");
            sb.append("    n2d_cache[slot] = v;\n");
        } else {
            sb.append("    n2d_tag[idx] = (short)slot;\n");
            sb.append("    n2d_val[idx] = v;\n");
        }
        sb.append("    return v;\n");
        sb.append("}\n\n");
    }

    private static void emitMaterialRuleEvaluator(
        final StringBuilder sb,
        final MaterialRule rootRule,
        final CompilationContext ctx,
        final List<String> auxCalls,
        final boolean hostC
    ) {
        final String gq = hostC ? "" : "__global ";
        final String lq = hostC ? "" : "__local ";
        final String rq = hostC ? "GL_RESTRICT" : "restrict";
        final String i64 = hostC ? "int64_t" : "long";
        final boolean dyn = hostC && ctx.dynamicSeedTables;
        emitLazyNoise2dHelper(sb, ctx, auxCalls, hostC);
        sb.append("static int gl_eval_material_rule(\n");
        sb.append("    const int bx, const int by, const int bz,\n");
        sb.append("    const ").append(i64).append(" biome_zoom_seed,\n");
        sb.append("    ").append(gq).append("const uchar* ").append(rq).append(" chunk_biomes,\n");
        sb.append("    const int min_qx, const int min_qy, const int min_qz, const int q_size_y,\n");
        sb.append("    const int surface_depth,\n");
        sb.append("    const float surface_secondary,\n");
        sb.append("    const int min_surface_level,\n");
        sb.append("    const int grad_x, const int grad_z,\n");
        sb.append("    const int stone_above, const int stone_below,\n");
        sb.append("    const int water_height,\n");
        final boolean hasMoreAfterClay = ctx.hasOreVeinRules || !ctx.noise2dToAuxIdx.isEmpty() || !hostC || dyn;
        sb.append("    const float clay_offset").append(hasMoreAfterClay ? ",\n" : ")\n");
        if (ctx.hasOreVeinRules) {
            sb.append("    const int lx, const int lz,\n");
            sb.append("    const int ore_has_vein,\n");
            sb.append("    ").append(lq).append("const float* ore_toggle,\n");
            sb.append("    ").append(lq).append("const float* ore_vein_a,\n");
            final boolean hasMoreAfterOre = !ctx.noise2dToAuxIdx.isEmpty() || !hostC || dyn;
            sb.append("    ").append(lq).append("const float* ore_vein_b").append(hasMoreAfterOre ? ",\n" : ")\n");
        }
        if (!ctx.noise2dToAuxIdx.isEmpty()) {
            final boolean hasMoreAfterN2d = !hostC || dyn;
            if (ctx.noise2dToAuxIdx.size() <= 8) {
                sb.append("    uint* n2d_mask, float* n2d_cache").append(hasMoreAfterN2d ? ",\n" : ")\n");
            } else {
                sb.append("    short* n2d_tag, float* n2d_val").append(hasMoreAfterN2d ? ",\n" : ")\n");
            }
        }
        if (!hostC) {
            sb.append("    __global const int* restrict gl_lut_spill)\n");
        } else if (dyn) {
            sb.append("    const int32_t* GL_RESTRICT gl_perlin_padj_all,\n");
            sb.append("    const double* GL_RESTRICT gl_perlin_origins,\n");
            sb.append("    const uint8_t* GL_RESTRICT gl_clay_bands,\n");
            sb.append("    const uint64_t* GL_RESTRICT gl_rng_seeds,\n");
            sb.append("    const int32_t generate_flat_bedrock)\n");
        }
        sb.append("{\n");
        if (hostC) {
            sb.append("    (void)bx; (void)by; (void)bz; (void)biome_zoom_seed; (void)chunk_biomes;\n");
            sb.append("    (void)min_qx; (void)min_qy; (void)min_qz; (void)q_size_y;\n");
            sb.append("    (void)surface_depth; (void)surface_secondary; (void)min_surface_level;\n");
            sb.append("    (void)grad_x; (void)grad_z; (void)stone_above; (void)stone_below;\n");
            sb.append("    (void)water_height; (void)clay_offset;\n");
            if (ctx.hasOreVeinRules) {
                sb.append("    (void)lx; (void)lz; (void)ore_has_vein; (void)ore_toggle; (void)ore_vein_a; (void)ore_vein_b;\n");
            }
            if (!ctx.noise2dToAuxIdx.isEmpty()) {
                sb.append(ctx.noise2dToAuxIdx.size() <= 8
                    ? "    (void)n2d_mask; (void)n2d_cache;\n"
                    : "    (void)n2d_tag; (void)n2d_val;\n");
            }
            if (dyn) {
                sb.append("    (void)gl_perlin_padj_all; (void)gl_perlin_origins; (void)gl_clay_bands; (void)gl_rng_seeds; (void)generate_flat_bedrock;\n");
            }
        }
        sb.append("    int biome_id = -1;\n");
        sb.append("    (void)biome_id;\n");
        emitRuleBody(sb, rootRule, ctx, auxCalls, "    ", hostC);
        sb.append("    return -1;\n");
        sb.append("}\n\n");
    }

    private static void emitRuleBody(
        final StringBuilder sb,
        final MaterialRule rule,
        final CompilationContext ctx,
        final List<String> auxCalls,
        final String indent,
        final boolean hostC
    ) {
        if (rule instanceof MaterialRule.HolderHolder hh) {
            emitRuleBody(sb, hh.holder().value(), ctx, auxCalls, indent, hostC);
        } else if (rule instanceof SequenceRule seq) {
            for (final MaterialRule child : seq.sequence()) {
                emitRuleBody(sb, child, ctx, auxCalls, indent, hostC);
            }
        } else if (rule instanceof ConditionRule cond) {
            final String condExpr = emitConditionExpr(cond.ifTrue(), ctx, auxCalls, hostC);
            sb.append(indent).append("if (").append(condExpr).append(") {\n");
            emitRuleBody(sb, cond.thenRun(), ctx, auxCalls, indent + "    ", hostC);
            sb.append(indent).append("}\n");
        } else if (rule instanceof BlockRule blk) {
            final int id = ctx.blockToId.get(blk.resultState());
            sb.append(indent).append("return ").append(id).append(";\n");
        } else if (rule instanceof BandlandsRule) {
            sb.append(indent).append("{\n");
            sb.append(indent).append("    const int cb_idx = (by + (int)floor(clay_offset * 4.0f + 0.5f)) % 192;\n");
            sb.append(indent).append("    return (int)gl_clay_bands[cb_idx < 0 ? cb_idx + 192 : cb_idx];\n");
            sb.append(indent).append("}\n");
        } else if (rule instanceof OreVeinRule ore) {
            final int[] customIdx = ctx.customOreVeinAuxIdx.get(ore);
            if (customIdx != null) {
                final int oreId = ctx.blockToId.get(ore.oreBlock());
                final int rawOreId = ctx.blockToId.get(ore.rawOreBlock());
                final int fillerId = ctx.blockToId.get(ore.fillerBlock());
                sb.append(indent).append("{\n");
                sb.append(indent).append("    const float ov_d = ").append(auxCalls.get(customIdx[0])).append(";\n");
                sb.append(indent).append("    if (ov_d > 0.0f) {\n");
                final PositionalRngSpec oreRng = Objects.requireNonNull(ctx.oreRng, "oreRng");
                final String oreFloatCall;
                if (hostC && ctx.dynamicSeedTables) {
                    final int slot = ctx.allocDynamicRngSlot(oreRng);
                    if (oreRng.isLegacy()) {
                        sb.append(indent).append("        ulong os = gl_legacy_init(bx, by, bz, gl_rng_seeds[").append(slot).append("]);\n");
                        oreFloatCall = "gl_legacy_next_float(&os)";
                    } else {
                        sb.append(indent).append("        ulong os0 = gl_mth_get_seed(bx, by, bz) ^ gl_rng_seeds[").append(slot).append("];\n");
                        sb.append(indent).append("        ulong os1 = gl_rng_seeds[").append(slot + 1).append("];\n");
                        oreFloatCall = "gl_xoroshiro_next_float(&os0, &os1)";
                    }
                } else if (oreRng.isLegacy()) {
                    sb.append(indent).append("        ulong os = gl_legacy_init(bx, by, bz, ").append(toUnsignedHex(oreRng.seedLo(), hostC)).append(");\n");
                    oreFloatCall = "gl_legacy_next_float(&os)";
                } else {
                    sb.append(indent).append("        ulong os0 = gl_mth_get_seed(bx, by, bz) ^ ").append(toUnsignedHex(oreRng.seedLo(), hostC)).append(";\n");
                    sb.append(indent).append("        ulong os1 = ").append(toUnsignedHex(oreRng.seedHi(), hostC)).append(";\n");
                    oreFloatCall = "gl_xoroshiro_next_float(&os0, &os1)";
                }
                sb.append(indent).append("        if (").append(oreFloatCall).append(" <= ov_d) {\n");
                sb.append(indent).append("            const float ov_r = ").append(auxCalls.get(customIdx[1])).append(";\n");
                sb.append(indent).append("            if (").append(oreFloatCall).append(" < ov_r && (").append(auxCalls.get(customIdx[2])).append(") < 0.0f) {\n");
                sb.append(indent).append("                return (").append(oreFloatCall).append(" < ").append(formatFloatLiteral(ore.rawOreChance())).append(") ? ").append(rawOreId).append(" : ").append(oreId).append(";\n");
                sb.append(indent).append("            }\n");
                sb.append(indent).append("            return ").append(fillerId).append(";\n");
                sb.append(indent).append("        }\n");
                sb.append(indent).append("    }\n");
                sb.append(indent).append("}\n");
                return;
            }
            final int[] yBounds = tryExtractYBounds(ore.density());
            final int minY = yBounds != null ? yBounds[0] : -60;
            final int maxY = yBounds != null ? yBounds[1] : 50;
            final boolean whenPos = minY >= 0;
            final int oreId = ctx.blockToId.get(ore.oreBlock());
            final int rawOreId = ctx.blockToId.get(ore.rawOreBlock());
            final int fillerId = ctx.blockToId.get(ore.fillerBlock());
            final String minIntFn = hostC ? "gl_host_min_i" : "min";
            final String clampFloatFn = hostC ? "gl_host_clamp_f" : "clamp";
            sb.append(indent).append("if (ore_has_vein != 0 && by >= ").append(minY).append(" && by < ").append(maxY).append(") {\n");
            sb.append(indent).append("    const float vt = gl_ore_trilinear(ore_toggle, lx, by, lz);\n");
            sb.append(indent).append("    const float v_signed = ").append(whenPos ? "vt" : "-vt").append(";\n");
            sb.append(indent).append("    if (v_signed >= 0.4f) {\n");
            sb.append(indent).append("        const float dist_edge = (float)").append(minIntFn).append("(").append(maxY).append(" - by, by - ").append(minY).append(");\n");
            sb.append(indent).append("        const float roundoff = ").append(clampFloatFn).append("(dist_edge * 0.05f, 0.0f, 1.0f) * 0.2f - 0.2f;\n");
            sb.append(indent).append("        if (v_signed - 0.4f + roundoff >= 0.0f) {\n");
            sb.append(indent).append("            const float va = fabs(gl_ore_trilinear(ore_vein_a, lx, by, lz));\n");
            sb.append(indent).append("            const float vb = fabs(gl_ore_trilinear(ore_vein_b, lx, by, lz));\n");
            sb.append(indent).append("            if (0.08f - fmax(va, vb) >= 0.0f) {\n");
            final PositionalRngSpec oreRng = Objects.requireNonNull(ctx.oreRng, "oreRng");
            final String oreFloatCall;
            if (hostC && ctx.dynamicSeedTables) {
                final int slot = ctx.allocDynamicRngSlot(oreRng);
                if (oreRng.isLegacy()) {
                    sb.append(indent).append("                ulong os = gl_legacy_init(bx, by, bz, gl_rng_seeds[").append(slot).append("]);\n");
                    oreFloatCall = "gl_legacy_next_float(&os)";
                } else {
                    sb.append(indent).append("                ulong os0 = gl_mth_get_seed(bx, by, bz) ^ gl_rng_seeds[").append(slot).append("];\n");
                    sb.append(indent).append("                ulong os1 = gl_rng_seeds[").append(slot + 1).append("];\n");
                    oreFloatCall = "gl_xoroshiro_next_float(&os0, &os1)";
                }
            } else if (oreRng.isLegacy()) {
                sb.append(indent).append("                ulong os = gl_legacy_init(bx, by, bz, ").append(toUnsignedHex(oreRng.seedLo(), hostC)).append(");\n");
                oreFloatCall = "gl_legacy_next_float(&os)";
            } else {
                sb.append(indent).append("                ulong os0 = gl_mth_get_seed(bx, by, bz) ^ ").append(toUnsignedHex(oreRng.seedLo(), hostC)).append(";\n");
                sb.append(indent).append("                ulong os1 = ").append(toUnsignedHex(oreRng.seedHi(), hostC)).append(";\n");
                oreFloatCall = "gl_xoroshiro_next_float(&os0, &os1)";
            }
            sb.append(indent).append("                if (").append(oreFloatCall).append(" <= 0.7f) {\n");
            sb.append(indent).append("                    const float rich = 0.1f + ").append(clampFloatFn).append("((fabs(vt) - 0.4f) * 5.0f, 0.0f, 1.0f) * 0.2f;\n");
            sb.append(indent).append("                    if (").append(oreFloatCall).append(" < rich && (-0.3f - (").append(auxCalls.get(ctx.oreGapAuxIdx)).append(")) < 0.0f) {\n");
            sb.append(indent).append("                        return (").append(oreFloatCall).append(" < ").append(formatFloatLiteral(ore.rawOreChance())).append(") ? ").append(rawOreId).append(" : ").append(oreId).append(";\n");
            sb.append(indent).append("                    }\n");
            sb.append(indent).append("                    return ").append(fillerId).append(";\n");
            sb.append(indent).append("                }\n");
            sb.append(indent).append("            }\n");
            sb.append(indent).append("        }\n");
            sb.append(indent).append("    }\n");
            sb.append(indent).append("}\n");
        }
    }

    private static boolean isVanillaOverworldOreVein(final OreVeinRule ore, final CompilationContext ctx) {
        if (ctx.worldGenContext.getMinGenY() != -64) {
            return false;
        }
        final boolean isCopper;
        if (ore.density() instanceof DensityFunctions.HolderHolder(Holder<DensityFunction> dHolder)) {
            final var keyOpt = dHolder.unwrapKey();
            if (keyOpt.isEmpty()) {
                return false;
            }
            final var key = keyOpt.get();
            if (key.equals(net.minecraft.world.level.levelgen.NoiseRouterData.ORE_VEIN_COPPER_DENSITY)) {
                isCopper = true;
            } else if (key.equals(net.minecraft.world.level.levelgen.NoiseRouterData.ORE_VEIN_IRON_DENSITY)) {
                isCopper = false;
            } else {
                return false;
            }
        } else {
            return false;
        }
        if (!(ore.richness() instanceof DensityFunctions.HolderHolder(Holder<DensityFunction> rHolder))
            || !rHolder.unwrapKey().map(k -> k.equals(net.minecraft.world.level.levelgen.NoiseRouterData.ORE_VEIN_RICHNESS)).orElse(false)) {
            return false;
        }
        if (!(ore.fillerGap() instanceof DensityFunctions.HolderHolder(Holder<DensityFunction> gHolder))
            || !gHolder.unwrapKey().map(k -> k.equals(net.minecraft.world.level.levelgen.NoiseRouterData.ORE_VEIN_GAP)).orElse(false)) {
            return false;
        }
        final int[] yBounds = tryExtractYBounds(ore.density());
        if (yBounds == null) {
            return false;
        }
        if (isCopper) {
            return ore.oreBlock().equals(Blocks.COPPER_ORE.defaultBlockState())
                && ore.rawOreBlock().equals(Blocks.RAW_COPPER_BLOCK.defaultBlockState())
                && ore.fillerBlock().equals(Blocks.GRANITE.defaultBlockState())
                && yBounds[0] == 0 && yBounds[1] == 50;
        }
        return ore.oreBlock().equals(Blocks.DEEPSLATE_IRON_ORE.defaultBlockState())
            && ore.rawOreBlock().equals(Blocks.RAW_IRON_BLOCK.defaultBlockState())
            && ore.fillerBlock().equals(Blocks.TUFF.defaultBlockState())
            && yBounds[0] == -60 && yBounds[1] == -8;
    }

    private static int @Nullable [] tryExtractYBounds(final DensityFunction fn) {
        DensityFunction cur = fn;
        while (cur instanceof DensityFunctions.HolderHolder(Holder<DensityFunction> holder)) {
            cur = holder.value();
        }
        if (cur instanceof RangeChoiceFunction rc) {
            final float lo = rc.minInclusive();
            final float hi = rc.maxExclusive();
            if (lo >= -256.0f && hi <= 512.0f && lo < hi) {
                return new int[] {(int) Math.floor(lo), (int) Math.ceil(hi)};
            }
        }
        return null;
    }

    private static String emitConditionExpr(
        final MaterialCondition cond,
        final CompilationContext ctx,
        final List<String> auxCalls,
        final boolean hostC
    ) {
        if (cond instanceof MaterialCondition.HolderHolder hh) {
            return emitConditionExpr(hh.holder().value(), ctx, auxCalls, hostC);
        }
        if (cond instanceof NotCondition not) {
            return "(!(" + emitConditionExpr(not.target(), ctx, auxCalls, hostC) + "))";
        }
        if (cond instanceof BiomeCondition bc) {
            long m0 = 0L, m1 = 0L, m2 = 0L, m3 = 0L;
            for (final Holder<Biome> b : bc.biomes()) {
                final int id = ctx.biomeKeyToId.get(b.unwrapKey().orElseThrow());
                if (id < 64) {
                    m0 |= (1L << id);
                } else if (id < 128) {
                    m1 |= (1L << (id - 64));
                } else if (id < 192) {
                    m2 |= (1L << (id - 128));
                } else {
                    m3 |= (1L << (id - 192));
                }
            }
            return "gl_biome_in_mask(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y, "
                + toUnsignedHex(m0, hostC) + ", " + toUnsignedHex(m1, hostC) + ", " + toUnsignedHex(m2, hostC) + ", " + toUnsignedHex(m3, hostC) + ")";
        }
        if (cond instanceof StoneDepthCondition sdc) {
            final String depthVar = sdc.surfaceType() == CaveSurface.CEILING ? "stone_below" : "stone_above";
            final StringBuilder e = new StringBuilder();
            e.append("(").append(depthVar).append(" <= (").append(1 + sdc.offset());
            if (sdc.addSurfaceDepth()) {
                e.append(" + surface_depth");
            }
            if (sdc.secondaryDepthRange() != 0) {
                e.append(" + (int)((surface_secondary + 1.0f) * ").append(0.5f * sdc.secondaryDepthRange()).append("f)");
            }
            e.append("))");
            return e.toString();
        }
        if (cond instanceof YCondition yc) {
            final int anchorY = yc.anchor().resolveY(ctx.worldGenContext);
            final String lhs = yc.addStoneDepth() ? "(by + stone_above)" : "by";
            final String rhs = yc.surfaceDepthMultiplier() == 0
                ? Integer.toString(anchorY)
                : "(" + anchorY + " + surface_depth * " + yc.surfaceDepthMultiplier() + ")";
            return "(" + lhs + " >= " + rhs + ")";
        }
        if (cond instanceof WaterCondition wc) {
            final String lhs = wc.addStoneDepth() ? "(by + stone_above)" : "by";
            final String rhs = "(water_height + " + wc.offset()
                + (wc.surfaceDepthMultiplier() == 0 ? "" : " + surface_depth * " + wc.surfaceDepthMultiplier()) + ")";
            return "(water_height == -2147483648 || " + lhs + " >= " + rhs + ")";
        }
        if (cond instanceof SteepCondition) {
            return "(grad_x <= -4 || grad_z >= 4)";
        }
        if (cond instanceof HoleCondition) {
            return "(surface_depth <= 0)";
        }
        if (cond instanceof AbovePreliminarySurfaceCondition) {
            return "(by >= min_surface_level)";
        }
        if (cond instanceof NoiseThresholdCondition ntc) {
            final String valExpr;
            if (ntc.is3d()) {
                final int auxIdx = ctx.noise3dToAuxIdx.get(ntc.noise());
                valExpr = "(" + auxCalls.get(auxIdx) + ")";
            } else {
                int cacheSlot = 0;
                for (final ResourceKey<NormalNoise> k : ctx.noise2dToAuxIdx.keySet()) {
                    if (k.equals(ntc.noise())) {
                        break;
                    }
                    cacheSlot++;
                }
                final String spillArg = !hostC
                    ? ", gl_lut_spill"
                    : (ctx.dynamicSeedTables ? ", gl_perlin_padj_all, gl_perlin_origins" : "");
                valExpr = ctx.noise2dToAuxIdx.size() <= 8
                    ? "gl_get_n2d(" + cacheSlot + ", bx, bz, n2d_mask, n2d_cache" + spillArg + ")"
                    : "gl_get_n2d(" + cacheSlot + ", bx, bz, n2d_tag, n2d_val" + spillArg + ")";
            }
            final String lo = formatFloatLiteral(ntc.minThreshold());
            final String hi = formatFloatLiteral(ntc.maxThreshold());
            return "(" + valExpr + " >= " + lo + " && " + valExpr + " <= " + hi + ")";
        }
        if (cond instanceof VerticalGradientCondition vgc) {
            final int trueY = vgc.trueAtAndBelow().resolveY(ctx.worldGenContext);
            final int falseY = vgc.falseAtAndAbove().resolveY(ctx.worldGenContext);
            if (trueY >= falseY) {
                return "(by <= " + trueY + ")";
            }
            final PositionalRngSpec rng = Objects.requireNonNull(
                PositionalRngSpec.from(ctx.randomState.getOrCreateRandomFactory(vgc.randomName())),
                "VerticalGradientCondition random factory"
            );
            final float invSpan = 1.0f / (float) (falseY - trueY);
            if (hostC && ctx.dynamicSeedTables) {
                final int slot = ctx.allocDynamicRngSlot(rng);
                if (rng.isLegacy()) {
                    return "gl_vertical_gradient_legacy(bx, by, bz, " + trueY + ", " + falseY + ", "
                        + formatFloatLiteral(invSpan) + ", gl_rng_seeds[" + slot + "])";
                }
                return "gl_vertical_gradient(bx, by, bz, " + trueY + ", " + falseY + ", "
                    + formatFloatLiteral(invSpan) + ", gl_rng_seeds[" + slot + "], gl_rng_seeds[" + (slot + 1) + "])";
            }
            if (rng.isLegacy()) {
                return "gl_vertical_gradient_legacy(bx, by, bz, " + trueY + ", " + falseY + ", "
                    + formatFloatLiteral(invSpan) + ", " + toUnsignedHex(rng.seedLo(), hostC) + ")";
            }
            return "gl_vertical_gradient(bx, by, bz, " + trueY + ", " + falseY + ", "
                + formatFloatLiteral(invSpan) + ", " + toUnsignedHex(rng.seedLo(), hostC) + ", "
                + toUnsignedHex(rng.seedHi(), hostC) + ")";
        }
        if (cond instanceof io.papermc.paper.world.worldgen.OptionallyFlatBedrockCondition ofb) {
            final int tempTrueY = ofb.trueAtAndBelow().resolveY(ctx.worldGenContext);
            final int tempFalseY = ofb.falseAtAndAbove().resolveY(ctx.worldGenContext);
            final int flatY = ofb.isRoof() ? Math.max(tempFalseY, tempTrueY) - 1 : Math.min(tempFalseY, tempTrueY);
            if (hostC && ctx.dynamicSeedTables) {
                if (tempTrueY >= tempFalseY) {
                    return "(generate_flat_bedrock ? (by <= " + flatY + ") : (by <= " + tempTrueY + "))";
                }
                final PositionalRngSpec rng = Objects.requireNonNull(
                    PositionalRngSpec.from(ctx.randomState.getOrCreateRandomFactory(ofb.randomName())),
                    "OptionallyFlatBedrockCondition random factory"
                );
                final int slot = ctx.allocDynamicRngSlot(rng);
                final float invSpan = 1.0f / (float) (tempFalseY - tempTrueY);
                final String gradExpr = rng.isLegacy()
                    ? "gl_vertical_gradient_legacy(bx, by, bz, " + tempTrueY + ", " + tempFalseY + ", "
                        + formatFloatLiteral(invSpan) + ", gl_rng_seeds[" + slot + "])"
                    : "gl_vertical_gradient(bx, by, bz, " + tempTrueY + ", " + tempFalseY + ", "
                        + formatFloatLiteral(invSpan) + ", gl_rng_seeds[" + slot + "], gl_rng_seeds[" + (slot + 1) + "])";
                return "(generate_flat_bedrock ? (by <= " + flatY + ") : " + gradExpr + ")";
            }
            final boolean hasFlatBedrock = ctx.generateFlatBedrock;
            final int trueY = hasFlatBedrock ? flatY : tempTrueY;
            final int falseY = hasFlatBedrock ? flatY : tempFalseY;
            if (trueY >= falseY) {
                return "(by <= " + trueY + ")";
            }
            final PositionalRngSpec rng = Objects.requireNonNull(
                PositionalRngSpec.from(ctx.randomState.getOrCreateRandomFactory(ofb.randomName())),
                "OptionallyFlatBedrockCondition random factory"
            );
            final float invSpan = 1.0f / (float) (falseY - trueY);
            if (rng.isLegacy()) {
                return "gl_vertical_gradient_legacy(bx, by, bz, " + trueY + ", " + falseY + ", "
                    + formatFloatLiteral(invSpan) + ", " + toUnsignedHex(rng.seedLo(), hostC) + ")";
            }
            return "gl_vertical_gradient(bx, by, bz, " + trueY + ", " + falseY + ", "
                + formatFloatLiteral(invSpan) + ", " + toUnsignedHex(rng.seedLo(), hostC) + ", "
                + toUnsignedHex(rng.seedHi(), hostC) + ")";
        }
        if (cond instanceof TemperatureCondition) {
            return "gl_is_cold_enough_to_snow(&biome_id, bx, by, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y)";
        }
        return "0";
    }

    private static void emitTerrainU8Kernel(
        final StringBuilder sb,
        final String primaryPrefix,
        final OpenClBackendEmitter.@Nullable CoarseInterpSpec coarseSpec,
        final String combinerCallExpr,
        final boolean defaultFluidIsAir
    ) {
        final boolean hasCoarse = coarseSpec != null;
        final int cellXz = hasCoarse ? coarseSpec.cellSizeXz() : 4;
        final int cellY = hasCoarse ? coarseSpec.cellSizeY() : 8;
        final int gXz = hasCoarse ? coarseSpec.gridSizeXz() : 5;
        final int gY = hasCoarse ? coarseSpec.gridSizeY() : 3;
        final int nCh = hasCoarse ? coarseSpec.coarseFunctionNames().size() : 0;
        final int pts2d = gXz * gXz;
        final int pts3d = gXz * gY * gXz;
        final boolean[] chIs2D = new boolean[nCh];
        final int[] chOffsets = new int[nCh];
        final int[] chSlotStart = new int[nCh];
        final int[] chSlotEnd = new int[nCh];
        int coarseLocalSize = 0;
        int totalCoarseSlots = 0;
        if (hasCoarse) {
            for (int c = 0; c < nCh; c++) {
                final String fnName = coarseSpec.coarseFunctionNames().get(c);
                chIs2D[c] = isCoarseChannel2D(primaryPrefix, fnName);
                chOffsets[c] = coarseLocalSize;
                final int pts = chIs2D[c] ? pts2d : pts3d;
                coarseLocalSize += pts;
                // Align every channel's dispatch slice to 32-lane warp boundaries for zero SIMT divergence.
                final int aligned = ((pts + 31) / 32) * 32;
                chSlotStart[c] = totalCoarseSlots;
                totalCoarseSlots += aligned;
                chSlotEnd[c] = totalCoarseSlots;
            }
        }

        sb.append("static inline float gl_bury_contrib(const float dx, const float dy, const float dz) {\n");
        sb.append("    const float d2 = dx * dx + dy * dy + dz * dz;\n");
        sb.append("    return d2 >= 36.0f ? 0.0f : (1.0f - sqrt(d2) * 0.16666667f);\n");
        sb.append("}\n\n");
        sb.append("static inline float gl_beard_contrib(const int dx, const int dy, const int dz, const int y_to_ground) {\n");
        sb.append("    if (dx < -12 || dx >= 12 || dy < -12 || dy >= 12 || dz < -12 || dz >= 12) return 0.0f;\n");
        sb.append("    const float dy_off = (float)y_to_ground + 0.5f;\n");
        sb.append("    const float d2 = (float)(dx * dx + dz * dz) + dy_off * dy_off;\n");
        sb.append("    const float val = -dy_off * rsqrt(d2 * 0.5f) * 0.5f;\n");
        sb.append("    const float dyk = (float)dy + 0.5f;\n");
        sb.append("    const float k = exp(-((float)(dx * dx + dz * dz) + dyk * dyk) * 0.0625f);\n");
        sb.append("    return val * k;\n");
        sb.append("}\n\n");
        sb.append("__kernel void ").append(TERRAIN_KERNEL_NAME).append("(\n");
        sb.append("    __global uchar* restrict out_voxels,\n");
        sb.append("    __global const int4* restrict batch_origins,\n");
        sb.append("    const int batch_count,\n");
        sb.append("    const int section_count,\n");
        sb.append("    const int sea_level,\n");
        sb.append("    const int deep_fluid_y,\n");
        sb.append("    const int min_block_y,\n");
        sb.append("    __global const int2* restrict batch_beard_meta,\n");
        sb.append("    __global const int8* restrict batch_beard_items,\n");
        sb.append("    __global const int* restrict gl_lut_spill,\n");
        sb.append("    const int use_aquifer)\n");
        sb.append("{\n");
        sb.append("    const int sec_gid = (int)get_group_id(0);\n");
        sb.append("    const int tid = (int)get_local_id(0);\n");
        sb.append("    const int total_sections = batch_count * section_count;\n");
        sb.append("    if (sec_gid >= total_sections) {\n");
        sb.append("        return;\n");
        sb.append("    }\n");
        sb.append("    const int batch_idx = sec_gid / section_count;\n");
        sb.append("    const int s = sec_gid - batch_idx * section_count;\n");
        sb.append("    const int4 orig = batch_origins[batch_idx];\n");
        sb.append("    const int sec_min_y = min_block_y + (s << 4);\n");
        sb.append("    const int lx = tid & 15;\n");
        sb.append("    const int lz = tid >> 4;\n");
        sb.append("    const int bx = orig.x + lx;\n");
        sb.append("    const int bz = orig.z + lz;\n");
        if (hasCoarse) {
            sb.append("    __local float coarse_vals[").append(coarseLocalSize).append("];\n");
            sb.append("    for (int slot = tid; slot < ").append(totalCoarseSlots).append("; slot += 256) {\n");
            for (int c = 0; c < nCh; c++) {
                final String fnName = coarseSpec.coarseFunctionNames().get(c);
                final boolean isQ32 = primaryPrefix.contains("long " + fnName + "(");
                final boolean acceptsSpill = primaryPrefix.contains(fnName + "(int ") && primaryPrefix.contains("gl_lut_spill");
                final int pts = chIs2D[c] ? pts2d : pts3d;
                sb.append(c == 0 ? "        if (slot < " : "        else if (slot < ").append(chSlotEnd[c]).append(") {\n");
                sb.append("            const int pt = slot - ").append(chSlotStart[c]).append(";\n");
                sb.append("            if (pt < ").append(pts).append(") {\n");
                sb.append("                const int cx = pt % ").append(gXz).append(";\n");
                if (chIs2D[c]) {
                    sb.append("                const int cz = pt / ").append(gXz).append(";\n");
                    sb.append("                const int cbx = orig.x + cx * ").append(cellXz).append(";\n");
                    sb.append("                const int cbz = orig.z + cz * ").append(cellXz).append(";\n");
                    final String call = acceptsSpill
                        ? fnName + "(cbx, sec_min_y, cbz, gl_lut_spill)"
                        : fnName + "(cbx, sec_min_y, cbz)";
                    sb.append("                coarse_vals[").append(chOffsets[c]).append(" + pt] = ");
                    sb.append(isQ32 ? "q32_to_f32(" + call + ")" : "(float)(" + call + ")").append(";\n");
                } else {
                    sb.append("                const int tmp = pt / ").append(gXz).append(";\n");
                    sb.append("                const int cz = tmp % ").append(gXz).append(";\n");
                    sb.append("                const int cy = tmp / ").append(gXz).append(";\n");
                    sb.append("                const int cbx = orig.x + cx * ").append(cellXz).append(";\n");
                    sb.append("                const int cby = sec_min_y + cy * ").append(cellY).append(";\n");
                    sb.append("                const int cbz = orig.z + cz * ").append(cellXz).append(";\n");
                    final String call = acceptsSpill
                        ? fnName + "(cbx, cby, cbz, gl_lut_spill)"
                        : fnName + "(cbx, cby, cbz)";
                    sb.append("                coarse_vals[").append(chOffsets[c]).append(" + pt] = ");
                    sb.append(isQ32 ? "q32_to_f32(" + call + ")" : "(float)(" + call + ")").append(";\n");
                }
                sb.append("            }\n");
                sb.append("        }\n");
            }
            sb.append("    }\n");
            sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("    const int cx0 = lx / ").append(cellXz).append(";\n");
            sb.append("    const int cz0 = lz / ").append(cellXz).append(";\n");
            sb.append("    const float tx = (float)(lx - cx0 * ").append(cellXz).append(") * ").append(1.0f / cellXz).append("f;\n");
            sb.append("    const float tz = (float)(lz - cz0 * ").append(cellXz).append(") * ").append(1.0f / cellXz).append("f;\n");
            for (int c = 0; c < nCh; c++) {
                if (chIs2D[c]) {
                    sb.append("    const int b2d_").append(c).append(" = ").append(chOffsets[c]).append(" + cz0 * ").append(gXz).append(" + cx0;\n");
                    sb.append("    const float interp_").append(c).append(" = ");
                    sb.append("(coarse_vals[b2d_").append(c).append("] + tx * (coarse_vals[b2d_").append(c).append(" + 1] - coarse_vals[b2d_").append(c).append("])) + tz * (");
                    sb.append("(coarse_vals[b2d_").append(c).append(" + ").append(gXz).append("] + tx * (coarse_vals[b2d_").append(c).append(" + ").append(gXz + 1).append("] - coarse_vals[b2d_").append(c).append(" + ").append(gXz).append("])) - ");
                    sb.append("(coarse_vals[b2d_").append(c).append("] + tx * (coarse_vals[b2d_").append(c).append(" + 1] - coarse_vals[b2d_").append(c).append("])));\n");
                }
            }
        }
        sb.append("    const int sec_voxel_base = sec_gid * 4096;\n");
        sb.append("    const int2 bmeta = batch_beard_meta[batch_idx];\n");
        sb.append("    const int beard_off = bmeta.x;\n");
        sb.append("    const int beard_cnt = bmeta.y;\n");
        sb.append("    int sec_has_beard = 0;\n");
        sb.append("    if (beard_cnt > 0) {\n");
        sb.append("        for (int bi = 0; bi < beard_cnt; bi++) {\n");
        sb.append("            const int8 it = batch_beard_items[beard_off + bi];\n");
        sb.append("            const int imin_y = (it.s7 == 5) ? (it.s1 - 12) : (min(it.s1, it.s6) - 12);\n");
        sb.append("            const int imax_y = (it.s7 == 5) ? (it.s1 + 12) : (max(it.s4, it.s6) + 12);\n");
        sb.append("            if (sec_min_y + 15 >= imin_y && sec_min_y <= imax_y) { sec_has_beard = 1; break; }\n");
        sb.append("        }\n");
        sb.append("    }\n");
        final boolean hoistedCellY = hasCoarse && (16 % cellY == 0);
        if (hoistedCellY) {
            final int cellsY = 16 / cellY;
            final float invCellY = 1.0f / (float) cellY;
            sb.append("    for (int cy0 = 0; cy0 < ").append(cellsY).append("; cy0++) {\n");
            sb.append("        const int cell_base = (cy0 * ").append(gXz).append(" + cz0) * ").append(gXz).append(" + cx0;\n");
            for (int c = 0; c < nCh; c++) {
                if (!chIs2D[c]) {
                    sb.append("        const int cb_").append(c).append(" = ").append(chOffsets[c]).append(" + cell_base;\n");
                    sb.append("        const float bot_").append(c).append(" = ");
                    sb.append("(coarse_vals[cb_").append(c).append("] + tx * (coarse_vals[cb_").append(c).append(" + 1] - coarse_vals[cb_").append(c).append("])) + tz * (");
                    sb.append("(coarse_vals[cb_").append(c).append(" + ").append(gXz).append("] + tx * (coarse_vals[cb_").append(c).append(" + ").append(gXz + 1).append("] - coarse_vals[cb_").append(c).append(" + ").append(gXz).append("])) - ");
                    sb.append("(coarse_vals[cb_").append(c).append("] + tx * (coarse_vals[cb_").append(c).append(" + 1] - coarse_vals[cb_").append(c).append("])));\n");
                    sb.append("        const float top_").append(c).append(" = ");
                    sb.append("(coarse_vals[cb_").append(c).append(" + ").append(pts2d).append("] + tx * (coarse_vals[cb_").append(c).append(" + ").append(pts2d + 1).append("] - coarse_vals[cb_").append(c).append(" + ").append(pts2d).append("])) + tz * (");
                    sb.append("(coarse_vals[cb_").append(c).append(" + ").append(pts2d + gXz).append("] + tx * (coarse_vals[cb_").append(c).append(" + ").append(pts2d + gXz + 1).append("] - coarse_vals[cb_").append(c).append(" + ").append(pts2d + gXz).append("])) - ");
                    sb.append("(coarse_vals[cb_").append(c).append(" + ").append(pts2d).append("] + tx * (coarse_vals[cb_").append(c).append(" + ").append(pts2d + 1).append("] - coarse_vals[cb_").append(c).append(" + ").append(pts2d).append("])));\n");
                    sb.append("        const float step_").append(c).append(" = (top_").append(c).append(" - bot_").append(c).append(") * ").append(invCellY).append("f;\n");
                }
            }
            sb.append("        for (int sub_y = 0; sub_y < ").append(cellY).append("; sub_y++) {\n");
            sb.append("            const int ly = cy0 * ").append(cellY).append(" + sub_y;\n");
            sb.append("            const int by = sec_min_y + ly;\n");
            for (int c = 0; c < nCh; c++) {
                if (!chIs2D[c]) {
                    sb.append("            const float interp_").append(c).append(" = bot_").append(c).append(" + step_").append(c).append(" * (float)sub_y;\n");
                }
            }
        } else {
            sb.append("    for (int ly = 0; ly < 16; ly++) {\n");
            sb.append("        const int by = sec_min_y + ly;\n");
            sb.append("        ");
            if (hasCoarse) {
                sb.append("const int cy0 = ly / ").append(cellY).append(";\n");
                sb.append("        const float ty = (float)(ly - cy0 * ").append(cellY).append(") * ").append(1.0f / cellY).append("f;\n");
                sb.append("        const int cell_base = (cy0 * ").append(gXz).append(" + cz0) * ").append(gXz).append(" + cx0;\n");
                for (int c = 0; c < nCh; c++) {
                    if (!chIs2D[c]) {
                        sb.append("        float interp_").append(c).append(";\n");
                        sb.append("        {\n");
                        sb.append("            const int b000 = ").append(chOffsets[c]).append(" + cell_base;\n");
                        sb.append("            const int b100 = b000 + 1;\n");
                        sb.append("            const int b001 = b000 + ").append(gXz).append(";\n");
                        sb.append("            const int b101 = b001 + 1;\n");
                        sb.append("            const int b010 = b000 + ").append(pts2d).append(";\n");
                        sb.append("            const int b110 = b010 + 1;\n");
                        sb.append("            const int b011 = b010 + ").append(gXz).append(";\n");
                        sb.append("            const int b111 = b011 + 1;\n");
                        sb.append("            const float y00 = coarse_vals[b000] + ty * (coarse_vals[b010] - coarse_vals[b000]);\n");
                        sb.append("            const float y10 = coarse_vals[b100] + ty * (coarse_vals[b110] - coarse_vals[b100]);\n");
                        sb.append("            const float y01 = coarse_vals[b001] + ty * (coarse_vals[b011] - coarse_vals[b001]);\n");
                        sb.append("            const float y11 = coarse_vals[b101] + ty * (coarse_vals[b111] - coarse_vals[b101]);\n");
                        sb.append("            const float x0 = y00 + tx * (y10 - y00);\n");
                        sb.append("            const float x1 = y01 + tx * (y11 - y01);\n");
                        sb.append("            interp_").append(c).append(" = x0 + tz * (x1 - x0);\n");
                        sb.append("        }\n");
                    }
                }
            }
        }
        sb.append("        float d = ").append(combinerCallExpr).append(";\n");
        sb.append("        if (sec_has_beard != 0) {\n");
        sb.append("            for (int bi = 0; bi < beard_cnt; bi++) {\n");
        sb.append("                const int8 it = batch_beard_items[beard_off + bi];\n");
        sb.append("                const int mode = it.s7;\n");
        sb.append("                if (mode == 5) {\n");
        sb.append("                    const int jdx = bx - it.s0;\n");
        sb.append("                    const int jdy = by - it.s1;\n");
        sb.append("                    const int jdz = bz - it.s2;\n");
        sb.append("                    d += gl_beard_contrib(jdx, jdy, jdz, jdy) * 0.4f;\n");
        sb.append("                } else {\n");
        sb.append("                    const int bdx = max(0, max(it.s0 - bx, bx - it.s3));\n");
        sb.append("                    const int bdz = max(0, max(it.s2 - bz, bz - it.s5));\n");
        sb.append("                    const int ground_y = it.s6;\n");
        sb.append("                    const int dy_g = by - ground_y;\n");
        sb.append("                    if (mode == 1) {\n");
        sb.append("                        d += gl_bury_contrib((float)bdx, (float)dy_g * 0.5f, (float)bdz);\n");
        sb.append("                    } else if (mode == 2) {\n");
        sb.append("                        d += gl_beard_contrib(bdx, dy_g, bdz, dy_g) * 0.8f;\n");
        sb.append("                    } else if (mode == 3) {\n");
        sb.append("                        const int bdy = max(0, max(ground_y - by, by - it.s4));\n");
        sb.append("                        d += gl_beard_contrib(bdx, bdy, bdz, dy_g) * 0.8f;\n");
        sb.append("                    } else if (mode == 4) {\n");
        sb.append("                        const int bdy = max(0, max(it.s1 - by, by - it.s4));\n");
        sb.append("                        d += gl_bury_contrib((float)bdx * 0.5f, (float)bdy * 0.5f, (float)bdz * 0.5f) * 0.8f;\n");
        sb.append("                    }\n");
        sb.append("                }\n");
        sb.append("            }\n");
        sb.append("        }\n");
        sb.append("        uchar code = 0;\n");
        sb.append("        if (d > 0.0f) {\n");
        sb.append("            code = 1;\n");
        sb.append("        } else if (by < deep_fluid_y) {\n");
        sb.append("            code = 3;\n");
        sb.append("        } else if (use_aquifer != 0) {\n");
        sb.append("            const float nd = -d;\n");
        sb.append("            int qd = (nd < 1.0f) ? (int)(nd * 64.0f + 0.5f) : (64 + (int)((nd - 1.0f) * 8.0f + 0.5f));\n");
        sb.append("            if (qd < 0) qd = 0;\n");
        sb.append("            if (qd > 127) qd = 127;\n");
        sb.append("            code = (uchar)(128 + qd);\n");
        sb.append("        } else if (by < sea_level) {\n");
        sb.append("            code = ").append(defaultFluidIsAir ? "0" : "2").append(";\n");
        sb.append("        }\n");
        sb.append("        out_voxels[sec_voxel_base + ((ly << 8) | (lz << 4) | lx)] = code;\n");
        if (hoistedCellY) {
            sb.append("        }\n");
        }
        sb.append("    }\n");
        sb.append("}\n");
    }

    private static boolean isCoarseChannel2D(final String source, final String fnName) {
        final String needle = fnName + "(";
        int searchFrom = 0;
        while (true) {
            final int idx = source.indexOf(needle, searchFrom);
            if (idx < 0) {
                return false;
            }
            searchFrom = idx + needle.length();
            if (idx > 0) {
                final char prev = source.charAt(idx - 1);
                if (Character.isJavaIdentifierPart(prev)) {
                    continue;
                }
            }
            final int closeParen = source.indexOf(')', searchFrom);
            if (closeParen < 0) {
                return false;
            }
            int openBrace = closeParen + 1;
            while (openBrace < source.length() && Character.isWhitespace(source.charAt(openBrace))) {
                openBrace++;
            }
            if (openBrace >= source.length() || source.charAt(openBrace) != '{') {
                continue;
            }
            final String[] params = source.substring(searchFrom, closeParen).split(",");
            if (params.length < 3) {
                return false;
            }
            final String[] yTokens = params[1].trim().split("\\s+");
            final String yParam = yTokens[yTokens.length - 1];
            if (yParam.isEmpty()) {
                return false;
            }
            int depth = 1;
            int pos = openBrace + 1;
            while (pos < source.length() && depth > 0) {
                final char ch = source.charAt(pos++);
                if (ch == '{') {
                    depth++;
                } else if (ch == '}') {
                    depth--;
                }
            }
            if (depth != 0) {
                return false;
            }
            final String body = source.substring(openBrace + 1, pos - 1);
            return !java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(yParam) + "\\b").matcher(body).find();
        }
    }

    private static void emitSurfaceApplyKernel(
        final StringBuilder sb,
        final CompilationContext ctx,
        final List<String> auxCalls,
        final PositionalRngSpec noiseRng
    ) {
        sb.append("__kernel void ").append(SURFACE_KERNEL_NAME).append("(\n");
        sb.append("    __global uchar* restrict out_voxels,\n");
        sb.append("    __global ushort* restrict out_meta,\n");
        sb.append("    __global uchar* restrict out_chunk_flags,\n");
        sb.append("    __global const int4* restrict batch_origins,\n");
        sb.append("    __global const uchar* restrict batch_biomes_halo,\n");
        sb.append("    __global const float4* restrict batch_prelim_corners,\n");
        sb.append("    const int batch_count,\n");
        sb.append("    const int section_count,\n");
        sb.append("    const int min_block_y,\n");
        sb.append("    const long biome_zoom_seed,\n");
        sb.append("    const int do_pack,\n");
        sb.append("    __global const int* restrict gl_lut_spill,\n");
        sb.append("    __global ushort* restrict out_heightmaps)\n");
        sb.append("{\n");
        sb.append("    const int wg_id = (int)get_group_id(0);\n");
        sb.append("    const int batch_idx = wg_id >> 2;\n");
        sb.append("    const int strip = wg_id & 3;\n");
        sb.append("    const int tid = (int)get_local_id(0);\n");
        sb.append("    if (batch_idx >= batch_count) {\n");
        sb.append("        return;\n");
        sb.append("    }\n");
        sb.append("    const int4 orig = batch_origins[batch_idx];\n");
        sb.append("    const int lx = tid & 15;\n");
        sb.append("    const int local_lz = tid >> 4;\n");
        sb.append("    const int lz = (strip << 2) + local_lz;\n");
        sb.append("    const int col_idx = (lz << 4) | lx;\n");
        sb.append("    const int bx = orig.x + lx;\n");
        sb.append("    const int bz = orig.z + lz;\n");
        sb.append("    const int chunk_base_sec = batch_idx * section_count;\n");
        sb.append("    const int q_size_y = section_count * 4;\n");
        sb.append("    const int halo_per_chunk = 36 * q_size_y;\n");
        sb.append("    __global const uchar* chunk_biomes = batch_biomes_halo + batch_idx * halo_per_chunk;\n");
        sb.append("    const int min_qx = orig.x >> 2;\n");
        sb.append("    const int min_qy = min_block_y >> 2;\n");
        sb.append("    const int min_qz = orig.z >> 2;\n\n");

        sb.append("    __local int col_world_surface[96];\n");
        sb.append("    __local int chunk_special_flag;\n");
        if (ctx.hasOreVeinRules) {
            sb.append("    __local int ore_has_vein;\n");
            sb.append("    __local float ore_toggle[160];\n");
            sb.append("    __local float ore_vein_a[160];\n");
            sb.append("    __local float ore_vein_b[160];\n");
        }
        final boolean canGpuPack4Bit = ctx.blockPalette.size() <= 64;
        long surfOpaqueMask = 0L;
        long oceanOpaqueMask = 0L;
        if (canGpuPack4Bit) {
            final var surfPred = net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
            final var oceanPred = net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
            for (int i = 0; i < ctx.blockPalette.size(); i++) {
                final BlockState st = ctx.blockPalette.get(i);
                if (surfPred.test(st)) {
                    surfOpaqueMask |= (1L << i);
                }
                if (oceanPred.test(st)) {
                    oceanOpaqueMask |= (1L << i);
                }
            }
        }
        sb.append("    if (tid == 0) {\n");
        sb.append("        chunk_special_flag = 0;\n");
        if (ctx.hasOreVeinRules) {
            sb.append("        ore_has_vein = 0;\n");
        }
        sb.append("    }\n");
        sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
        sb.append("    const int max_block_y = min_block_y + section_count * 16 - 1;\n");
        sb.append("    int world_surf_y = min_block_y;\n");
        sb.append("    for (int y = max_block_y; y >= min_block_y; y--) {\n");
        sb.append("        const int s_idx = (y - min_block_y) >> 4;\n");
        sb.append("        if (out_voxels[(chunk_base_sec + s_idx) * 4096 + (((y & 15) << 8) | col_idx)] != 0) {\n");
        sb.append("            world_surf_y = y + 1;\n");
        sb.append("            break;\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    col_world_surface[((local_lz + 1) << 4) | lx] = world_surf_y;\n");
        sb.append("    if (tid < 32) {\n");
        sb.append("        const int hx = tid & 15;\n");
        sb.append("        const int is_hi = tid >> 4;\n");
        sb.append("        const int hz = (is_hi == 0) ? max((strip << 2) - 1, 0) : min((strip << 2) + 4, 15);\n");
        sb.append("        int h_surf = min_block_y;\n");
        sb.append("        for (int y = max_block_y; y >= min_block_y; y--) {\n");
        sb.append("            const int s_idx = (y - min_block_y) >> 4;\n");
        sb.append("            if (out_voxels[(chunk_base_sec + s_idx) * 4096 + (((y & 15) << 8) | (hz << 4) | hx)] != 0) {\n");
        sb.append("                h_surf = y + 1;\n");
        sb.append("                break;\n");
        sb.append("            }\n");
        sb.append("        }\n");
        sb.append("        col_world_surface[(is_hi == 0 ? 0 : 80) + hx] = h_surf;\n");
        sb.append("    }\n");
        if (ctx.hasOreVeinRules) {
            sb.append("    for (int oidx = tid; oidx < 160; oidx += 64) {\n");
            sb.append("        const int ocx = oidx % 5;\n");
            sb.append("        const int local_cz = (oidx / 5) & 1;\n");
            sb.append("        const int ocz = strip + local_cz;\n");
            sb.append("        const int ocy = oidx / 10;\n");
            sb.append("        const int bx = orig.x + (ocx << 2);\n");
            sb.append("        const int by = -64 + (ocy << 3);\n");
            sb.append("        const int bz = orig.z + (ocz << 2);\n");
            sb.append("        const float ov = ").append(auxCalls.get(ctx.oreVeininessAuxIdx)).append(";\n");
            sb.append("        ore_toggle[oidx] = ov;\n");
            sb.append("        if ((by >= 0 && by <= 56 && ov >= 0.38f) || (by >= -64 && by <= 0 && ov <= -0.38f)) {\n");
            sb.append("            atomic_or(&ore_has_vein, 1);\n");
            sb.append("        }\n");
            sb.append("    }\n");
        }
        sb.append("    const int surf_biome = gl_biome_manager_get(bx, world_surf_y, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y);\n");
        if (ctx.badlandsSurfaceAuxIdx >= 0) {
            sb.append("    if (surf_biome == GL_BIOME_ERODED_BADLANDS) {\n");
            sb.append("        const int by = 0;\n");
            sb.append("        const float bs = fabs(").append(auxCalls.get(ctx.badlandsSurfaceAuxIdx)).append(" * 8.25f);\n");
            sb.append("        const float bp = ").append(auxCalls.get(ctx.badlandsPillarAuxIdx)).append(" * 15.0f;\n");
            sb.append("        const float pbuf = fmin(bs, bp);\n");
            sb.append("        if (pbuf > 0.0f) {\n");
            sb.append("            const float pfloor = fabs(").append(auxCalls.get(ctx.badlandsPillarRoofAuxIdx)).append(" * 1.5f);\n");
            sb.append("            const float ext_top = 64.0f + fmin(pbuf * pbuf * 2.5f, ceil(pfloor * 50.0f) + 24.0f);\n");
            sb.append("            const int ext_start_y = min((int)floor(ext_top), max_block_y);\n");
            sb.append("            if (world_surf_y <= ext_start_y) {\n");
            sb.append("                int hit_water = 0;\n");
            sb.append("                for (int ey = ext_start_y; ey >= min_block_y; ey--) {\n");
            sb.append("                    const uchar ec = out_voxels[(chunk_base_sec + ((ey - min_block_y) >> 4)) * 4096 + (((ey & 15) << 8) | (lz << 4) | lx)];\n");
            sb.append("                    if (ec == 1) break;\n");
            sb.append("                    if (ec == 2) { hit_water = 1; break; }\n");
            sb.append("                }\n");
            sb.append("                if (hit_water == 0) {\n");
            sb.append("                    for (int ey = ext_start_y; ey >= min_block_y; ey--) {\n");
            sb.append("                        const int ev_idx = (chunk_base_sec + ((ey - min_block_y) >> 4)) * 4096 + (((ey & 15) << 8) | (lz << 4) | lx);\n");
            sb.append("                        if (out_voxels[ev_idx] != 0) break;\n");
            sb.append("                        out_voxels[ev_idx] = 1;\n");
            sb.append("                    }\n");
            sb.append("                    if (ext_start_y + 1 > world_surf_y) {\n");
            sb.append("                        world_surf_y = ext_start_y + 1;\n");
            sb.append("                        col_world_surface[((local_lz + 1) << 4) | lx] = world_surf_y;\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("    }\n");
            if (ctx.icebergSurfaceAuxIdx < 0) {
                sb.append("    if (surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) {\n");
                sb.append("        atomic_or(&chunk_special_flag, 1);\n");
                sb.append("    }\n");
            }
        } else {
            sb.append("    if (surf_biome == GL_BIOME_ERODED_BADLANDS || surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) {\n");
            sb.append("        atomic_or(&chunk_special_flag, 1);\n");
            sb.append("    }\n");
        }
        sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
        if (ctx.hasOreVeinRules) {
            sb.append("    if (chunk_special_flag == 0 && ore_has_vein != 0) {\n");
            sb.append("        for (int oidx = tid; oidx < 160; oidx += 64) {\n");
            sb.append("            const int ocx = oidx % 5;\n");
            sb.append("            const int local_cz = (oidx / 5) & 1;\n");
            sb.append("            const int ocz = strip + local_cz;\n");
            sb.append("            const int ocy = oidx / 10;\n");
            sb.append("            const int bx = orig.x + (ocx << 2);\n");
            sb.append("            const int by = -64 + (ocy << 3);\n");
            sb.append("            const int bz = orig.z + (ocz << 2);\n");
            sb.append("            ore_vein_a[oidx] = ").append(auxCalls.get(ctx.oreVeinAAuxIdx)).append(";\n");
            sb.append("            ore_vein_b[oidx] = ").append(auxCalls.get(ctx.oreVeinBAuxIdx)).append(";\n");
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("    }\n");
        }
        sb.append("\n");

        // Exact Vanilla MaterialSystem#buildSurface column walk
        sb.append("    if (chunk_special_flag == 0) {\n");
        sb.append("        const int grad_x = col_world_surface[((local_lz + 1) << 4) | min(lx + 1, 15)] - col_world_surface[((local_lz + 1) << 4) | max(lx - 1, 0)];\n");
        sb.append("        const int grad_z = col_world_surface[((local_lz + 2) << 4) | lx] - col_world_surface[(local_lz << 4) | lx];\n");
        sb.append("        const int by = 0;\n");
        sb.append("        const float surf_noise_val = ").append(auxCalls.get(ctx.surfaceNoiseAuxIdx)).append(";\n");
        if (noiseRng.isLegacy()) {
            sb.append("        ulong ns = gl_legacy_init(bx, 0, bz, ").append(toUnsignedHex(noiseRng.seedLo())).append(");\n");
            sb.append("        const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_legacy_next_double_f32(&ns) * 0.25f);\n");
        } else {
            sb.append("        ulong ns0 = gl_mth_get_seed(bx, 0, bz) ^ ").append(toUnsignedHex(noiseRng.seedLo())).append(";\n");
            sb.append("        ulong ns1 = ").append(toUnsignedHex(noiseRng.seedHi())).append(";\n");
            sb.append("        const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_xoroshiro_next_double_f32(&ns0, &ns1) * 0.25f);\n");
        }
        if (ctx.usesSurfaceSecondary) {
            sb.append("        const float surface_secondary = ").append(auxCalls.get(ctx.surfaceSecondaryAuxIdx)).append(";\n");
        } else {
            sb.append("        const float surface_secondary = 0.0f;\n");
        }
        if (ctx.usesClayBands) {
            sb.append("        const float clay_offset = ").append(auxCalls.get(ctx.clayBandsOffsetAuxIdx)).append(";\n");
        } else {
            sb.append("        const float clay_offset = 0.0f;\n");
        }
        if (ctx.usesPrelimSurface) {
            sb.append("        const float4 pc = batch_prelim_corners[batch_idx];\n");
            sb.append("        const float pfx = (float)lx * 0.0625f;\n");
            sb.append("        const float pfz = (float)lz * 0.0625f;\n");
            sb.append("        const float px0 = pc.x + pfx * (pc.y - pc.x);\n");
            sb.append("        const float px1 = pc.z + pfx * (pc.w - pc.z);\n");
            sb.append("        const float prelim_val = px0 + pfz * (px1 - px0);\n");
            sb.append("        const int min_surface_level = (int)floor(prelim_val) + surface_depth - 8;\n");
        } else {
            sb.append("        const int min_surface_level = min_block_y;\n");
        }
        if (!ctx.noise2dToAuxIdx.isEmpty()) {
            if (ctx.noise2dToAuxIdx.size() <= 8) {
                sb.append("        uint n2d_mask = 0u;\n");
                sb.append("        float n2d_cache[").append(ctx.noise2dToAuxIdx.size()).append("];\n");
            } else {
                sb.append("        short n2d_tag[8] = {-1, -1, -1, -1, -1, -1, -1, -1};\n");
                sb.append("        float n2d_val[8];\n");
            }
        }
        sb.append("        int stone_above = 0;\n");
        sb.append("        int water_height = -2147483648;\n");
        sb.append("        int next_ceiling_y = 2147483647;\n");
        sb.append("        const int start_y = min(world_surf_y, max_block_y);\n");
        sb.append("        for (int y = start_y; y >= min_block_y; y--) {\n");
        sb.append("            const int s_idx = (y - min_block_y) >> 4;\n");
        sb.append("            const int ly = y & 15;\n");
        sb.append("            const int v_idx = (chunk_base_sec + s_idx) * 4096 + ((ly << 8) | (lz << 4) | lx);\n");
        sb.append("            const uchar old_code = out_voxels[v_idx];\n");
        final String airCond = ctx.defaultFluidIsAir ? "(old_code == 0 || old_code == 2)" : "(old_code == 0)";
        final String fluidCond = ctx.defaultFluidIsFluid ? "(old_code == 2 || old_code == 3)" : "(old_code == 3)";
        final String ceilCond = (ctx.defaultFluidIsAir || ctx.defaultFluidIsFluid) ? "(nc == 0 || nc == 2 || nc == 3)" : "(nc == 0 || nc == 3)";
        sb.append("            if ").append(airCond).append(" {\n");
        sb.append("                stone_above = 0;\n");
        sb.append("                water_height = -2147483648;\n");
        sb.append("            } else if ").append(fluidCond).append(" {\n");
        sb.append("                if (water_height == -2147483648) {\n");
        sb.append("                    water_height = y + 1;\n");
        sb.append("                }\n");
        sb.append("            } else {\n");
        sb.append("                if (next_ceiling_y >= y) {\n");
        sb.append("                    next_ceiling_y = min_block_y;\n");
        sb.append("                    for (int look_y = y - 1; look_y >= min_block_y; look_y--) {\n");
        sb.append("                        const int ls = (look_y - min_block_y) >> 4;\n");
        sb.append("                        const uchar nc = out_voxels[(chunk_base_sec + ls) * 4096 + (((look_y & 15) << 8) | (lz << 4) | lx)];\n");
        sb.append("                        if ").append(ceilCond).append(" {\n");
        sb.append("                            next_ceiling_y = look_y + 1;\n");
        sb.append("                            break;\n");
        sb.append("                        }\n");
        sb.append("                    }\n");
        sb.append("                }\n");
        sb.append("                stone_above++;\n");
        sb.append("                const int stone_below = y - next_ceiling_y + 1;\n");
        sb.append("                const int mat = gl_eval_material_rule(\n");
        sb.append("                    bx, y, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y,\n");
        sb.append("                    surface_depth, surface_secondary, min_surface_level,\n");
        sb.append("                    grad_x, grad_z, stone_above, stone_below, water_height, clay_offset,\n");
        if (ctx.hasOreVeinRules) {
            sb.append("                    lx, lz, ore_has_vein, ore_toggle, ore_vein_a, ore_vein_b,\n");
        }
        if (!ctx.noise2dToAuxIdx.isEmpty()) {
            if (ctx.noise2dToAuxIdx.size() <= 8) {
                sb.append("                    &n2d_mask, n2d_cache,\n");
            } else {
                sb.append("                    n2d_tag, n2d_val,\n");
            }
        }
        sb.append("                    gl_lut_spill);\n");
        sb.append("                if (mat >= 0) {\n");
        sb.append("                    out_voxels[v_idx] = (uchar)mat;\n");
        sb.append("                }\n");
        sb.append("            }\n");
        sb.append("        }\n");
        if (ctx.icebergSurfaceAuxIdx >= 0) {
            sb.append("        if (surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) {\n");
            sb.append("            const float ice_surf = fabs(").append(auxCalls.get(ctx.icebergSurfaceAuxIdx)).append(" * 8.25f);\n");
            sb.append("            const float ice_pil = ").append(auxCalls.get(ctx.icebergPillarAuxIdx)).append(" * 15.0f;\n");
            sb.append("            const float iceberg = fmin(ice_surf, ice_pil);\n");
            sb.append("            if (iceberg > 1.8f) {\n");
            sb.append("                const float ice_roof = fabs(").append(auxCalls.get(ctx.icebergPillarRoofAuxIdx)).append(" * 1.5f);\n");
            sb.append("                float top = fmin(iceberg * iceberg * 1.2f, ceil(ice_roof * 40.0f) + 14.0f);\n");
            sb.append("                if (surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN || gl_frozen_ocean_should_melt(bx, bz)) {\n");
            sb.append("                    top -= 2.0f;\n");
            sb.append("                }\n");
            sb.append("                if (top > 2.0f) {\n");
            sb.append("                    const int ext_bot = (int)((float)").append(ctx.seaLevel).append(" - top - 7.0f);\n");
            sb.append("                    const int ext_top = (int)(top + (float)").append(ctx.seaLevel).append(");\n");
            final String fsNextDouble;
            if (noiseRng.isLegacy()) {
                sb.append("                    ulong fs = gl_legacy_init(bx, 0, bz, ").append(toUnsignedHex(noiseRng.seedLo())).append(");\n");
                sb.append("                    const int max_snow = 2 + gl_legacy_next_int(&fs, 4);\n");
                sb.append("                    const int min_snow_y = ").append(ctx.seaLevel + 18).append(" + gl_legacy_next_int(&fs, 10);\n");
                fsNextDouble = "gl_legacy_next_double_f32(&fs)";
            } else {
                sb.append("                    ulong fs0 = gl_mth_get_seed(bx, 0, bz) ^ ").append(toUnsignedHex(noiseRng.seedLo())).append(";\n");
                sb.append("                    ulong fs1 = ").append(toUnsignedHex(noiseRng.seedHi())).append(";\n");
                sb.append("                    const int max_snow = 2 + gl_xoroshiro_next_int(&fs0, &fs1, 4u);\n");
                sb.append("                    const int min_snow_y = ").append(ctx.seaLevel + 18).append(" + gl_xoroshiro_next_int(&fs0, &fs1, 10u);\n");
                fsNextDouble = "gl_xoroshiro_next_double_f32(&fs0, &fs1)";
            }
            sb.append("                    int snow_d = 0;\n");
            sb.append("                    const int fy_start = min(max(world_surf_y, ext_top + 1), max_block_y);\n");
            sb.append("                    const int fy_end = max(min_surface_level, min_block_y);\n");
            sb.append("                    for (int fy = fy_start; fy >= fy_end; fy--) {\n");
            sb.append("                        const int fv_idx = (chunk_base_sec + ((fy - min_block_y) >> 4)) * 4096 + (((fy & 15) << 8) | (lz << 4) | lx);\n");
            sb.append("                        const uchar fc = out_voxels[fv_idx];\n");
            sb.append("                        int place_ice = 0;\n");
            sb.append("                        if (fc == 0 && fy < ext_top && ").append(fsNextDouble).append(" > 0.01f) {\n");
            sb.append("                            place_ice = 1;\n");
            sb.append("                        } else if (fc == 2 && fy > ext_bot && fy < ").append(ctx.seaLevel).append(" && ").append(fsNextDouble).append(" > 0.15f) {\n");
            sb.append("                            place_ice = 1;\n");
            sb.append("                        }\n");
            sb.append("                        if (place_ice != 0) {\n");
            sb.append("                            if (snow_d <= max_snow && fy > min_snow_y) {\n");
            sb.append("                                out_voxels[fv_idx] = (uchar)").append(ctx.snowBlockId).append(";\n");
            sb.append("                                snow_d++;\n");
            sb.append("                            } else {\n");
            sb.append("                                out_voxels[fv_idx] = (uchar)").append(ctx.packedIceId).append(";\n");
            sb.append("                            }\n");
            sb.append("                        }\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("        }\n");
        }
        sb.append("    }\n\n");

        // Fast top-down heightmap scan when Pass 2 is the final voxel-mutating pass (packing runs in Pass 5 across batchCount * sectionCount WGs)
        if (canGpuPack4Bit) {
            sb.append("    if (do_pack != 0) {\n");
            sb.append("        int col_hm_surf = 0;\n");
            sb.append("        int col_hm_ocean = 0;\n");
            sb.append("        for (int ry = section_count * 16 - 1; ry >= 0; ry--) {\n");
            sb.append("            const uint c = (uint)out_voxels[(chunk_base_sec + (ry >> 4)) * 4096 + (((ry & 15) << 8) | col_idx)];\n");
            sb.append("            if (c != 0u) {\n");
            sb.append("                const ulong c_bit = (1UL << c);\n");
            sb.append("                if (col_hm_surf == 0 && (").append(toUnsignedHex(surfOpaqueMask)).append(" & c_bit) != 0UL) {\n");
            sb.append("                    col_hm_surf = ry + 1;\n");
            sb.append("                }\n");
            sb.append("                if ((").append(toUnsignedHex(oceanOpaqueMask)).append(" & c_bit) != 0UL) {\n");
            sb.append("                    col_hm_ocean = ry + 1;\n");
            sb.append("                    if (col_hm_surf == 0) col_hm_surf = ry + 1;\n");
            sb.append("                    break;\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("        out_heightmaps[batch_idx * 512 + col_idx] = (ushort)col_hm_surf;\n");
            sb.append("        out_heightmaps[batch_idx * 512 + 256 + col_idx] = (ushort)col_hm_ocean;\n");
            sb.append("    }\n");
        }
        sb.append("    if (tid == 0 && chunk_special_flag != 0) {\n");
        sb.append("        out_chunk_flags[batch_idx] = (uchar)1;\n");
        sb.append("    }\n");
        sb.append("}\n");
    }

    private static void emitCpuSurfaceApplyFunction(
        final StringBuilder sb,
        final CompilationContext ctx,
        final List<String> auxCalls,
        final List<String> auxVec8Calls,
        final PositionalRngSpec noiseRng,
        final String kernelName
    ) {
        final boolean dyn = ctx.dynamicSeedTables;
        final int noiseRngSlot = dyn ? ctx.allocDynamicRngSlot(noiseRng) : -1;
        final boolean canGpuPack4Bit = ctx.blockPalette.size() <= 64;
        long surfOpaqueMask = 0L;
        long oceanOpaqueMask = 0L;
        if (canGpuPack4Bit) {
            final var surfPred = net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
            final var oceanPred = net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
            for (int i = 0; i < ctx.blockPalette.size(); i++) {
                final BlockState st = ctx.blockPalette.get(i);
                if (surfPred.test(st)) {
                    surfOpaqueMask |= (1L << i);
                }
                if (oceanPred.test(st)) {
                    oceanOpaqueMask |= (1L << i);
                }
            }
        }

        if (ctx.hasOreVeinRules) {
            // Static 5x5x16 = 400 coarse ore-vein coordinate offset tables (eliminating 4-strip duplication on CPU).
            sb.append("static const int32_t gl_ore_dx400[400] = {");
            for (int i = 0; i < 400; i++) {
                if (i > 0) sb.append(',');
                sb.append((i % 5) << 2);
            }
            sb.append("};\n");
            sb.append("static const int32_t gl_ore_dz400[400] = {");
            for (int i = 0; i < 400; i++) {
                if (i > 0) sb.append(',');
                sb.append(((i / 5) % 5) << 2);
            }
            sb.append("};\n");
            sb.append("static const int32_t gl_ore_y400[400] = {");
            for (int i = 0; i < 400; i++) {
                if (i > 0) sb.append(',');
                sb.append(-64 + ((i / 25) << 3));
            }
            sb.append("};\n\n");
        }

        sb.append("GL_EXPORT int32_t ").append(kernelName).append("(\n")
            .append("    uint8_t* GL_RESTRICT out_voxels,\n")
            .append("    uint16_t* GL_RESTRICT out_meta,\n")
            .append("    uint8_t* GL_RESTRICT out_chunk_flag,\n")
            .append("    int32_t origin_bx,\n")
            .append("    int32_t origin_by,\n")
            .append("    int32_t origin_bz,\n")
            .append("    const uint8_t* GL_RESTRICT chunk_biomes,\n")
            .append("    const float* GL_RESTRICT prelim_corners4,\n")
            .append("    int32_t section_count,\n")
            .append("    int32_t min_block_y,\n")
            .append("    int64_t biome_zoom_seed,\n")
            .append("    uint16_t* GL_RESTRICT out_heightmaps");
        if (dyn) {
            sb.append(",\n")
                .append("    const int32_t* GL_RESTRICT gl_perlin_padj_all,\n")
                .append("    const double* GL_RESTRICT gl_perlin_origins,\n")
                .append("    const uint8_t* GL_RESTRICT gl_clay_bands,\n")
                .append("    const uint64_t* GL_RESTRICT gl_rng_seeds,\n")
                .append("    int32_t generate_flat_bedrock");
        }
        sb.append("\n) {\n")
            .append("    (void)origin_by;\n");
        if (dyn) {
            sb.append("    (void)gl_perlin_padj_all; (void)gl_perlin_origins; (void)gl_clay_bands; (void)gl_rng_seeds; (void)generate_flat_bedrock;\n");
        }
        sb.append("    if (out_voxels == NULL || out_meta == NULL || out_chunk_flag == NULL || chunk_biomes == NULL || prelim_corners4 == NULL || section_count <= 0 || section_count > 64) {\n")
            .append("        return -1;\n")
            .append("    }\n")
            .append("    const int q_size_y = section_count * 4;\n")
            .append("    const int min_qx = origin_bx >> 2;\n")
            .append("    const int min_qy = min_block_y >> 2;\n")
            .append("    const int min_qz = origin_bz >> 2;\n")
            .append("    const int max_block_y = min_block_y + section_count * 16 - 1;\n")
            .append("    int top_non_empty_sec = -1;\n")
            .append("    for (int s = section_count - 1; s >= 0; --s) {\n")
            .append("        const uint64_t* GL_RESTRICT w = (const uint64_t*)(out_voxels + ((size_t)s << 12));\n")
            .append("        uint64_t acc = 0ULL;\n")
            .append("        for (int i = 0; i < 512; ++i) { acc |= w[i]; }\n")
            .append("        if (acc != 0ULL) { top_non_empty_sec = s; break; }\n")
            .append("    }\n")
            .append("    const int scan_max_y = top_non_empty_sec >= 0 ? (min_block_y + top_non_empty_sec * 16 + 15) : (min_block_y - 1);\n")
            .append("    int max_written_y = scan_max_y;\n")
            .append("    int col_world_surface[256];\n")
            .append("    int col_surf_biome[256];\n")
            .append("    int chunk_special_flag = 0;\n")
            .append("    for (int lz = 0; lz < 16; ++lz) {\n")
            .append("        const int bz = origin_bz + lz;\n")
            .append("        for (int lx = 0; lx < 16; ++lx) {\n")
            .append("            const int bx = origin_bx + lx;\n")
            .append("            const int col_idx = (lz << 4) | lx;\n")
            .append("            int world_surf_y = min_block_y;\n")
            .append("            for (int y = scan_max_y; y >= min_block_y; --y) {\n")
            .append("                const int s_idx = (y - min_block_y) >> 4;\n")
            .append("                if (out_voxels[s_idx * 4096 + (((y & 15) << 8) | col_idx)] != 0) {\n")
            .append("                    world_surf_y = y + 1;\n")
            .append("                    break;\n")
            .append("                }\n")
            .append("            }\n")
            .append("            const int surf_biome = gl_biome_manager_get(bx, world_surf_y, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y);\n")
            .append("            col_surf_biome[col_idx] = surf_biome;\n");
        if (ctx.badlandsSurfaceAuxIdx >= 0) {
            sb.append("            if (surf_biome == GL_BIOME_ERODED_BADLANDS) {\n")
                .append("                const int by = 0;\n")
                .append("                const float bs = fabs(").append(auxCalls.get(ctx.badlandsSurfaceAuxIdx)).append(" * 8.25f);\n")
                .append("                const float bp = ").append(auxCalls.get(ctx.badlandsPillarAuxIdx)).append(" * 15.0f;\n")
                .append("                const float pbuf = fmin(bs, bp);\n")
                .append("                if (pbuf > 0.0f) {\n")
                .append("                    const float pfloor = fabs(").append(auxCalls.get(ctx.badlandsPillarRoofAuxIdx)).append(" * 1.5f);\n")
                .append("                    const float ext_top = 64.0f + fmin(pbuf * pbuf * 2.5f, ceil(pfloor * 50.0f) + 24.0f);\n")
                .append("                    const int ext_start_y = gl_host_min_i((int)floor(ext_top), max_block_y);\n")
                .append("                    if (world_surf_y <= ext_start_y) {\n")
                .append("                        int hit_water = 0;\n")
                .append("                        for (int ey = ext_start_y; ey >= min_block_y; --ey) {\n")
                .append("                            const uchar ec = out_voxels[((ey - min_block_y) >> 4) * 4096 + (((ey & 15) << 8) | col_idx)];\n")
                .append("                            if (ec == 1) break;\n")
                .append("                            if (ec == 2) { hit_water = 1; break; }\n")
                .append("                        }\n")
                .append("                        if (hit_water == 0) {\n")
                .append("                            for (int ey = ext_start_y; ey >= min_block_y; --ey) {\n")
                .append("                                const int ev_idx = ((ey - min_block_y) >> 4) * 4096 + (((ey & 15) << 8) | col_idx);\n")
                .append("                                if (out_voxels[ev_idx] != 0) break;\n")
                .append("                                out_voxels[ev_idx] = 1;\n")
                .append("                            }\n")
                .append("                            if (ext_start_y + 1 > world_surf_y) world_surf_y = ext_start_y + 1;\n")
                .append("                        }\n")
                .append("                    }\n")
                .append("                }\n")
                .append("            }\n");
            if (ctx.icebergSurfaceAuxIdx < 0) {
                sb.append("            if (surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) { chunk_special_flag = 1; }\n");
            }
        } else {
            sb.append("            if (surf_biome == GL_BIOME_ERODED_BADLANDS || surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) { chunk_special_flag = 1; }\n");
        }
        sb.append("            col_world_surface[col_idx] = world_surf_y;\n")
            .append("            if (world_surf_y > max_written_y) max_written_y = world_surf_y;\n")
            .append("        }\n")
            .append("    }\n")
            .append("    if (chunk_special_flag == 0) {\n");

        // Precompute 256 per-column surface noises in 32 x 8-wide AVX2 batches (with portable scalar fallback).
        final String surfNoiseV8 = vec8ExprOrEmpty(auxVec8Calls, ctx.surfaceNoiseAuxIdx);
        final String surfSecV8 = ctx.usesSurfaceSecondary ? vec8ExprOrEmpty(auxVec8Calls, ctx.surfaceSecondaryAuxIdx) : "";
        final String clayOffV8 = ctx.usesClayBands ? vec8ExprOrEmpty(auxVec8Calls, ctx.clayBandsOffsetAuxIdx) : "";
        sb.append("        GL_ALIGNAS(32) float col_surf_noise[256];\n");
        if (ctx.usesSurfaceSecondary) {
            sb.append("        GL_ALIGNAS(32) float col_surf_sec[256];\n");
        }
        if (ctx.usesClayBands) {
            sb.append("        GL_ALIGNAS(32) float col_clay_off[256];\n");
        }
        final boolean canVec8Cols = !surfNoiseV8.isEmpty()
            && (!ctx.usesSurfaceSecondary || !surfSecV8.isEmpty())
            && (!ctx.usesClayBands || !clayOffV8.isEmpty());
        if (canVec8Cols) {
            sb.append("#if defined(GL_HAS_VEC8)\n")
                .append("        {\n")
                .append("            const __m256i by_v8 = _mm256_setzero_si256();\n")
                .append("            const __m256i lx_lo = _mm256_add_epi32(_mm256_set1_epi32(origin_bx), _mm256_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7));\n")
                .append("            const __m256i lx_hi = _mm256_add_epi32(_mm256_set1_epi32(origin_bx), _mm256_setr_epi32(8, 9, 10, 11, 12, 13, 14, 15));\n")
                .append("            (void)by_v8;\n")
                .append("            for (int lz = 0; lz < 16; ++lz) {\n")
                .append("                const __m256i bz_v8 = _mm256_set1_epi32(origin_bz + lz);\n")
                .append("                const int row = lz << 4;\n")
                .append("                __m256i bx_v8 = lx_lo;\n")
                .append("                _mm256_store_ps(col_surf_noise + row, ").append(surfNoiseV8).append(");\n");
            if (ctx.usesSurfaceSecondary) {
                sb.append("                _mm256_store_ps(col_surf_sec + row, ").append(surfSecV8).append(");\n");
            }
            if (ctx.usesClayBands) {
                sb.append("                _mm256_store_ps(col_clay_off + row, ").append(clayOffV8).append(");\n");
            }
            sb.append("                bx_v8 = lx_hi;\n")
                .append("                _mm256_store_ps(col_surf_noise + row + 8, ").append(surfNoiseV8).append(");\n");
            if (ctx.usesSurfaceSecondary) {
                sb.append("                _mm256_store_ps(col_surf_sec + row + 8, ").append(surfSecV8).append(");\n");
            }
            if (ctx.usesClayBands) {
                sb.append("                _mm256_store_ps(col_clay_off + row + 8, ").append(clayOffV8).append(");\n");
            }
            sb.append("            }\n")
                .append("        }\n")
                .append("#else\n");
        }
        sb.append("        for (int lz = 0; lz < 16; ++lz) {\n")
            .append("            const int bz = origin_bz + lz;\n")
            .append("            const int by = 0; (void)by;\n")
            .append("            for (int lx = 0; lx < 16; ++lx) {\n")
            .append("                const int bx = origin_bx + lx;\n")
            .append("                const int ci = (lz << 4) | lx;\n")
            .append("                col_surf_noise[ci] = ").append(auxCalls.get(ctx.surfaceNoiseAuxIdx)).append(";\n");
        if (ctx.usesSurfaceSecondary) {
            sb.append("                col_surf_sec[ci] = ").append(auxCalls.get(ctx.surfaceSecondaryAuxIdx)).append(";\n");
        }
        if (ctx.usesClayBands) {
            sb.append("                col_clay_off[ci] = ").append(auxCalls.get(ctx.clayBandsOffsetAuxIdx)).append(";\n");
        }
        sb.append("            }\n")
            .append("        }\n");
        if (canVec8Cols) {
            sb.append("#endif\n");
        }

        // Precompute unified 5x5x16 = 400 coarse ore-vein grid once per chunk in 50 x 8-wide AVX2 batches.
        if (ctx.hasOreVeinRules) {
            final String oreTogV8 = vec8ExprOrEmpty(auxVec8Calls, ctx.oreVeininessAuxIdx);
            final String oreAV8 = vec8ExprOrEmpty(auxVec8Calls, ctx.oreVeinAAuxIdx);
            final String oreBV8 = vec8ExprOrEmpty(auxVec8Calls, ctx.oreVeinBAuxIdx);
            final boolean canVec8Ore = !oreTogV8.isEmpty() && !oreAV8.isEmpty() && !oreBV8.isEmpty();
            sb.append("        int ore_has_vein = 0;\n")
                .append("        GL_ALIGNAS(32) float ore_toggle[400];\n")
                .append("        GL_ALIGNAS(32) float ore_vein_a[400];\n")
                .append("        GL_ALIGNAS(32) float ore_vein_b[400];\n");
            if (canVec8Ore) {
                sb.append("#if defined(GL_HAS_VEC8)\n")
                    .append("        {\n")
                    .append("            const __m256i ox_v8 = _mm256_set1_epi32(origin_bx);\n")
                    .append("            const __m256i oz_v8 = _mm256_set1_epi32(origin_bz);\n")
                    .append("            for (int oidx = 0; oidx < 400; oidx += 8) {\n")
                    .append("                const __m256i bx_v8 = _mm256_add_epi32(ox_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dx400 + oidx)));\n")
                    .append("                const __m256i by_v8 = _mm256_loadu_si256((const __m256i*)(gl_ore_y400 + oidx));\n")
                    .append("                const __m256i bz_v8 = _mm256_add_epi32(oz_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dz400 + oidx)));\n")
                    .append("                const __m256 ov_v8 = ").append(oreTogV8).append(";\n")
                    .append("                _mm256_store_ps(ore_toggle + oidx, ov_v8);\n")
                    .append("                if (ore_has_vein == 0) {\n")
                    .append("                    for (int k = 0; k < 8; ++k) {\n")
                    .append("                        const int by = gl_ore_y400[oidx + k];\n")
                    .append("                        const float ov = ore_toggle[oidx + k];\n")
                    .append("                        if ((by >= 0 && by <= 56 && ov >= 0.38f) || (by >= -64 && by <= 0 && ov <= -0.38f)) { ore_has_vein = 1; break; }\n")
                    .append("                    }\n")
                    .append("                }\n")
                    .append("            }\n")
                    .append("            if (ore_has_vein != 0) {\n")
                    .append("                for (int oidx = 0; oidx < 400; oidx += 8) {\n")
                    .append("                    const __m256i bx_v8 = _mm256_add_epi32(ox_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dx400 + oidx)));\n")
                    .append("                    const __m256i by_v8 = _mm256_loadu_si256((const __m256i*)(gl_ore_y400 + oidx));\n")
                    .append("                    const __m256i bz_v8 = _mm256_add_epi32(oz_v8, _mm256_loadu_si256((const __m256i*)(gl_ore_dz400 + oidx)));\n")
                    .append("                    _mm256_store_ps(ore_vein_a + oidx, ").append(oreAV8).append(");\n")
                    .append("                    _mm256_store_ps(ore_vein_b + oidx, ").append(oreBV8).append(");\n")
                    .append("                }\n")
                    .append("            }\n")
                    .append("        }\n")
                    .append("#else\n");
            }
            sb.append("        for (int oidx = 0; oidx < 400; ++oidx) {\n")
                .append("            const int bx = origin_bx + gl_ore_dx400[oidx];\n")
                .append("            const int by = gl_ore_y400[oidx];\n")
                .append("            const int bz = origin_bz + gl_ore_dz400[oidx];\n")
                .append("            const float ov = ").append(auxCalls.get(ctx.oreVeininessAuxIdx)).append(";\n")
                .append("            ore_toggle[oidx] = ov;\n")
                .append("            if ((by >= 0 && by <= 56 && ov >= 0.38f) || (by >= -64 && by <= 0 && ov <= -0.38f)) { ore_has_vein = 1; }\n")
                .append("        }\n")
                .append("        if (ore_has_vein != 0) {\n")
                .append("            for (int oidx = 0; oidx < 400; ++oidx) {\n")
                .append("                const int bx = origin_bx + gl_ore_dx400[oidx];\n")
                .append("                const int by = gl_ore_y400[oidx];\n")
                .append("                const int bz = origin_bz + gl_ore_dz400[oidx];\n")
                .append("                ore_vein_a[oidx] = ").append(auxCalls.get(ctx.oreVeinAAuxIdx)).append(";\n")
                .append("                ore_vein_b[oidx] = ").append(auxCalls.get(ctx.oreVeinBAuxIdx)).append(";\n")
                .append("            }\n")
                .append("        }\n");
            if (canVec8Ore) {
                sb.append("#endif\n");
            }
        }
        sb.append("        for (int lz = 0; lz < 16; ++lz) {\n")
            .append("            const int bz = origin_bz + lz;\n")
            .append("            for (int lx = 0; lx < 16; ++lx) {\n")
            .append("                const int bx = origin_bx + lx;\n")
            .append("                const int col_idx = (lz << 4) | lx;\n")
            .append("                const int world_surf_y = col_world_surface[col_idx];\n")
            .append("                const int surf_biome = col_surf_biome[col_idx];\n")
            .append("                (void)surf_biome;\n")
            .append("                const int grad_x = col_world_surface[(lz << 4) | gl_host_min_i(lx + 1, 15)] - col_world_surface[(lz << 4) | gl_host_max_i(lx - 1, 0)];\n")
            .append("                const int grad_z = col_world_surface[(gl_host_min_i(lz + 1, 15) << 4) | lx] - col_world_surface[(gl_host_max_i(lz - 1, 0) << 4) | lx];\n")
            .append("                const int by = 0;\n")
            .append("                (void)by;\n")
            .append("                const float surf_noise_val = col_surf_noise[col_idx];\n");
        if (dyn) {
            if (noiseRng.isLegacy()) {
                sb.append("                ulong ns = gl_legacy_init(bx, 0, bz, gl_rng_seeds[").append(noiseRngSlot).append("]);\n")
                    .append("                const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_legacy_next_double_f32(&ns) * 0.25f);\n");
            } else {
                sb.append("                ulong ns0 = gl_mth_get_seed(bx, 0, bz) ^ gl_rng_seeds[").append(noiseRngSlot).append("];\n")
                    .append("                ulong ns1 = gl_rng_seeds[").append(noiseRngSlot + 1).append("];\n")
                    .append("                const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_xoroshiro_next_double_f32(&ns0, &ns1) * 0.25f);\n");
            }
        } else if (noiseRng.isLegacy()) {
            sb.append("                ulong ns = gl_legacy_init(bx, 0, bz, ").append(toUnsignedHex(noiseRng.seedLo(), true)).append(");\n")
                .append("                const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_legacy_next_double_f32(&ns) * 0.25f);\n");
        } else {
            sb.append("                ulong ns0 = gl_mth_get_seed(bx, 0, bz) ^ ").append(toUnsignedHex(noiseRng.seedLo(), true)).append(";\n")
                .append("                ulong ns1 = ").append(toUnsignedHex(noiseRng.seedHi(), true)).append(";\n")
                .append("                const int surface_depth = (int)(surf_noise_val * 2.75f + 3.0f + gl_xoroshiro_next_double_f32(&ns0, &ns1) * 0.25f);\n");
        }
        if (ctx.usesSurfaceSecondary) {
            sb.append("                const float surface_secondary = col_surf_sec[col_idx];\n");
        } else {
            sb.append("                const float surface_secondary = 0.0f;\n");
        }
        if (ctx.usesClayBands) {
            sb.append("                const float clay_offset = col_clay_off[col_idx];\n");
        } else {
            sb.append("                const float clay_offset = 0.0f;\n");
        }
        if (ctx.usesPrelimSurface) {
            sb.append("                    const float pfx = (float)lx * 0.0625f;\n")
                .append("                    const float pfz = (float)lz * 0.0625f;\n")
                .append("                    const float px0 = prelim_corners4[0] + pfx * (prelim_corners4[1] - prelim_corners4[0]);\n")
                .append("                    const float px1 = prelim_corners4[2] + pfx * (prelim_corners4[3] - prelim_corners4[2]);\n")
                .append("                    const float prelim_val = px0 + pfz * (px1 - px0);\n")
                .append("                    const int min_surface_level = (int)floor(prelim_val) + surface_depth - 8;\n");
        } else {
            sb.append("                    const int min_surface_level = min_block_y;\n");
        }
        if (!ctx.noise2dToAuxIdx.isEmpty()) {
            if (ctx.noise2dToAuxIdx.size() <= 8) {
                sb.append("                    uint n2d_mask = 0u;\n")
                    .append("                    float n2d_cache[").append(ctx.noise2dToAuxIdx.size()).append("] = {0};\n");
            } else {
                sb.append("                    short n2d_tag[8] = {-1, -1, -1, -1, -1, -1, -1, -1};\n")
                    .append("                    float n2d_val[8] = {0};\n");
            }
        }
        final String airCond = ctx.defaultFluidIsAir ? "(old_code == 0 || old_code == 2)" : "(old_code == 0)";
        final String fluidCond = ctx.defaultFluidIsFluid ? "(old_code == 2 || old_code == 3)" : "(old_code == 3)";
        final String ceilCond = (ctx.defaultFluidIsAir || ctx.defaultFluidIsFluid) ? "(nc == 0 || nc == 2 || nc == 3)" : "(nc == 0 || nc == 3)";
        sb.append("                    int stone_above = 0;\n")
            .append("                    int water_height = -2147483648;\n")
            .append("                    int next_ceiling_y = 2147483647;\n")
            .append("                    const int start_y = gl_host_min_i(world_surf_y, max_block_y);\n")
            .append("                    for (int y = start_y; y >= min_block_y; --y) {\n")
            .append("                        const int s_idx = (y - min_block_y) >> 4;\n")
            .append("                        const int ly = y & 15;\n")
            .append("                        const int v_idx = s_idx * 4096 + ((ly << 8) | col_idx);\n")
            .append("                        const uchar old_code = out_voxels[v_idx];\n")
            .append("                        if ").append(airCond).append(" {\n")
            .append("                            stone_above = 0;\n")
            .append("                            water_height = -2147483648;\n")
            .append("                        } else if ").append(fluidCond).append(" {\n")
            .append("                            if (water_height == -2147483648) water_height = y + 1;\n")
            .append("                        } else {\n")
            .append("                            if (next_ceiling_y >= y) {\n")
            .append("                                next_ceiling_y = min_block_y;\n")
            .append("                                for (int look_y = y - 1; look_y >= min_block_y; --look_y) {\n")
            .append("                                    const int ls = (look_y - min_block_y) >> 4;\n")
            .append("                                    const uchar nc = out_voxels[ls * 4096 + (((look_y & 15) << 8) | col_idx)];\n")
            .append("                                    if ").append(ceilCond).append(" { next_ceiling_y = look_y + 1; break; }\n")
            .append("                                }\n")
            .append("                            }\n")
            .append("                            stone_above++;\n")
            .append("                            const int stone_below = y - next_ceiling_y + 1;\n")
            .append("                            const int mat = gl_eval_material_rule(\n")
            .append("                                bx, y, bz, biome_zoom_seed, chunk_biomes, min_qx, min_qy, min_qz, q_size_y,\n")
            .append("                                surface_depth, surface_secondary, min_surface_level,\n")
            .append("                                grad_x, grad_z, stone_above, stone_below, water_height, ");
        final boolean hasMoreAfterClay = ctx.hasOreVeinRules || !ctx.noise2dToAuxIdx.isEmpty() || dyn;
        sb.append(hasMoreAfterClay ? "clay_offset,\n" : "clay_offset);\n");
        if (ctx.hasOreVeinRules) {
            sb.append("                                lx, lz, ore_has_vein, ore_toggle, ore_vein_a, ");
            sb.append((!ctx.noise2dToAuxIdx.isEmpty() || dyn) ? "ore_vein_b,\n" : "ore_vein_b);\n");
        }
        if (!ctx.noise2dToAuxIdx.isEmpty()) {
            if (ctx.noise2dToAuxIdx.size() <= 8) {
                sb.append(dyn ? "                                &n2d_mask, n2d_cache,\n" : "                                &n2d_mask, n2d_cache);\n");
            } else {
                sb.append(dyn ? "                                n2d_tag, n2d_val,\n" : "                                n2d_tag, n2d_val);\n");
            }
        }
        if (dyn) {
            sb.append("                                gl_perlin_padj_all, gl_perlin_origins, gl_clay_bands, gl_rng_seeds, generate_flat_bedrock);\n");
        }
        sb.append("                            if (mat >= 0) { out_voxels[v_idx] = (uchar)mat; }\n")
            .append("                        }\n")
            .append("                    }\n");
        if (ctx.icebergSurfaceAuxIdx >= 0) {
            sb.append("                    if (surf_biome == GL_BIOME_FROZEN_OCEAN || surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN) {\n")
                .append("                        const float ice_surf = fabs(").append(auxCalls.get(ctx.icebergSurfaceAuxIdx)).append(" * 8.25f);\n")
                .append("                        const float ice_pil = ").append(auxCalls.get(ctx.icebergPillarAuxIdx)).append(" * 15.0f;\n")
                .append("                        const float iceberg = fmin(ice_surf, ice_pil);\n")
                .append("                        if (iceberg > 1.8f) {\n")
                .append("                            const float ice_roof = fabs(").append(auxCalls.get(ctx.icebergPillarRoofAuxIdx)).append(" * 1.5f);\n")
                .append("                            float top = fmin(iceberg * iceberg * 1.2f, ceil(ice_roof * 40.0f) + 14.0f);\n")
                .append("                            if (surf_biome == GL_BIOME_DEEP_FROZEN_OCEAN || gl_frozen_ocean_should_melt(bx, bz)) { top -= 2.0f; }\n")
                .append("                            if (top > 2.0f) {\n")
                .append("                                const int ext_bot = (int)((float)").append(ctx.seaLevel).append(" - top - 7.0f);\n")
                .append("                                const int ext_top = (int)(top + (float)").append(ctx.seaLevel).append(");\n");
            final String fsNextDouble;
            if (dyn) {
                if (noiseRng.isLegacy()) {
                    sb.append("                                ulong fs = gl_legacy_init(bx, 0, bz, gl_rng_seeds[").append(noiseRngSlot).append("]);\n")
                        .append("                                const int max_snow = 2 + gl_legacy_next_int(&fs, 4);\n")
                        .append("                                const int min_snow_y = ").append(ctx.seaLevel + 18).append(" + gl_legacy_next_int(&fs, 10);\n");
                    fsNextDouble = "gl_legacy_next_double_f32(&fs)";
                } else {
                    sb.append("                                ulong fs0 = gl_mth_get_seed(bx, 0, bz) ^ gl_rng_seeds[").append(noiseRngSlot).append("];\n")
                        .append("                                ulong fs1 = gl_rng_seeds[").append(noiseRngSlot + 1).append("];\n")
                        .append("                                const int max_snow = 2 + gl_xoroshiro_next_int(&fs0, &fs1, 4u);\n")
                        .append("                                const int min_snow_y = ").append(ctx.seaLevel + 18).append(" + gl_xoroshiro_next_int(&fs0, &fs1, 10u);\n");
                    fsNextDouble = "gl_xoroshiro_next_double_f32(&fs0, &fs1)";
                }
            } else if (noiseRng.isLegacy()) {
                sb.append("                                ulong fs = gl_legacy_init(bx, 0, bz, ").append(toUnsignedHex(noiseRng.seedLo(), true)).append(");\n")
                    .append("                                const int max_snow = 2 + gl_legacy_next_int(&fs, 4);\n")
                    .append("                                const int min_snow_y = ").append(ctx.seaLevel + 18).append(" + gl_legacy_next_int(&fs, 10);\n");
                fsNextDouble = "gl_legacy_next_double_f32(&fs)";
            } else {
                sb.append("                                ulong fs0 = gl_mth_get_seed(bx, 0, bz) ^ ").append(toUnsignedHex(noiseRng.seedLo(), true)).append(";\n")
                    .append("                                ulong fs1 = ").append(toUnsignedHex(noiseRng.seedHi(), true)).append(";\n")
                    .append("                                const int max_snow = 2 + gl_xoroshiro_next_int(&fs0, &fs1, 4u);\n")
                    .append("                                const int min_snow_y = ").append(ctx.seaLevel + 18).append(" + gl_xoroshiro_next_int(&fs0, &fs1, 10u);\n");
                fsNextDouble = "gl_xoroshiro_next_double_f32(&fs0, &fs1)";
            }
            sb.append("                                int snow_d = 0;\n")
                .append("                                const int fy_start = gl_host_min_i(gl_host_max_i(world_surf_y, ext_top + 1), max_block_y);\n")
                .append("                                if (fy_start > max_written_y) max_written_y = fy_start;\n")
                .append("                                const int fy_end = gl_host_max_i(min_surface_level, min_block_y);\n")
                .append("                                for (int fy = fy_start; fy >= fy_end; --fy) {\n")
                .append("                                    const int fv_idx = ((fy - min_block_y) >> 4) * 4096 + (((fy & 15) << 8) | col_idx);\n")
                .append("                                    const uchar fc = out_voxels[fv_idx];\n")
                .append("                                    int place_ice = 0;\n")
                .append("                                    if (fc == 0 && fy < ext_top && ").append(fsNextDouble).append(" > 0.01f) place_ice = 1;\n")
                .append("                                    else if (fc == 2 && fy > ext_bot && fy < ").append(ctx.seaLevel).append(" && ").append(fsNextDouble).append(" > 0.15f) place_ice = 1;\n")
                .append("                                    if (place_ice != 0) {\n")
                .append("                                        if (snow_d <= max_snow && fy > min_snow_y) { out_voxels[fv_idx] = (uchar)").append(ctx.snowBlockId).append("; snow_d++; }\n")
                .append("                                        else { out_voxels[fv_idx] = (uchar)").append(ctx.packedIceId).append("; }\n")
                .append("                                    }\n")
                .append("                                }\n")
                .append("                            }\n")
                .append("                        }\n")
                .append("                    }\n");
        }
        sb.append("            }\n")
            .append("        }\n")
            .append("    }\n");

        if (canGpuPack4Bit) {
            sb.append("    if (out_heightmaps != NULL) {\n")
                .append("        const int hm_start_ry = max_written_y >= min_block_y ? gl_host_min_i(section_count * 16 - 1, max_written_y - min_block_y) : -1;\n")
                .append("        for (int col_idx = 0; col_idx < 256; ++col_idx) {\n")
                .append("            int col_hm_surf = 0;\n")
                .append("            int col_hm_ocean = 0;\n")
                .append("            for (int ry = hm_start_ry; ry >= 0; --ry) {\n")
                .append("                const uint c = (uint)out_voxels[(ry >> 4) * 4096 + (((ry & 15) << 8) | col_idx)];\n")
                .append("                if (c != 0u) {\n")
                .append("                    const ulong c_bit = (1ULL << c);\n")
                .append("                    if (col_hm_surf == 0 && (").append(toUnsignedHex(surfOpaqueMask, true)).append(" & c_bit) != 0ULL) col_hm_surf = ry + 1;\n")
                .append("                    if ((").append(toUnsignedHex(oceanOpaqueMask, true)).append(" & c_bit) != 0ULL) {\n")
                .append("                        col_hm_ocean = ry + 1;\n")
                .append("                        if (col_hm_surf == 0) col_hm_surf = ry + 1;\n")
                .append("                        break;\n")
                .append("                    }\n")
                .append("                }\n")
                .append("            }\n")
                .append("            out_heightmaps[col_idx] = (ushort)col_hm_surf;\n")
                .append("            out_heightmaps[256 + col_idx] = (ushort)col_hm_ocean;\n")
                .append("        }\n")
                .append("    }\n");
        }

        // Compute CompactVanillaSurfaceWritebackBuffer per-section metadata: [nonEmpty, mode(1=UNIFORM,0=RAW_U8), uniformCode, fluid]
        final String metaNonEmptyCond = ctx.defaultFluidIsAir ? "(c != 0u && c != 2u)" : "(c != 0u)";
        final String metaFluidCond = ctx.defaultFluidIsFluid ? "(c == 2u || c == 3u)" : "(c == 3u)";
        sb.append("    for (int s = 0; s < section_count; ++s) {\n")
            .append("        const uchar* __restrict__ sv = out_voxels + ((size_t)s << 12);\n")
            .append("        uint non_empty = 0u;\n")
            .append("        uint fluid_cnt = 0u;\n")
            .append("        uint first_c = (uint)sv[0];\n")
            .append("        uint uniform_flag = 1u;\n")
            .append("        for (int i = 0; i < 4096; ++i) {\n")
            .append("            const uint c = (uint)sv[i];\n")
            .append("            if (c != first_c) uniform_flag = 0u;\n")
            .append("            if ").append(metaNonEmptyCond).append(" non_empty++;\n")
            .append("            if ").append(metaFluidCond).append(" fluid_cnt++;\n")
            .append("        }\n")
            .append("        out_meta[s * 4 + 0] = (ushort)non_empty;\n")
            .append("        out_meta[s * 4 + 1] = (ushort)uniform_flag;\n")
            .append("        out_meta[s * 4 + 2] = (ushort)first_c;\n")
            .append("        out_meta[s * 4 + 3] = (ushort)fluid_cnt;\n")
            .append("    }\n")
            .append("    *out_chunk_flag = (uchar)(chunk_special_flag != 0 ? 1 : 0);\n")
            .append("    return 0;\n")
            .append("}\n");
    }

    private static String vec8ExprOrEmpty(final List<String> vec8Calls, final int idx) {
        if (idx < 0 || idx >= vec8Calls.size()) {
            return "";
        }
        final String expr = vec8Calls.get(idx);
        return expr != null ? expr : "";
    }

    private static OpenClBackendEmitter.DensityVolumeProgram buildPackSectionsProgram(
        final List<BlockState> blockPalette,
        final boolean defaultFluidIsAir,
        final boolean defaultFluidIsFluid
    ) {
        final boolean canGpuPack4Bit = blockPalette.size() <= 64;
        long tickingFluidMask = 0L;
        if (canGpuPack4Bit) {
            for (int i = 0; i < blockPalette.size(); i++) {
                final var fs = blockPalette.get(i).getFluidState();
                if (!fs.isEmpty() && fs.isRandomlyTicking()) {
                    tickingFluidMask |= (1L << i);
                }
            }
        }
        final StringBuilder sb = new StringBuilder(6144);
        sb.append("#pragma OPENCL FP_CONTRACT OFF\n\n");
        if (canGpuPack4Bit) {
            // Exact 4x4 2D Hilbert LUT + inverse matching LcaSectionCodec#xyToHilbert2D4 / xyzToOctreeHilbert12.
            sb.append("__constant uchar GOLDLEAF_H2_4X4[16] = {0,1,14,15, 3,2,13,12, 4,7,8,11, 5,6,9,10};\n");
            sb.append("__constant uchar GOLDLEAF_H2_4X4_INV[16] = {0,1,5,4, 8,12,13,9, 10,14,15,11, 7,6,2,3};\n");
            sb.append("static inline uint dr_bgap_len(const uint v) { return (v < 240u) ? 1u : 2u; }\n");
            sb.append("static inline uint dr_vint_len(const uint v) { return (v < 128u) ? 1u : 2u; }\n");
            sb.append("static inline uint dr_write_bgap(__global uchar* dst, uint pos, const uint v) {\n");
            sb.append("    if (v < 240u) { dst[pos++] = (uchar)v; }\n");
            sb.append("    else { dst[pos++] = (uchar)(0xF0u | ((v >> 8) & 0x0Fu)); dst[pos++] = (uchar)(v & 0xFFu); }\n");
            sb.append("    return pos;\n");
            sb.append("}\n");
            sb.append("static inline uint dr_write_vint(__global uchar* dst, uint pos, uint v) {\n");
            sb.append("    while (v >= 0x80u) { dst[pos++] = (uchar)((v & 0x7Fu) | 0x80u); v >>= 7; }\n");
            sb.append("    dst[pos++] = (uchar)v;\n");
            sb.append("    return pos;\n");
            sb.append("}\n\n");
        }
        sb.append("__kernel void ").append(PACK_KERNEL_NAME).append("(\n");
        sb.append("    __global uchar* restrict out_voxels,\n");
        sb.append("    __global ushort* restrict out_meta,\n");
        sb.append("    const int batch_count,\n");
        sb.append("    const int section_count,\n");
        sb.append("    __global const uint* restrict block_dict_ids,\n");
        sb.append("    const int has_block_dict,\n");
        sb.append("    __global uchar* restrict out_stream,\n");
        sb.append("    __global uint* restrict out_stream_index,\n");
        sb.append("    __global volatile uint* restrict stream_cursor,\n");
        sb.append("    const int enable_stream_compact)\n");
        sb.append("{\n");
        sb.append("    const int sec_gid = (int)get_group_id(0);\n");
        sb.append("    const int tid = (int)get_local_id(0);\n");
        sb.append("    const int total_sections = batch_count * section_count;\n");
        sb.append("    if (sec_gid >= total_sections) return;\n");
        sb.append("    const int lx = tid & 15;\n");
        sb.append("    const int lz = tid >> 4;\n");
        sb.append("    const int sec_base = sec_gid * 4096;\n");
        sb.append("    __local uint sec_non_empty[256];\n");
        sb.append("    __local uint sec_fluid_cnt[256];\n");
        sb.append("    __local uint sec_min_code[256];\n");
        sb.append("    __local uint sec_max_code[256];\n");
        sb.append("    __local uint stream_meta[3];\n");
        if (canGpuPack4Bit) {
            sb.append("    __local ulong sec_used_mask[256];\n");
            sb.append("    __local uint sec_tick_fluid[256];\n");
            sb.append("    __local ulong sec_octree_mask[256];\n");
            sb.append("    __local uchar sec_lid[4096];\n");
            sb.append("    __local uchar pal_codes[16];\n");
            sb.append("    __local uint pal_freq[16];\n");
            sb.append("    __local uchar code_to_lid[64];\n");
            sb.append("    __local uint slab_base_yzx[4];\n");
            sb.append("    __local uchar octant_list[64];\n");
            sb.append("    __local uint coh_xyz[3];\n");
            sb.append("    __local ulong w_bits[64];\n");
            sb.append("    __local uint dr_meta[4];\n");
        }
        sb.append("    uint l_non_empty = 0u;\n");
        sb.append("    uint l_fluid = 0u;\n");
        sb.append("    uint l_min = 255u;\n");
        sb.append("    uint l_max = 0u;\n");
        if (canGpuPack4Bit) {
            sb.append("    ulong l_mask = 0UL;\n");
            sb.append("    uint l_tick_fluid = 0u;\n");
        }
        sb.append("    for (int ly = 0; ly < 16; ly++) {\n");
        sb.append("        const uint c = (uint)out_voxels[sec_base + ((ly << 8) | (lz << 4) | lx)];\n");
        sb.append("        if (").append(defaultFluidIsAir ? "c != 0u && c != 2u" : "c != 0u").append(") l_non_empty++;\n");
        sb.append("        if (").append(defaultFluidIsFluid ? "c == 2u || c == 3u" : "c == 3u").append(") l_fluid++;\n");
        sb.append("        if (c < l_min) l_min = c;\n");
        sb.append("        if (c > l_max) l_max = c;\n");
        if (canGpuPack4Bit) {
            sb.append("        const ulong c_bit = (1UL << c);\n");
            sb.append("        l_mask |= c_bit;\n");
            if (tickingFluidMask != 0L) {
                sb.append("        if ((").append(toUnsignedHex(tickingFluidMask)).append(" & c_bit) != 0UL) l_tick_fluid++;\n");
            }
        }
        sb.append("    }\n");
        sb.append("    sec_non_empty[tid] = l_non_empty;\n");
        sb.append("    sec_fluid_cnt[tid] = l_fluid;\n");
        sb.append("    sec_min_code[tid] = l_min;\n");
        sb.append("    sec_max_code[tid] = l_max;\n");
        if (canGpuPack4Bit) {
            sb.append("    sec_used_mask[tid] = l_mask;\n");
            sb.append("    sec_tick_fluid[tid] = l_tick_fluid;\n");
        }
        sb.append("    barrier(CLK_LOCAL_MEM_FENCE);\n");
        sb.append("    for (int stride = 128; stride > 0; stride >>= 1) {\n");
        sb.append("        if (tid < stride) {\n");
        sb.append("            sec_non_empty[tid] += sec_non_empty[tid + stride];\n");
        sb.append("            sec_fluid_cnt[tid] += sec_fluid_cnt[tid + stride];\n");
        sb.append("            sec_min_code[tid] = min(sec_min_code[tid], sec_min_code[tid + stride]);\n");
        sb.append("            sec_max_code[tid] = max(sec_max_code[tid], sec_max_code[tid + stride]);\n");
        if (canGpuPack4Bit) {
            sb.append("            sec_used_mask[tid] |= sec_used_mask[tid + stride];\n");
            sb.append("            sec_tick_fluid[tid] += sec_tick_fluid[tid + stride];\n");
        }
        sb.append("        }\n");
        sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
        sb.append("    }\n");
        if (canGpuPack4Bit) {
            sb.append("    const ulong used_mask = sec_used_mask[0];\n");
            sb.append("    const uint pal_len = (uint)popcount(used_mask);\n");
            sb.append("    const int pack_flat = (sec_non_empty[0] > 0u && sec_min_code[0] != sec_max_code[0] && pal_len <= 16u) ? 1 : 0;\n");
            sb.append("    uint out_mode_val = (sec_min_code[0] == sec_max_code[0]) ? 1u : 0u;\n");
            sb.append("    if (pack_flat != 0) {\n");
            sb.append("        const uint flat_bits = (pal_len <= 2u) ? 1u : (pal_len <= 4u) ? 2u : (pal_len <= 8u) ? 3u : 4u;\n");
            sb.append("        const uint flat_byte_count = (4096u * flat_bits) >> 3;\n");
            sb.append("        if (tid == 0) {\n");
            sb.append("            ulong rem = used_mask;\n");
            sb.append("            uint k = 0u;\n");
            sb.append("            while (rem != 0UL && k < 16u) {\n");
            sb.append("                const uint code = 63u - (uint)clz(rem & (0UL - rem));\n");
            sb.append("                rem &= (rem - 1UL);\n");
            sb.append("                pal_codes[k] = (uchar)code;\n");
            sb.append("                pal_freq[k] = 0u;\n");
            sb.append("                code_to_lid[code] = (uchar)k;\n");
            sb.append("                k++;\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        const int row_base = sec_base + (tid << 4);\n");
            sb.append("        const int loc_row_base = tid << 4;\n");
            sb.append("        uint prev_lid = 255u;\n");
            sb.append("        uint run_cnt = 0u;\n");
            sb.append("        for (uint px = 0u; px < 16u; px++) {\n");
            sb.append("            const uint pc = (uint)out_voxels[row_base + (int)px];\n");
            sb.append("            const uint lid = (uint)code_to_lid[pc];\n");
            sb.append("            sec_lid[loc_row_base + (int)px] = (uchar)pc;\n");
            sb.append("            if (lid == prev_lid) {\n");
            sb.append("                run_cnt++;\n");
            sb.append("            } else {\n");
            sb.append("                if (run_cnt > 0u) atomic_add(&pal_freq[prev_lid], run_cnt);\n");
            sb.append("                prev_lid = lid;\n");
            sb.append("                run_cnt = 1u;\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("        if (run_cnt > 0u) atomic_add(&pal_freq[prev_lid], run_cnt);\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        if (tid == 0) {\n");
            sb.append("            for (uint i = 1u; i < pal_len; i++) {\n");
            sb.append("                const uchar kc = pal_codes[i];\n");
            sb.append("                const uint kf = pal_freq[i];\n");
            sb.append("                int j = (int)i - 1;\n");
            sb.append("                while (j >= 0 && (pal_freq[j] < kf || (pal_freq[j] == kf && pal_codes[j] > kc))) {\n");
            sb.append("                    pal_codes[j + 1] = pal_codes[j];\n");
            sb.append("                    pal_freq[j + 1] = pal_freq[j];\n");
            sb.append("                    j--;\n");
            sb.append("                }\n");
            sb.append("                pal_codes[j + 1] = kc;\n");
            sb.append("                pal_freq[j + 1] = kf;\n");
            sb.append("            }\n");
            sb.append("            for (uint i = 0u; i < pal_len; i++) {\n");
            sb.append("                code_to_lid[pal_codes[i]] = (uchar)i;\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        const uint row_ly = (uint)(tid >> 4);\n");
            sb.append("        const uint row_lz = (uint)(tid & 15);\n");
            sb.append("        const uint oct_yz = ((row_ly >> 2) << 4);\n");
            sb.append("        const uint oct_z4 = ((row_lz >> 2) << 2);\n");
            sb.append("        ulong l_octree = 0UL;\n");
            sb.append("        for (uint px = 0u; px < 16u; px++) {\n");
            sb.append("            const uint pc = (uint)sec_lid[loc_row_base + (int)px];\n");
            sb.append("            const uchar lid = code_to_lid[pc];\n");
            sb.append("            sec_lid[loc_row_base + (int)px] = lid;\n");
            sb.append("            if (lid != (uchar)0) {\n");
            sb.append("                const uint oct6 = oct_yz | (uint)GOLDLEAF_H2_4X4[oct_z4 | (px >> 2)];\n");
            sb.append("                l_octree |= (1UL << oct6);\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("        sec_octree_mask[tid] = l_octree;\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        for (int stride = 128; stride > 0; stride >>= 1) {\n");
            sb.append("            if (tid < stride) {\n");
            sb.append("                sec_octree_mask[tid] |= sec_octree_mask[tid + stride];\n");
            sb.append("            }\n");
            sb.append("            barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        }\n");
            sb.append("        const ulong octree_mask = sec_octree_mask[0];\n");
            sb.append("        if (tid < 3) coh_xyz[tid] = 0u;\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        if ((row_ly & 1u) == 0u && (row_lz & 1u) == 0u) {\n");
            sb.append("            uint lx_same = 0u, ly_same = 0u, lz_same = 0u;\n");
            sb.append("            for (uint px = 0u; px < 16u; px += 2u) {\n");
            sb.append("                const uint idx = (uint)loc_row_base + px;\n");
            sb.append("                const uchar cur = sec_lid[idx];\n");
            sb.append("                if (cur == (uchar)0) continue;\n");
            sb.append("                if (cur == sec_lid[idx + 1u]) lx_same++;\n");
            sb.append("                if (cur == sec_lid[idx + 16u]) lz_same++;\n");
            sb.append("                if (cur == sec_lid[idx + 256u]) ly_same++;\n");
            sb.append("            }\n");
            sb.append("            if (lx_same > 0u) atomic_add(&coh_xyz[0], lx_same);\n");
            sb.append("            if (ly_same > 0u) atomic_add(&coh_xyz[1], ly_same);\n");
            sb.append("            if (lz_same > 0u) atomic_add(&coh_xyz[2], lz_same);\n");
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        if (tid == 0) {\n");
            sb.append("            const uint oct_cnt = (octree_mask == 0UL) ? 64u : (uint)popcount(octree_mask);\n");
            sb.append("            const uint use_h3 = (oct_cnt <= 32u || !(coh_xyz[0] > coh_xyz[2] + 16u && coh_xyz[0] >= coh_xyz[1])) ? 1u : 0u;\n");
            sb.append("            if (use_h3 != 0u) {\n");
            sb.append("                if (octree_mask == 0xFFFFFFFFFFFFFFFFUL || octree_mask == 0UL) {\n");
            sb.append("                    for (uint o = 0u; o < 64u; o++) octant_list[o] = (uchar)o;\n");
            sb.append("                    dr_meta[0] = 64u;\n");
            sb.append("                } else {\n");
            sb.append("                    ulong m = octree_mask;\n");
            sb.append("                    uint cnt = 0u;\n");
            sb.append("                    while (m != 0UL) {\n");
            sb.append("                        const uint bit = 63u - (uint)clz(m & (0UL - m));\n");
            sb.append("                        m &= (m - 1UL);\n");
            sb.append("                        octant_list[cnt++] = (uchar)bit;\n");
            sb.append("                    }\n");
            sb.append("                    dr_meta[0] = cnt;\n");
            sb.append("                }\n");
            sb.append("            } else {\n");
            sb.append("                uint active_slabs = 0u;\n");
            sb.append("                for (uint octY = 0u; octY < 4u; octY++) {\n");
            sb.append("                    if (octree_mask == 0xFFFFFFFFFFFFFFFFUL || octree_mask == 0UL || (((octree_mask >> (octY << 4)) & 0xFFFFUL) != 0UL)) {\n");
            sb.append("                        slab_base_yzx[active_slabs++] = octY << 10;\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("                dr_meta[0] = active_slabs << 4;\n");
            sb.append("            }\n");
            sb.append("            dr_meta[1] = 0u;\n"); // dr_pos
            sb.append("            dr_meta[2] = 0u;\n"); // dr_overflow
            sb.append("            dr_meta[3] = use_h3;\n"); // curve_id: 1=CURVE_H3, 0=CURVE_YZX
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        const uint total_words = dr_meta[0];\n");
            sb.append("        const uint curve_id = dr_meta[3];\n");
            sb.append("        const uint full_bitmap_bytes = total_words << 3;\n");
            sb.append("        const uint dr_max_bytes = (flat_byte_count < 3960u) ? flat_byte_count : 3960u;\n");
            sb.append("        __global uchar* dr_dst = out_voxels + sec_base + 128;\n");
            sb.append("        for (uint p = 1u; p < pal_len; p++) {\n");
            sb.append("            if ((uint)tid < total_words) {\n");
            sb.append("                ulong bits = 0UL;\n");
            sb.append("                if (curve_id == 1u) {\n");
            sb.append("                    const uint oct6 = (uint)octant_list[tid];\n");
            sb.append("                    const uint base_y = (oct6 >> 4) << 2;\n");
            sb.append("                    const uint octXZ = (uint)GOLDLEAF_H2_4X4_INV[oct6 & 15u];\n");
            sb.append("                    const uint base_z = (octXZ >> 2) << 2;\n");
            sb.append("                    const uint base_x = (octXZ & 3u) << 2;\n");
            sb.append("                    for (uint ly = 0u; ly < 4u; ly++) {\n");
            sb.append("                        const uint y_off = (base_y + ly) << 8;\n");
            sb.append("                        const uint bit_y = ly << 4;\n");
            sb.append("                        for (uint h = 0u; h < 16u; h++) {\n");
            sb.append("                            const uint lxz = (uint)GOLDLEAF_H2_4X4_INV[h];\n");
            sb.append("                            const uint yzx = y_off | ((base_z + (lxz >> 2)) << 4) | (base_x + (lxz & 3u));\n");
            sb.append("                            if (sec_lid[yzx] == (uchar)p) bits |= (1UL << (bit_y | h));\n");
            sb.append("                        }\n");
            sb.append("                    }\n");
            sb.append("                } else {\n");
            sb.append("                    const uint s_idx = (uint)tid >> 4;\n");
            sb.append("                    const uint yzx_base = slab_base_yzx[s_idx] + (((uint)tid & 15u) << 6);\n");
            sb.append("                    for (uint b = 0u; b < 64u; b++) {\n");
            sb.append("                        if (sec_lid[yzx_base + b] == (uchar)p) bits |= (1UL << b);\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("                w_bits[tid] = bits;\n");
            sb.append("            }\n");
            sb.append("            barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("            if (tid == 0 && dr_meta[2] == 0u) {\n");
            sb.append("                ulong wmask = 0UL;\n");
            sb.append("                uint total_cnt = 0u;\n");
            sb.append("                uint r_count = 0u;\n");
            sb.append("                uint r0_start = 0u, r0_lm1 = 0u, r1_gap = 0u, r1_lm1 = 0u;\n");
            sb.append("                uint size44 = 2u, size53 = 2u, size62 = 2u, size71 = 2u, sizeArr = 2u;\n");
            sb.append("                int in_run = 0;\n");
            sb.append("                uint cur_start = 0u, cur_len = 0u, prev_cursor = 0u;\n");
            sb.append("                for (uint w = 0u; w < total_words; w++) {\n");
            sb.append("                    const ulong wb = w_bits[w];\n");
            sb.append("                    if (wb != 0UL) {\n");
            sb.append("                        wmask |= (1UL << w);\n");
            sb.append("                        total_cnt += (uint)popcount(wb);\n");
            sb.append("                    }\n");
            sb.append("                    if (wb == 0UL) {\n");
            sb.append("                        if (in_run) {\n");
            sb.append("                            const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);\n");
            sb.append("                            const uint lm1 = cur_len - 1u;\n");
            sb.append("                            if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }\n");
            sb.append("                            else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }\n");
            sb.append("                            size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);\n");
            sb.append("                            size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);\n");
            sb.append("                            size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);\n");
            sb.append("                            size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);\n");
            sb.append("                            sizeArr += dr_bgap_len(adjGap);\n");
            sb.append("                            prev_cursor = cur_start + cur_len;\n");
            sb.append("                            r_count++;\n");
            sb.append("                            in_run = 0;\n");
            sb.append("                        }\n");
            sb.append("                        continue;\n");
            sb.append("                    }\n");
            sb.append("                    if (wb == 0xFFFFFFFFFFFFFFFFUL) {\n");
            sb.append("                        if (in_run) { cur_len += 64u; }\n");
            sb.append("                        else { in_run = 1; cur_start = w << 6; cur_len = 64u; }\n");
            sb.append("                        continue;\n");
            sb.append("                    }\n");
            sb.append("                    uint bit = 0u;\n");
            sb.append("                    while (bit < 64u) {\n");
            sb.append("                        ulong rem = wb >> bit;\n");
            sb.append("                        if (rem == 0UL) {\n");
            sb.append("                            if (in_run) {\n");
            sb.append("                                const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);\n");
            sb.append("                                const uint lm1 = cur_len - 1u;\n");
            sb.append("                                if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }\n");
            sb.append("                                else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }\n");
            sb.append("                                size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);\n");
            sb.append("                                size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);\n");
            sb.append("                                size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);\n");
            sb.append("                                size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);\n");
            sb.append("                                sizeArr += dr_bgap_len(adjGap);\n");
            sb.append("                                prev_cursor = cur_start + cur_len;\n");
            sb.append("                                r_count++;\n");
            sb.append("                                in_run = 0;\n");
            sb.append("                            }\n");
            sb.append("                            break;\n");
            sb.append("                        }\n");
            sb.append("                        const uint tz = 63u - (uint)clz(rem & (0UL - rem));\n");
            sb.append("                        if (tz > 0u) {\n");
            sb.append("                            if (in_run) {\n");
            sb.append("                                const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);\n");
            sb.append("                                const uint lm1 = cur_len - 1u;\n");
            sb.append("                                if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }\n");
            sb.append("                                else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }\n");
            sb.append("                                size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);\n");
            sb.append("                                size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);\n");
            sb.append("                                size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);\n");
            sb.append("                                size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);\n");
            sb.append("                                sizeArr += dr_bgap_len(adjGap);\n");
            sb.append("                                prev_cursor = cur_start + cur_len;\n");
            sb.append("                                r_count++;\n");
            sb.append("                                in_run = 0;\n");
            sb.append("                            }\n");
            sb.append("                            bit += tz;\n");
            sb.append("                            rem = wb >> bit;\n");
            sb.append("                        }\n");
            sb.append("                        const ulong inv = ~rem;\n");
            sb.append("                        uint ones = (inv == 0UL) ? (64u - bit) : (63u - (uint)clz(inv & (0UL - inv)));\n");
            sb.append("                        if (ones > 64u - bit) ones = 64u - bit;\n");
            sb.append("                        if (in_run) { cur_len += ones; }\n");
            sb.append("                        else { in_run = 1; cur_start = (w << 6) + bit; cur_len = ones; }\n");
            sb.append("                        bit += ones;\n");
            sb.append("                        if (bit < 64u) {\n");
            sb.append("                            const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);\n");
            sb.append("                            const uint lm1 = cur_len - 1u;\n");
            sb.append("                            if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }\n");
            sb.append("                            else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }\n");
            sb.append("                            size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);\n");
            sb.append("                            size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);\n");
            sb.append("                            size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);\n");
            sb.append("                            size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);\n");
            sb.append("                            sizeArr += dr_bgap_len(adjGap);\n");
            sb.append("                            prev_cursor = cur_start + cur_len;\n");
            sb.append("                            r_count++;\n");
            sb.append("                            in_run = 0;\n");
            sb.append("                        }\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("                if (in_run) {\n");
            sb.append("                    const uint adjGap = (r_count == 0u) ? cur_start : (cur_start - prev_cursor - 1u);\n");
            sb.append("                    const uint lm1 = cur_len - 1u;\n");
            sb.append("                    if (r_count == 0u) { r0_start = cur_start; r0_lm1 = lm1; }\n");
            sb.append("                    else if (r_count == 1u) { r1_gap = adjGap; r1_lm1 = lm1; }\n");
            sb.append("                    size44 += 1u + (adjGap >= 15u ? dr_bgap_len(adjGap - 15u) : 0u) + (lm1 >= 15u ? dr_vint_len(lm1 - 15u) : 0u);\n");
            sb.append("                    size53 += 1u + (adjGap >= 31u ? dr_bgap_len(adjGap - 31u) : 0u) + (lm1 >= 7u ? dr_vint_len(lm1 - 7u) : 0u);\n");
            sb.append("                    size62 += 1u + (adjGap >= 63u ? dr_bgap_len(adjGap - 63u) : 0u) + (lm1 >= 3u ? dr_vint_len(lm1 - 3u) : 0u);\n");
            sb.append("                    size71 += 1u + (adjGap >= 127u ? dr_bgap_len(adjGap - 127u) : 0u) + (lm1 >= 1u ? dr_vint_len(lm1 - 1u) : 0u);\n");
            sb.append("                    sizeArr += dr_bgap_len(adjGap);\n");
            sb.append("                    r_count++;\n");
            sb.append("                }\n");
            sb.append("                uint dpos = dr_meta[1];\n");
            sb.append("                if (total_cnt == 0u || r_count == 0u) {\n");
            sb.append("                    dr_meta[2] = 1u;\n");
            sb.append("                } else if (r_count == 1u) {\n");
            sb.append("                    if (total_cnt == 1u) {\n");
            sb.append("                        if (dpos + 2u > dr_max_bytes) { dr_meta[2] = 1u; }\n");
            sb.append("                        else {\n");
            sb.append("                            const uint w16 = (r0_start & 0x0FFFu);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                        }\n");
            sb.append("                    } else if (total_cnt <= 257u) {\n");
            sb.append("                        if (dpos + 3u > dr_max_bytes) { dr_meta[2] = 1u; }\n");
            sb.append("                        else {\n");
            sb.append("                            const uint w16 = 0x1000u | (r0_start & 0x0FFFu);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(total_cnt - 2u);\n");
            sb.append("                        }\n");
            sb.append("                    } else {\n");
            sb.append("                        if (dpos + 4u > dr_max_bytes) { dr_meta[2] = 1u; }\n");
            sb.append("                        else {\n");
            sb.append("                            const uint w16 = 0x2000u | (r0_start & 0x0FFFu);\n");
            sb.append("                            const uint lm2 = total_cnt - 2u;\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(lm2 >> 8);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(lm2 & 0xFFu);\n");
            sb.append("                        }\n");
            sb.append("                    }\n");
            sb.append("                } else if (r_count == 2u && r0_lm1 <= 15u && r1_lm1 <= 15u) {\n");
            sb.append("                    const uint need = 3u + dr_bgap_len(r1_gap);\n");
            sb.append("                    if (dpos + need > dr_max_bytes) { dr_meta[2] = 1u; }\n");
            sb.append("                    else {\n");
            sb.append("                        const uint w16 = 0x3000u | (r0_start & 0x0FFFu);\n");
            sb.append("                        dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                        dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                        dr_dst[dpos++] = (uchar)((r0_lm1 << 4) | r1_lm1);\n");
            sb.append("                        dpos = dr_write_bgap(dr_dst, dpos, r1_gap);\n");
            sb.append("                    }\n");
            sb.append("                } else {\n");
            sb.append("                    const uint effSizeArr = (total_cnt == r_count) ? sizeArr : 0x7FFFFFFFu;\n");
            sb.append("                    const uint bestRunBytes = min(min(size44, size53), min(size62, size71));\n");
            sb.append("                    const uint bestBytes = min(effSizeArr, bestRunBytes);\n");
            sb.append("                    const uint nz_words = (uint)popcount(wmask);\n");
            sb.append("                    const uint masked_bytes = 8u + (nz_words << 3);\n");
            sb.append("                    const uint minBitmapTotal = 2u + min(full_bitmap_bytes, masked_bytes);\n");
            sb.append("                    if (minBitmapTotal <= bestBytes + 12u || bestBytes > 2u + full_bitmap_bytes || r_count > 0x0FFFu) {\n");
            sb.append("                        if (masked_bytes < full_bitmap_bytes && nz_words >= 1u && nz_words <= 64u) {\n");
            sb.append("                            if (dpos + 2u + masked_bytes > dr_max_bytes) { dr_meta[2] = 1u; }\n");
            sb.append("                            else {\n");
            sb.append("                                const uint w16 = (3u << 14) | nz_words;\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 56);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 48);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 40);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 32);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 24);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 16);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask >> 8);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(wmask);\n");
            sb.append("                                ulong rm = wmask;\n");
            sb.append("                                while (rm != 0UL) {\n");
            sb.append("                                    const uint wi = 63u - (uint)clz(rm & (0UL - rm));\n");
            sb.append("                                    rm &= (rm - 1UL);\n");
            sb.append("                                    const ulong v = w_bits[wi];\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 56);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 48);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 40);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 32);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 24);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 16);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 8);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v);\n");
            sb.append("                                }\n");
            sb.append("                            }\n");
            sb.append("                        } else {\n");
            sb.append("                            if (dpos + 2u + full_bitmap_bytes > dr_max_bytes) { dr_meta[2] = 1u; }\n");
            sb.append("                            else {\n");
            sb.append("                                const uint hdr_cnt = (full_bitmap_bytes == 512u) ? 512u : (0x1000u | full_bitmap_bytes);\n");
            sb.append("                                const uint w16 = (3u << 14) | hdr_cnt;\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                                for (uint wi = 0u; wi < total_words; wi++) {\n");
            sb.append("                                    const ulong v = w_bits[wi];\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 56);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 48);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 40);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 32);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 24);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 16);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v >> 8);\n");
            sb.append("                                    dr_dst[dpos++] = (uchar)(v);\n");
            sb.append("                                }\n");
            sb.append("                            }\n");
            sb.append("                        }\n");
            sb.append("                    } else if (dpos + bestBytes > dr_max_bytes) {\n");
            sb.append("                        dr_meta[2] = 1u;\n");
            sb.append("                    } else {\n");
            sb.append("                        const int emitArr = (effSizeArr <= bestRunBytes) ? 1 : 0;\n");
            sb.append("                        uint subMode = 0u;\n");
            sb.append("                        if (emitArr == 0) {\n");
            sb.append("                            if (size44 == bestRunBytes) subMode = 0u;\n");
            sb.append("                            else if (size53 == bestRunBytes) subMode = 1u;\n");
            sb.append("                            else if (size62 == bestRunBytes) subMode = 2u;\n");
            sb.append("                            else subMode = 3u;\n");
            sb.append("                            const uint w16 = (1u << 14) | (subMode << 12) | (r_count & 0x0FFFu);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                        } else {\n");
            sb.append("                            const uint w16 = (2u << 14) | (r_count & 0x3FFFu);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 >> 8);\n");
            sb.append("                            dr_dst[dpos++] = (uchar)(w16 & 0xFFu);\n");
            sb.append("                        }\n");
            sb.append("                        const uint lBits = 4u - subMode;\n");
            sb.append("                        const uint gMax = (1u << (4u + subMode)) - 1u;\n");
            sb.append("                        const uint lMax = (1u << lBits) - 1u;\n");
            sb.append("                        int e_in = 0;\n");
            sb.append("                        uint e_start = 0u, e_len = 0u, e_prev = 0u, e_idx = 0u;\n");
            sb.append("                        for (uint w = 0u; w < total_words; w++) {\n");
            sb.append("                            const ulong wb = w_bits[w];\n");
            sb.append("                            if (wb == 0UL) {\n");
            sb.append("                                if (e_in) {\n");
            sb.append("                                    const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);\n");
            sb.append("                                    if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }\n");
            sb.append("                                    else {\n");
            sb.append("                                        const uint lm1 = e_len - 1u;\n");
            sb.append("                                        const uint gv = min(gMax, adjGap);\n");
            sb.append("                                        const uint lv = min(lMax, lm1);\n");
            sb.append("                                        dr_dst[dpos++] = (uchar)((gv << lBits) | lv);\n");
            sb.append("                                        if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);\n");
            sb.append("                                        if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);\n");
            sb.append("                                    }\n");
            sb.append("                                    e_prev = e_start + e_len; e_idx++; e_in = 0;\n");
            sb.append("                                }\n");
            sb.append("                                continue;\n");
            sb.append("                            }\n");
            sb.append("                            if (wb == 0xFFFFFFFFFFFFFFFFUL) {\n");
            sb.append("                                if (e_in) { e_len += 64u; }\n");
            sb.append("                                else { e_in = 1; e_start = w << 6; e_len = 64u; }\n");
            sb.append("                                continue;\n");
            sb.append("                            }\n");
            sb.append("                            uint bit = 0u;\n");
            sb.append("                            while (bit < 64u) {\n");
            sb.append("                                ulong rem = wb >> bit;\n");
            sb.append("                                if (rem == 0UL) {\n");
            sb.append("                                    if (e_in) {\n");
            sb.append("                                        const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);\n");
            sb.append("                                        if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }\n");
            sb.append("                                        else {\n");
            sb.append("                                            const uint lm1 = e_len - 1u;\n");
            sb.append("                                            const uint gv = min(gMax, adjGap);\n");
            sb.append("                                            const uint lv = min(lMax, lm1);\n");
            sb.append("                                            dr_dst[dpos++] = (uchar)((gv << lBits) | lv);\n");
            sb.append("                                            if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);\n");
            sb.append("                                            if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);\n");
            sb.append("                                        }\n");
            sb.append("                                        e_prev = e_start + e_len; e_idx++; e_in = 0;\n");
            sb.append("                                    }\n");
            sb.append("                                    break;\n");
            sb.append("                                }\n");
            sb.append("                                const uint tz = 63u - (uint)clz(rem & (0UL - rem));\n");
            sb.append("                                if (tz > 0u) {\n");
            sb.append("                                    if (e_in) {\n");
            sb.append("                                        const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);\n");
            sb.append("                                        if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }\n");
            sb.append("                                        else {\n");
            sb.append("                                            const uint lm1 = e_len - 1u;\n");
            sb.append("                                            const uint gv = min(gMax, adjGap);\n");
            sb.append("                                            const uint lv = min(lMax, lm1);\n");
            sb.append("                                            dr_dst[dpos++] = (uchar)((gv << lBits) | lv);\n");
            sb.append("                                            if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);\n");
            sb.append("                                            if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);\n");
            sb.append("                                        }\n");
            sb.append("                                        e_prev = e_start + e_len; e_idx++; e_in = 0;\n");
            sb.append("                                    }\n");
            sb.append("                                    bit += tz;\n");
            sb.append("                                    rem = wb >> bit;\n");
            sb.append("                                }\n");
            sb.append("                                const ulong inv = ~rem;\n");
            sb.append("                                uint ones = (inv == 0UL) ? (64u - bit) : (63u - (uint)clz(inv & (0UL - inv)));\n");
            sb.append("                                if (ones > 64u - bit) ones = 64u - bit;\n");
            sb.append("                                if (e_in) { e_len += ones; }\n");
            sb.append("                                else { e_in = 1; e_start = (w << 6) + bit; e_len = ones; }\n");
            sb.append("                                bit += ones;\n");
            sb.append("                                if (bit < 64u) {\n");
            sb.append("                                    const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);\n");
            sb.append("                                    if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }\n");
            sb.append("                                    else {\n");
            sb.append("                                        const uint lm1 = e_len - 1u;\n");
            sb.append("                                        const uint gv = min(gMax, adjGap);\n");
            sb.append("                                        const uint lv = min(lMax, lm1);\n");
            sb.append("                                        dr_dst[dpos++] = (uchar)((gv << lBits) | lv);\n");
            sb.append("                                        if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);\n");
            sb.append("                                        if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);\n");
            sb.append("                                    }\n");
            sb.append("                                    e_prev = e_start + e_len; e_idx++; e_in = 0;\n");
            sb.append("                                }\n");
            sb.append("                            }\n");
            sb.append("                        }\n");
            sb.append("                        if (e_in) {\n");
            sb.append("                            const uint adjGap = (e_idx == 0u) ? e_start : (e_start - e_prev - 1u);\n");
            sb.append("                            if (emitArr != 0) { dpos = dr_write_bgap(dr_dst, dpos, adjGap); }\n");
            sb.append("                            else {\n");
            sb.append("                                const uint lm1 = e_len - 1u;\n");
            sb.append("                                const uint gv = min(gMax, adjGap);\n");
            sb.append("                                const uint lv = min(lMax, lm1);\n");
            sb.append("                                dr_dst[dpos++] = (uchar)((gv << lBits) | lv);\n");
            sb.append("                                if (gv == gMax) dpos = dr_write_bgap(dr_dst, dpos, adjGap - gMax);\n");
            sb.append("                                if (lv == lMax) dpos = dr_write_vint(dr_dst, dpos, lm1 - lMax);\n");
            sb.append("                            }\n");
            sb.append("                        }\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("                dr_meta[1] = dpos;\n");
            sb.append("            }\n");
            sb.append("            barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        }\n");
            sb.append("        if (dr_meta[2] == 0u && dr_meta[1] > 0u) {\n");
            sb.append("            out_mode_val = 3u;\n");
            sb.append("            if (tid == 0) {\n");
            sb.append("                ((__global ushort*)(out_voxels + sec_base))[0] = (ushort)dr_meta[1];\n");
            sb.append("                out_voxels[sec_base + 2] = (uchar)pal_len;\n");
            sb.append("                out_voxels[sec_base + 3] = (uchar)(octree_mask == 0xFFFFFFFFFFFFFFFFUL ? 3u : 1u);\n");
            sb.append("                ((__global ushort*)(out_voxels + sec_base + 4))[0] = (ushort)sec_tick_fluid[0];\n");
            sb.append("                out_voxels[sec_base + 6] = (uchar)curve_id;\n");
            sb.append("                ((__global ulong*)(out_voxels + sec_base + 8))[0] = octree_mask;\n");
            sb.append("                for (uint k = 0u; k < pal_len; k++) {\n");
            sb.append("                    out_voxels[sec_base + 16 + (int)k] = pal_codes[k];\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("        } else {\n");
            sb.append("            out_mode_val = 2u;\n");
            sb.append("            ulong word = 0UL;\n");
            sb.append("            ulong f_octree = 0UL;\n");
            sb.append("            for (uint px = 0u; px < 16u; px++) {\n");
            sb.append("                const uint pc = (uint)pal_codes[sec_lid[loc_row_base + (int)px]];\n");
            sb.append("                const ulong lid = popcount(used_mask & ((1UL << pc) - 1UL));\n");
            sb.append("                word |= (lid << (px * flat_bits));\n");
            sb.append("                if (lid != 0UL) {\n");
            sb.append("                    const uint oct6 = oct_yz | (uint)GOLDLEAF_H2_4X4[oct_z4 | (px >> 2)];\n");
            sb.append("                    f_octree |= (1UL << oct6);\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("            sec_octree_mask[tid] = f_octree;\n");
            sb.append("            barrier(CLK_LOCAL_MEM_FENCE | CLK_GLOBAL_MEM_FENCE);\n");
            sb.append("            if (flat_bits == 4u) {\n");
            sb.append("                ((__global ulong*)(out_voxels + sec_base))[tid] = word;\n");
            sb.append("            } else if (flat_bits == 2u) {\n");
            sb.append("                ((__global uint*)(out_voxels + sec_base))[tid] = (uint)word;\n");
            sb.append("            } else if (flat_bits == 1u) {\n");
            sb.append("                ((__global ushort*)(out_voxels + sec_base))[tid] = (ushort)word;\n");
            sb.append("            } else {\n");
            sb.append("                __global uchar* dst6 = out_voxels + sec_base + (tid * 6);\n");
            sb.append("                dst6[0] = (uchar)(word & 0xFFUL);\n");
            sb.append("                dst6[1] = (uchar)((word >> 8) & 0xFFUL);\n");
            sb.append("                dst6[2] = (uchar)((word >> 16) & 0xFFUL);\n");
            sb.append("                dst6[3] = (uchar)((word >> 24) & 0xFFUL);\n");
            sb.append("                dst6[4] = (uchar)((word >> 32) & 0xFFUL);\n");
            sb.append("                dst6[5] = (uchar)((word >> 40) & 0xFFUL);\n");
            sb.append("            }\n");
            sb.append("            for (int stride = 128; stride > 0; stride >>= 1) {\n");
            sb.append("                if (tid < stride) {\n");
            sb.append("                    sec_octree_mask[tid] |= sec_octree_mask[tid + stride];\n");
            sb.append("                }\n");
            sb.append("                barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("            }\n");
            sb.append("            if (tid == 0) {\n");
            sb.append("                ((__global ulong*)(out_voxels + sec_base + 2048))[0] = used_mask;\n");
            sb.append("                ((__global ushort*)(out_voxels + sec_base + 2056))[0] = (ushort)sec_tick_fluid[0];\n");
            sb.append("                out_voxels[sec_base + 2058] = (uchar)flat_bits;\n");
            sb.append("                out_voxels[sec_base + 2059] = (uchar)pal_len;\n");
            sb.append("                ((__global ulong*)(out_voxels + sec_base + 2064))[0] = sec_octree_mask[0];\n");
            sb.append("                __global uint* dict_out = (__global uint*)(out_voxels + sec_base + 2072);\n");
            sb.append("                ulong rem = used_mask;\n");
            sb.append("                uint k = 0u;\n");
            sb.append("                while (rem != 0UL && k < 16u) {\n");
            sb.append("                    const uint code = 63u - (uint)clz(rem & (0UL - rem));\n");
            sb.append("                    rem &= (rem - 1UL);\n");
            sb.append("                    dict_out[k++] = (has_block_dict != 0) ? block_dict_ids[code] : 0xFFFFFFFFu;\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("    }\n");
            sb.append("    if (tid == 0) {\n");
            sb.append("        const int m_off = sec_gid * 4;\n");
            sb.append("        out_meta[m_off + 0] = (ushort)sec_non_empty[0];\n");
            sb.append("        out_meta[m_off + 1] = (ushort)out_mode_val;\n");
            sb.append("        out_meta[m_off + 2] = (ushort)sec_min_code[0];\n");
            sb.append("        out_meta[m_off + 3] = (ushort)sec_fluid_cnt[0];\n");
            sb.append("    }\n");
            sb.append("    if (enable_stream_compact != 0) {\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE | CLK_GLOBAL_MEM_FENCE);\n");
            sb.append("        if (tid == 0) {\n");
            sb.append("            uint sec_bytes = 0u;\n");
            sb.append("            uint aux_len = 0u;\n");
            sb.append("            if (sec_non_empty[0] > 0u && out_mode_val != 1u) {\n");
            sb.append("                if (out_mode_val == 3u) {\n");
            sb.append("                    uint dr_len = (uint)((__global ushort*)(out_voxels + sec_base))[0];\n");
            sb.append("                    if (dr_len > 0u && dr_len <= 3968u) {\n");
            sb.append("                        sec_bytes = 32u + dr_len;\n");
            sb.append("                        aux_len = dr_len;\n");
            sb.append("                    } else {\n");
            sb.append("                        sec_bytes = 4096u;\n");
            sb.append("                    }\n");
            sb.append("                } else if (out_mode_val == 2u) {\n");
            sb.append("                    uint fb = (uint)out_voxels[sec_base + 2058];\n");
            sb.append("                    uint flat_bytes = (fb >= 1u && fb <= 4u) ? (fb * 512u) : 2048u;\n");
            sb.append("                    sec_bytes = flat_bytes + 88u;\n");
            sb.append("                    aux_len = flat_bytes;\n");
            sb.append("                } else {\n");
            sb.append("                    sec_bytes = 4096u;\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("            uint dst_off = 0u;\n");
            sb.append("            if (sec_bytes > 0u) {\n");
            sb.append("                uint aligned = (sec_bytes + 15u) & ~15u;\n");
            sb.append("                dst_off = atomic_add(stream_cursor, aligned);\n");
            sb.append("            }\n");
            sb.append("            stream_meta[0] = dst_off;\n");
            sb.append("            stream_meta[1] = sec_bytes;\n");
            sb.append("            stream_meta[2] = aux_len;\n");
            sb.append("            out_stream_index[sec_gid * 2 + 0] = dst_off;\n");
            sb.append("            out_stream_index[sec_gid * 2 + 1] = sec_bytes;\n");
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        const uint dst_off = stream_meta[0];\n");
            sb.append("        const uint sec_bytes = stream_meta[1];\n");
            sb.append("        const uint aux_len = stream_meta[2];\n");
            sb.append("        if (sec_bytes > 0u) {\n");
            sb.append("            if (out_mode_val == 3u && aux_len > 0u) {\n");
            sb.append("                if (tid < 32) {\n");
            sb.append("                    out_stream[dst_off + (uint)tid] = out_voxels[sec_base + tid];\n");
            sb.append("                }\n");
            sb.append("                for (uint b = (uint)tid; b < aux_len; b += 256u) {\n");
            sb.append("                    out_stream[dst_off + 32u + b] = out_voxels[sec_base + 128 + (int)b];\n");
            sb.append("                }\n");
            sb.append("            } else if (out_mode_val == 2u && aux_len > 0u) {\n");
            sb.append("                for (uint b = (uint)tid; b < aux_len; b += 256u) {\n");
            sb.append("                    out_stream[dst_off + b] = out_voxels[sec_base + (int)b];\n");
            sb.append("                }\n");
            sb.append("                if (tid < 88) {\n");
            sb.append("                    out_stream[dst_off + aux_len + (uint)tid] = out_voxels[sec_base + 2048 + tid];\n");
            sb.append("                }\n");
            sb.append("            } else {\n");
            sb.append("                for (uint b = (uint)tid; b < sec_bytes; b += 256u) {\n");
            sb.append("                    out_stream[dst_off + b] = out_voxels[sec_base + (int)b];\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("    }\n");
        } else {
            sb.append("    const uint raw_mode_val = (sec_min_code[0] == sec_max_code[0]) ? 1u : 0u;\n");
            sb.append("    if (tid == 0) {\n");
            sb.append("        const int m_off = sec_gid * 4;\n");
            sb.append("        out_meta[m_off + 0] = (ushort)sec_non_empty[0];\n");
            sb.append("        out_meta[m_off + 1] = (ushort)raw_mode_val;\n");
            sb.append("        out_meta[m_off + 2] = (ushort)sec_min_code[0];\n");
            sb.append("        out_meta[m_off + 3] = (ushort)sec_fluid_cnt[0];\n");
            sb.append("    }\n");
            sb.append("    if (enable_stream_compact != 0) {\n");
            sb.append("        if (tid == 0) {\n");
            sb.append("            uint sec_bytes = (sec_non_empty[0] > 0u && raw_mode_val == 0u) ? 4096u : 0u;\n");
            sb.append("            uint dst_off = (sec_bytes > 0u) ? atomic_add(stream_cursor, 4096u) : 0u;\n");
            sb.append("            stream_meta[0] = dst_off;\n");
            sb.append("            stream_meta[1] = sec_bytes;\n");
            sb.append("            out_stream_index[sec_gid * 2 + 0] = dst_off;\n");
            sb.append("            out_stream_index[sec_gid * 2 + 1] = sec_bytes;\n");
            sb.append("        }\n");
            sb.append("        barrier(CLK_LOCAL_MEM_FENCE);\n");
            sb.append("        const uint dst_off = stream_meta[0];\n");
            sb.append("        const uint sec_bytes = stream_meta[1];\n");
            sb.append("        if (sec_bytes > 0u) {\n");
            sb.append("            for (uint b = (uint)tid; b < 4096u; b += 256u) {\n");
            sb.append("                out_stream[dst_off + b] = out_voxels[sec_base + (int)b];\n");
            sb.append("            }\n");
            sb.append("        }\n");
            sb.append("    }\n");
        }
        sb.append("}\n");
        final String src = sb.toString();
        final int[] emptySpill = new int[0];
        return new OpenClBackendEmitter.DensityVolumeProgram(
            PACK_KERNEL_NAME,
            src,
            sha256("PACK_U8_V6_COMPACT_STREAM_DR\n" + src, emptySpill),
            emptySpill,
            0,
            0,
            0
        );
    }

    private static @Nullable String buildSingleAuxCallExpr(final String prefixSrc) {
        final String[] types = {
            "static inline long ", "static inline float ", "static inline double ",
            "static long ", "static float ", "static double ",
            "inline long ", "inline float ", "inline double "
        };
        String evalFn = null;
        boolean returnsQ32 = false;
        int bestPos = -1;
        for (final String prefix : types) {
            int pos = 0;
            while ((pos = prefixSrc.indexOf(prefix, pos)) >= 0) {
                final int nameStart = pos + prefix.length();
                final int paren = prefixSrc.indexOf('(', nameStart);
                if (paren > nameStart) {
                    final String candidate = prefixSrc.substring(nameStart, paren).trim();
                    if (candidate.endsWith("_evalDensity") || candidate.equals("evalDensity")) {
                        if (pos > bestPos) {
                            bestPos = pos;
                            evalFn = candidate;
                            returnsQ32 = prefix.contains("long ");
                        }
                    }
                }
                pos = nameStart;
            }
        }
        if (evalFn == null) {
            return null;
        }
        final int sigIdx = prefixSrc.indexOf(evalFn + "(");
        final int sigEnd = sigIdx >= 0 ? prefixSrc.indexOf(')', sigIdx) : -1;
        final boolean acceptsSpill = sigIdx >= 0 && sigEnd > sigIdx
            && prefixSrc.substring(sigIdx, sigEnd).contains("gl_lut_spill");
        final String call = acceptsSpill
            ? evalFn + "(bx, by, bz, gl_lut_spill)"
            : evalFn + "(bx, by, bz)";
        return returnsQ32 ? ("q32_to_f32(" + call + ")") : ("(float)(" + call + ")");
    }

    private static @Nullable String buildCombinerCallExpr(
        final String primaryPrefix,
        final OpenClBackendEmitter.CoarseInterpSpec coarseSpec
    ) {
        final String[] types = {
            "static inline long ", "static inline float ", "static inline double ",
            "static long ", "static float ", "static double ",
            "inline long ", "inline float ", "inline double "
        };
        String evalFn = null;
        boolean returnsQ32 = false;
        int bestPos = -1;
        for (final String prefix : types) {
            int pos = 0;
            while ((pos = primaryPrefix.indexOf(prefix, pos)) >= 0) {
                final int nameStart = pos + prefix.length();
                final int paren = primaryPrefix.indexOf('(', nameStart);
                if (paren > nameStart) {
                    final String candidate = primaryPrefix.substring(nameStart, paren).trim();
                    if (candidate.endsWith("_evalDensity") || candidate.equals("evalDensity")) {
                        if (pos > bestPos) {
                            bestPos = pos;
                            evalFn = candidate;
                            returnsQ32 = prefix.contains("long ");
                        }
                    }
                }
                pos = nameStart;
            }
        }
        if (evalFn == null) {
            return null;
        }
        final int sigIdx = primaryPrefix.indexOf(evalFn + "(");
        final int sigEnd = sigIdx >= 0 ? primaryPrefix.indexOf(')', sigIdx) : -1;
        final boolean acceptsSpill = sigIdx >= 0 && sigEnd > sigIdx
            && primaryPrefix.substring(sigIdx, sigEnd).contains("gl_lut_spill");
        final StringBuilder call = new StringBuilder(evalFn).append("(bx, by, bz");
        for (int k = 0; k < coarseSpec.coarseFunctionNames().size(); k++) {
            call.append(", interp_").append(k);
        }
        if (acceptsSpill) {
            call.append(", gl_lut_spill");
        }
        call.append(')');
        return returnsQ32 ? ("q32_to_f32(" + call + ")") : ("(float)(" + call + ")");
    }

    private static String toUnsignedHex(final long v) {
        return toUnsignedHex(v, false);
    }

    private static String toUnsignedHex(final long v, final boolean hostC) {
        return "0x" + Long.toHexString(v).toUpperCase() + (hostC ? "ULL" : "UL");
    }

    private static String formatFloatLiteral(final double v) {
        if (v >= 1.0e30) {
            return "1.0e30f";
        }
        if (v <= -1.0e30) {
            return "-1.0e30f";
        }
        final float f = (float) v;
        final String s = Float.toString(f);
        return (s.contains(".") || s.contains("E") || s.contains("e")) ? (s + "f") : (s + ".0f");
    }

    private static String sha256(final String source, final int[] spilled) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(source.getBytes(StandardCharsets.UTF_8));
            final byte[] buf = new byte[4];
            for (final int w : spilled) {
                buf[0] = (byte) (w >>> 24);
                buf[1] = (byte) (w >>> 16);
                buf[2] = (byte) (w >>> 8);
                buf[3] = (byte) w;
                md.update(buf);
            }
            final byte[] hash = md.digest();
            final StringBuilder hex = new StringBuilder(hash.length * 2);
            for (final byte b : hash) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
