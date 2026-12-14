package dev.leafcraft.goldleaf.worldgen;

import io.github.dailystruggle.bytecode.transpile.BytecodeConceptIr;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.ConceptOptimizerPass;
import io.github.dailystruggle.bytecode.transpile.CpuSimdCBackendEmitter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproducible generator and seed-independence verifier for the precompiled Vanilla 26.3
 * seed-independent native CPU worldgen bundle ({@code goldleaf-ADR-029} §1.2).
 *
 * <p>Boots Vanilla Overworld, Nether, and End {@link NoiseGeneratorSettings} with
 * {@code dynamicSeedTables = true} across two distinct seeds, asserts byte-for-byte identical
 * seed-independent C source output, and when {@code -Dgoldleaf.generate.vanilla.bundle=true}
 * writes the portable dual-TU C files and 64-bit structural fingerprints into
 * {@code GoldLeaf/folia-server/native/vanilla/}.</p>
 *
 * @governedBy goldleaf-ADR-029, goldleaf-ADR-028
 * @trace S-001, S-004
 */
@DisplayName("Vanilla 26.3 Seed-Independent Native CPU Bundle Generator (goldleaf-ADR-029)")
public final class VanillaWorldgenBundleGenerator {

    private static final ConceptOptimizerPass.OptimizationConfig OPT_CFG =
        new ConceptOptimizerPass.OptimizationConfig(false, true, true, false, true);

    private static HolderLookup.Provider registries;

    /**
     * Loads the exact Vanilla 26.3 server datapack registries and binds static block/fluid tags
     * (including {@code BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP} used by {@code OCEAN_FLOOR_WG}),
     * matching what a live Paper/Folia/GoldLeaf server constructs via {@code WorldLoader}.
     */
    static HolderLookup.Provider loadVanillaWorldRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final var vanillaPack = net.minecraft.server.packs.repository.ServerPacksSource.createVanillaPackSource();
        try (var resources = new net.minecraft.server.packs.resources.MultiPackResourceManager(
            net.minecraft.server.packs.PackType.SERVER_DATA,
            List.of(vanillaPack.fullResources())
        )) {
            final var initialLayers = net.minecraft.server.RegistryLayer.createRegistryAccess();
            final var staticLayerTags = net.minecraft.tags.TagLoader.loadTagsForExistingRegistries(
                resources,
                initialLayers.getLayer(net.minecraft.server.RegistryLayer.STATIC),
                io.papermc.paper.plugin.lifecycle.event.registrar.ReloadableRegistrarEvent.Cause.INITIAL
            );
            staticLayerTags.forEach(net.minecraft.core.Registry.PendingTags::apply);
            final var worldLoadContext = initialLayers.getAccessForLoading(net.minecraft.server.RegistryLayer.WORLD);
            final var worldContextRegistries = net.minecraft.tags.TagLoader.buildUpdatedLookups(worldLoadContext, staticLayerTags);
            return net.minecraft.resources.RegistryDataLoader.load(
                resources,
                worldContextRegistries,
                net.minecraft.resources.RegistryDataLoader.WORLD_REGISTRIES,
                Runnable::run,
                io.papermc.paper.plugin.lifecycle.event.registrar.ReloadableRegistrarEvent.Cause.INITIAL
            ).join();
        }
    }

    @BeforeAll
    static void bootstrap() {
        registries = loadVanillaWorldRegistries();
    }

    private record DimBundle(
        String dimKey,
        String shortTag,
        String prefix,
        String biomeRawC,
        long biomeHash,
        String terrainRawC,
        long terrainHash,
        String surfaceRawC,
        long surfaceHash,
        String aquiferRawC,
        long aquiferHash
    ) {
    }

    public static void main(final String[] args) throws Exception {
        final java.io.PrintStream origErr = System.err;
        try {
            bootstrap();
            final Path outDir = args.length > 0 ? Path.of(args[0]) : Path.of("native", "vanilla");
            generateAndVerify(outDir);
            origErr.println("[VanillaWorldgenBundleGenerator] Generated seed-independent Vanilla bundles into " + outDir);
        } catch (final Throwable t) {
            origErr.println("[VanillaWorldgenBundleGenerator] FAILED: " + t.getClass().getName() + ": " + t.getMessage());
            for (int i = 0; i < Math.min(12, t.getStackTrace().length); i++) {
                origErr.println("    at " + t.getStackTrace()[i]);
            }
            System.exit(1);
        }
    }

    @Test
    @DisplayName("Vanilla Overworld/Nether/End dynamic-seed C bundles are byte-exact across distinct seeds")
    void generateAndVerifySeedIndependentVanillaBundles() throws Exception {
        final String dirProp = System.getProperty("goldleaf.generate.vanilla.bundle.dir");
        final Path outDir = (dirProp != null && !dirProp.isBlank()) ? Path.of(dirProp) : null;
        generateAndVerify(outDir);
    }

    static void generateAndVerify(final Path outDir) throws Exception {
        final var noiseGetter = registries.lookupOrThrow(Registries.NOISE);
        final var noiseSettingsLookup = registries.lookupOrThrow(Registries.NOISE_SETTINGS);
        final var biomeLookup = registries.lookupOrThrow(Registries.BIOME);

        final NoiseGeneratorSettings owSettings = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final NoiseGeneratorSettings neSettings = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.NETHER).value();
        final NoiseGeneratorSettings enSettings = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.END).value();

        final MultiNoiseBiomeSource owBiomes = MultiNoiseBiomeSource.createFromList(
            new MultiNoiseBiomeSourceParameterList(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD, biomeLookup).parameters()
        );
        final MultiNoiseBiomeSource neBiomes = MultiNoiseBiomeSource.createFromList(
            new MultiNoiseBiomeSourceParameterList(MultiNoiseBiomeSourceParameterList.Preset.NETHER, biomeLookup).parameters()
        );
        final TheEndBiomeSource enBiomes = TheEndBiomeSource.create(biomeLookup);

        final Holder<Biome> dummyBiome = biomeLookup.getOrThrow(Biomes.PLAINS);

        final DimBundle owSeed1 = emitDimension(
            "minecraft:overworld", "overworld", "gl_v_ow_",
            owSettings, RandomState.create(noiseGetter, 1001L, owSettings),
            makeWgContext(dummyBiome, -64, 384, owSettings.seaLevel()), owBiomes, owBiomes.possibleBiomes()
        );
        final DimBundle owSeed2 = emitDimension(
            "minecraft:overworld", "overworld", "gl_v_ow_",
            owSettings, RandomState.create(noiseGetter, 9876543210123L, owSettings),
            makeWgContext(dummyBiome, -64, 384, owSettings.seaLevel()), owBiomes, owBiomes.possibleBiomes()
        );
        assertSeedIndependent(owSeed1, owSeed2);

        final DimBundle neSeed1 = emitDimension(
            "minecraft:the_nether", "nether", "gl_v_ne_",
            neSettings, RandomState.create(noiseGetter, 1002L, neSettings),
            makeWgContext(dummyBiome, 0, 128, neSettings.seaLevel()), neBiomes, neBiomes.possibleBiomes()
        );
        final DimBundle neSeed2 = emitDimension(
            "minecraft:the_nether", "nether", "gl_v_ne_",
            neSettings, RandomState.create(noiseGetter, -555123456789L, neSettings),
            makeWgContext(dummyBiome, 0, 128, neSettings.seaLevel()), neBiomes, neBiomes.possibleBiomes()
        );
        assertSeedIndependent(neSeed1, neSeed2);

        final DimBundle enSeed1 = emitDimension(
            "minecraft:the_end", "end", "gl_v_en_",
            enSettings, RandomState.create(noiseGetter, 1003L, enSettings),
            makeWgContext(dummyBiome, 0, 128, enSettings.seaLevel()), null, enBiomes.possibleBiomes()
        );
        final DimBundle enSeed2 = emitDimension(
            "minecraft:the_end", "end", "gl_v_en_",
            enSettings, RandomState.create(noiseGetter, 424242424242L, enSettings),
            makeWgContext(dummyBiome, 0, 128, enSettings.seaLevel()), null, enBiomes.possibleBiomes()
        );
        assertSeedIndependent(enSeed1, enSeed2);

        if (outDir != null) {
            Files.createDirectories(outDir);
            writeBundle(outDir, owSeed1, neSeed1, enSeed1);
        }
    }

    private static void assertSeedIndependent(final DimBundle a, final DimBundle b) {
        if (a.biomeRawC() != null) {
            assertSameLines(a.dimKey() + " biome", a.biomeRawC(), b.biomeRawC());
            assertEquals(a.biomeHash(), b.biomeHash());
        }
        assertSameLines(a.dimKey() + " terrain", a.terrainRawC(), b.terrainRawC());
        assertEquals(a.terrainHash(), b.terrainHash());
        assertSameLines(a.dimKey() + " surface", a.surfaceRawC(), b.surfaceRawC());
        assertEquals(a.surfaceHash(), b.surfaceHash());
        if (a.aquiferRawC() != null) {
            assertSameLines(a.dimKey() + " aquifer", a.aquiferRawC(), b.aquiferRawC());
            assertEquals(a.aquiferHash(), b.aquiferHash());
        } else {
            assertEquals(0L, a.aquiferHash());
            assertEquals(0L, b.aquiferHash());
        }
    }

    private static void assertSameLines(final String label, final String a, final String b) {
        if (a.equals(b)) {
            return;
        }
        final String[] la = a.split("\n", -1);
        final String[] lb = b.split("\n", -1);
        final int n = Math.min(la.length, lb.length);
        for (int i = 0; i < n; i++) {
            if (!la[i].equals(lb[i])) {
                throw new AssertionError(label + " differs at line " + (i + 1) + ":\n  A: " + la[i] + "\n  B: " + lb[i]);
            }
        }
        throw new AssertionError(label + " line count differs: A=" + la.length + " B=" + lb.length);
    }

    private static DimBundle emitDimension(
        final String dimKey,
        final String shortTag,
        final String prefix,
        final NoiseGeneratorSettings settings,
        final RandomState randomState,
        final WorldGenerationContext wgCtx,
        final MultiNoiseBiomeSource multiNoise,
        final Set<Holder<Biome>> possibleBiomes
    ) {
        final CpuSimdCBackendEmitter cEmitter = new CpuSimdCBackendEmitter();
        final ConceptBackendEmitter.EmitOptions emitOpts = ConceptBackendEmitter.EmitOptions.gpuFp64();
        final CpuSimdCBackendEmitter.DynamicSeedConfig dynCfg = new CpuSimdCBackendEmitter.DynamicSeedConfig(true, prefix);
        final DensityFunction.CompileContext compileCtx = randomState.paper$compileContext();
        final NoiseRouter router = settings.noiseRouter();
        final String sanitizedDim = sanitizeDim(dimKey);

        String biomeRawC = null;
        long biomeHash = 0L;
        if (multiNoise != null) {
            final GpuBiomeRTree.FlattenedRTree flattened = GpuBiomeRTree.flatten(multiNoise);
            assertNotNull(flattened, dimKey + " R-Tree must flatten");
            final List<DensityFunction> climate6 = List.of(
                router.temperature(),
                router.vegetation(),
                router.continents(),
                router.erosion(),
                router.depth(),
                router.ridges()
            );
            final DensityFunctionIrLowerer.LoweringResult lowered = DensityFunctionIrLowerer.lowerSharedBiomeClimate6(
                climate6, compileCtx, "gl_cpu_biome_" + sanitizedDim, true, true
            );
            assertTrue(lowered.isSupported() && lowered.module() != null, dimKey + " biome lowering must succeed");
            final BytecodeConceptIr.ConceptModule opt = ConceptOptimizerPass.optimize(
                DensityFunctionIrLowerer.withoutDynamicSeedLuts(lowered.module()), OPT_CFG
            );
            final ConceptBackendEmitter.TranspiledArtifact climateArt =
                cEmitter.emitFusedBiomeClimate6Module(opt, emitOpts, dynCfg);
            biomeRawC = OpenClToCpuC11Adapter.wrapBiomeRTree(climateArt, flattened, dynCfg);
            biomeHash = sha256First64(biomeRawC);
        }

        final DensityFunctionIrLowerer.SplitLoweringResult terrainLowered =
            DensityFunctionIrLowerer.lowerSplitForSectionFill(
                router.finalDensity(), compileCtx, "gl_cpu_terrain_" + sanitizedDim, false, true
            );
        assertTrue(terrainLowered.isSupported() && terrainLowered.module() != null, dimKey + " terrain lowering must succeed");
        final BytecodeConceptIr.ConceptModule terrainOpt = ConceptOptimizerPass.optimize(
            DensityFunctionIrLowerer.withoutDynamicSeedLuts(terrainLowered.module()), OPT_CFG
        );
        final ConceptBackendEmitter.TranspiledArtifact terrainArt =
            cEmitter.emitTerrainU8Module(terrainOpt, terrainLowered.coarseSpec(), emitOpts, dynCfg);
        final String terrainRawC = terrainArt.sourceCode();
        final long terrainHash = sha256First64(terrainRawC);

        final GpuVanillaSurfaceCompiler.CompiledCpuSurfaceProgram surfProg =
            GpuVanillaSurfaceCompiler.compileForCpu(
                settings, randomState, wgCtx, false, possibleBiomes,
                cEmitter, emitOpts, "gl_cpu_surf_" + sanitizedDim, dynCfg
            );
        assertNotNull(surfProg, dimKey + " surface lowering must succeed");
        final String surfaceRawC = surfProg.c11Source();
        final long surfaceHash = sha256First64(surfaceRawC);

        String aquiferRawC = null;
        long aquiferHash = 0L;
        if (settings.aquifers().isPresent()) {
            final GpuCarverAquiferCompiler.CompiledCpuAquiferProgram aqProg =
                GpuCarverAquiferCompiler.compileForCpu(
                    settings, randomState, cEmitter, emitOpts, "gl_cpu_aq_" + sanitizedDim, dynCfg
                );
            assertNotNull(aqProg, dimKey + " aquifer lowering must succeed");
            aquiferRawC = aqProg.c11Source();
            aquiferHash = sha256First64(aquiferRawC);
        }

        return new DimBundle(
            dimKey, shortTag, prefix,
            biomeRawC, biomeHash,
            terrainRawC, terrainHash,
            surfaceRawC, surfaceHash,
            aquiferRawC, aquiferHash
        );
    }

    private static void writeBundle(
        final Path outDir,
        final DimBundle ow,
        final DimBundle ne,
        final DimBundle en
    ) throws Exception {
        writePreparedC(
            outDir.resolve("gl_vanilla_overworld_biome.c"),
            ow.biomeRawC(),
            ow.prefix() + OpenClToCpuC11Adapter.BIOME_RTREE_KERNEL_NAME,
            "gl_v_ow_biome_rtree_chunk",
            ow.prefix() + CpuSimdCBackendEmitter.BIOME_CLIMATE6_KERNEL_NAME
        );
        writePreparedC(
            outDir.resolve("gl_vanilla_overworld_terrain.c"),
            ow.terrainRawC(),
            ow.prefix() + CpuSimdCBackendEmitter.TERRAIN_U8_KERNEL_NAME,
            "gl_v_ow_terrain_u8_chunk",
            null
        );
        writePreparedC(
            outDir.resolve("gl_vanilla_overworld_surface.c"),
            ow.surfaceRawC(),
            ow.prefix() + OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME,
            "gl_v_ow_apply_surface_chunk",
            null
        );
        writePreparedC(
            outDir.resolve("gl_vanilla_overworld_aquifer.c"),
            ow.aquiferRawC(),
            ow.prefix() + GpuCarverAquiferCompiler.CPU_TERRAIN_AQUIFER_KERNEL_NAME,
            "gl_v_ow_apply_aquifer_chunk",
            null
        );

        writePreparedC(
            outDir.resolve("gl_vanilla_nether_biome.c"),
            ne.biomeRawC(),
            ne.prefix() + OpenClToCpuC11Adapter.BIOME_RTREE_KERNEL_NAME,
            "gl_v_ne_biome_rtree_chunk",
            ne.prefix() + CpuSimdCBackendEmitter.BIOME_CLIMATE6_KERNEL_NAME
        );
        writePreparedC(
            outDir.resolve("gl_vanilla_nether_terrain.c"),
            ne.terrainRawC(),
            ne.prefix() + CpuSimdCBackendEmitter.TERRAIN_U8_KERNEL_NAME,
            "gl_v_ne_terrain_u8_chunk",
            null
        );
        writePreparedC(
            outDir.resolve("gl_vanilla_nether_surface.c"),
            ne.surfaceRawC(),
            ne.prefix() + OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME,
            "gl_v_ne_apply_surface_chunk",
            null
        );

        writePreparedC(
            outDir.resolve("gl_vanilla_end_terrain.c"),
            en.terrainRawC(),
            en.prefix() + CpuSimdCBackendEmitter.TERRAIN_U8_KERNEL_NAME,
            "gl_v_en_terrain_u8_chunk",
            null
        );
        writePreparedC(
            outDir.resolve("gl_vanilla_end_surface.c"),
            en.surfaceRawC(),
            en.prefix() + OpenClToCpuC11Adapter.SURFACE_CPU_KERNEL_NAME,
            "gl_v_en_apply_surface_chunk",
            null
        );

        final String hashesH = """
            /* Auto-generated by VanillaWorldgenBundleGenerator (goldleaf-ADR-029). Do not edit manually. */
            #ifndef GOLDLEAF_VANILLA_HASHES_H
            #define GOLDLEAF_VANILLA_HASHES_H

            #include <stdint.h>

            #define GL_VANILLA_HASH_OW_BIOME   %s
            #define GL_VANILLA_HASH_OW_TERRAIN %s
            #define GL_VANILLA_HASH_OW_SURFACE %s
            #define GL_VANILLA_HASH_OW_AQUIFER %s

            #define GL_VANILLA_HASH_NE_BIOME   %s
            #define GL_VANILLA_HASH_NE_TERRAIN %s
            #define GL_VANILLA_HASH_NE_SURFACE %s
            #define GL_VANILLA_HASH_NE_AQUIFER 0ULL

            #define GL_VANILLA_HASH_EN_BIOME   0ULL
            #define GL_VANILLA_HASH_EN_TERRAIN %s
            #define GL_VANILLA_HASH_EN_SURFACE %s
            #define GL_VANILLA_HASH_EN_AQUIFER 0ULL

            #endif /* GOLDLEAF_VANILLA_HASHES_H */
            """.formatted(
            hex64(ow.biomeHash()), hex64(ow.terrainHash()), hex64(ow.surfaceHash()), hex64(ow.aquiferHash()),
            hex64(ne.biomeHash()), hex64(ne.terrainHash()), hex64(ne.surfaceHash()),
            hex64(en.terrainHash()), hex64(en.surfaceHash())
        );
        Files.writeString(outDir.resolve("gl_vanilla_hashes.h"), hashesH, StandardCharsets.UTF_8);

        final String declsH = """
            /* Auto-generated by VanillaWorldgenBundleGenerator (goldleaf-ADR-029). Do not edit manually. */
            #ifndef GOLDLEAF_VANILLA_BUNDLE_DECLS_H
            #define GOLDLEAF_VANILLA_BUNDLE_DECLS_H

            #include <stdint.h>

            #define GL_DECL_BIOME_FN(fn) \\
                int32_t fn(int32_t origin_bx, int32_t origin_by, int32_t origin_bz, int32_t quart_size_y, \\
                           uint8_t* out_biomes, const int32_t* gl_perlin_padj_all, const double* gl_perlin_origins)

            #define GL_DECL_TERRAIN_FN(fn) \\
                int32_t fn(int32_t origin_bx, int32_t origin_by, int32_t origin_bz, int32_t section_count, \\
                           int32_t sea_level, int32_t deep_fluid_y, int32_t default_fluid_is_air, \\
                           uint8_t* out_voxels, const int32_t* gl_perlin_padj_all, const double* gl_perlin_origins)

            #define GL_DECL_TERRAIN_BEARD_FN(fn) \\
                int32_t fn(int32_t origin_bx, int32_t origin_by, int32_t origin_bz, int32_t section_count, \\
                           int32_t sea_level, int32_t deep_fluid_y, int32_t default_fluid_is_air, \\
                           uint8_t* out_voxels, const int32_t* beard_items8, int32_t beard_count, \\
                           const int32_t* gl_perlin_padj_all, const double* gl_perlin_origins)

            #define GL_DECL_SURFACE_FN(fn) \\
                int32_t fn(uint8_t* out_voxels, uint16_t* out_meta, uint8_t* out_chunk_flag, \\
                           int32_t origin_bx, int32_t origin_by, int32_t origin_bz, \\
                           const uint8_t* chunk_biomes, const float* prelim_corners4, \\
                           int32_t section_count, int32_t min_block_y, int64_t biome_zoom_seed, \\
                           uint16_t* out_heightmaps, \\
                           const int32_t* gl_perlin_padj_all, const double* gl_perlin_origins, \\
                           const uint8_t* gl_clay_bands, const uint64_t* gl_rng_seeds, \\
                           int32_t generate_flat_bedrock)

            #define GL_DECL_AQUIFER_FN(fn) \\
                int32_t fn(uint8_t* out_voxels, \\
                           int32_t origin_bx, int32_t origin_by, int32_t origin_bz, \\
                           int32_t section_count, int32_t sea_level, int32_t deep_fluid_y, int32_t default_fluid_is_air, \\
                           uint64_t aq_seed_lo, uint64_t aq_seed_hi, \\
                           uint32_t* out_fluid_events, int32_t max_fluid_events, int32_t* out_fluid_event_count, \\
                           const int32_t* gl_perlin_padj_all, const double* gl_perlin_origins)

            GL_DECL_BIOME_FN(gl_v_ow_biome_rtree_chunk_scalar);
            GL_DECL_TERRAIN_FN(gl_v_ow_terrain_u8_chunk_scalar);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ow_terrain_u8_chunk_beard_scalar);
            GL_DECL_SURFACE_FN(gl_v_ow_apply_surface_chunk_scalar);
            GL_DECL_AQUIFER_FN(gl_v_ow_apply_aquifer_chunk_scalar);

            GL_DECL_BIOME_FN(gl_v_ne_biome_rtree_chunk_scalar);
            GL_DECL_TERRAIN_FN(gl_v_ne_terrain_u8_chunk_scalar);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ne_terrain_u8_chunk_beard_scalar);
            GL_DECL_SURFACE_FN(gl_v_ne_apply_surface_chunk_scalar);

            GL_DECL_TERRAIN_FN(gl_v_en_terrain_u8_chunk_scalar);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_en_terrain_u8_chunk_beard_scalar);
            GL_DECL_SURFACE_FN(gl_v_en_apply_surface_chunk_scalar);

            #if defined(__x86_64__) || defined(_M_X64)
            GL_DECL_BIOME_FN(gl_v_ow_biome_rtree_chunk_avx2);
            GL_DECL_TERRAIN_FN(gl_v_ow_terrain_u8_chunk_avx2);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ow_terrain_u8_chunk_beard_avx2);
            GL_DECL_SURFACE_FN(gl_v_ow_apply_surface_chunk_avx2);
            GL_DECL_AQUIFER_FN(gl_v_ow_apply_aquifer_chunk_avx2);

            GL_DECL_BIOME_FN(gl_v_ne_biome_rtree_chunk_avx2);
            GL_DECL_TERRAIN_FN(gl_v_ne_terrain_u8_chunk_avx2);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ne_terrain_u8_chunk_beard_avx2);
            GL_DECL_SURFACE_FN(gl_v_ne_apply_surface_chunk_avx2);

            GL_DECL_TERRAIN_FN(gl_v_en_terrain_u8_chunk_avx2);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_en_terrain_u8_chunk_beard_avx2);
            GL_DECL_SURFACE_FN(gl_v_en_apply_surface_chunk_avx2);

            GL_DECL_BIOME_FN(gl_v_ow_biome_rtree_chunk_avx512);
            GL_DECL_TERRAIN_FN(gl_v_ow_terrain_u8_chunk_avx512);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ow_terrain_u8_chunk_beard_avx512);
            GL_DECL_SURFACE_FN(gl_v_ow_apply_surface_chunk_avx512);
            GL_DECL_AQUIFER_FN(gl_v_ow_apply_aquifer_chunk_avx512);

            GL_DECL_BIOME_FN(gl_v_ne_biome_rtree_chunk_avx512);
            GL_DECL_TERRAIN_FN(gl_v_ne_terrain_u8_chunk_avx512);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ne_terrain_u8_chunk_beard_avx512);
            GL_DECL_SURFACE_FN(gl_v_ne_apply_surface_chunk_avx512);

            GL_DECL_TERRAIN_FN(gl_v_en_terrain_u8_chunk_avx512);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_en_terrain_u8_chunk_beard_avx512);
            GL_DECL_SURFACE_FN(gl_v_en_apply_surface_chunk_avx512);
            #elif defined(__aarch64__) || defined(_M_ARM64)
            GL_DECL_BIOME_FN(gl_v_ow_biome_rtree_chunk_neon);
            GL_DECL_TERRAIN_FN(gl_v_ow_terrain_u8_chunk_neon);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ow_terrain_u8_chunk_beard_neon);
            GL_DECL_SURFACE_FN(gl_v_ow_apply_surface_chunk_neon);
            GL_DECL_AQUIFER_FN(gl_v_ow_apply_aquifer_chunk_neon);

            GL_DECL_BIOME_FN(gl_v_ne_biome_rtree_chunk_neon);
            GL_DECL_TERRAIN_FN(gl_v_ne_terrain_u8_chunk_neon);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_ne_terrain_u8_chunk_beard_neon);
            GL_DECL_SURFACE_FN(gl_v_ne_apply_surface_chunk_neon);

            GL_DECL_TERRAIN_FN(gl_v_en_terrain_u8_chunk_neon);
            GL_DECL_TERRAIN_BEARD_FN(gl_v_en_terrain_u8_chunk_beard_neon);
            GL_DECL_SURFACE_FN(gl_v_en_apply_surface_chunk_neon);
            #endif

            #endif /* GOLDLEAF_VANILLA_BUNDLE_DECLS_H */
            """;
        Files.writeString(outDir.resolve("gl_vanilla_bundle_decls.h"), declsH, StandardCharsets.UTF_8);
    }

    /**
     * Converts a standalone emitted C module into a dual-TU (scalar + AVX2) internal object file
     * by making auxiliary exported functions {@code static} and suffixing the main entrypoint with
     * {@code GL_VANILLA_ISA_SUFFIX} ({@code _scalar} or {@code _avx2}).
     */
    private static void writePreparedC(
        final Path path,
        final String rawC,
        final String rawEntryName,
        final String canonicalBaseName,
        final String internalHelperExportName
    ) throws Exception {
        String s = rawC;
        // Remove standalone ABI version export so multiple TUs link cleanly into libgoldleaf_worldgen_vanilla.
        s = s.replace(
            "GL_EXPORT int32_t goldleaf_worldgen_abi_version(void) {\n    return 1;\n}\n",
            ""
        );
        if (internalHelperExportName != null) {
            s = s.replace(
                "GL_EXPORT int32_t " + internalHelperExportName + "(",
                "static int32_t " + internalHelperExportName + "("
            );
        }
        final String beardTargetDecl = "GL_EXPORT int32_t " + rawEntryName + "_beard(";
        if (s.contains(beardTargetDecl)) {
            s = s.replace(beardTargetDecl, "int32_t GL_VANILLA_FN(" + canonicalBaseName + "_beard)(");
        }
        final String targetDecl = "GL_EXPORT int32_t " + rawEntryName + "(";
        assertTrue(s.contains(targetDecl), "Expected entrypoint declaration '" + targetDecl + "' in " + path.getFileName());
        s = s.replace(targetDecl, "int32_t GL_VANILLA_FN(" + canonicalBaseName + ")(");

        final String header = """
            /* Auto-generated seed-independent Vanilla 26.3 kernel (goldleaf-ADR-029). */
            #ifndef GL_VANILLA_ISA_SUFFIX
            #define GL_VANILLA_ISA_SUFFIX _scalar
            #endif
            #define GL_VANILLA_CAT2(a, b) a##b
            #define GL_VANILLA_CAT(a, b) GL_VANILLA_CAT2(a, b)
            #define GL_VANILLA_FN(name) GL_VANILLA_CAT(name, GL_VANILLA_ISA_SUFFIX)

            """;
        Files.writeString(path, header + s, StandardCharsets.UTF_8);
    }

    private static WorldGenerationContext makeWgContext(
        final Holder<Biome> dummyBiome,
        final int minY,
        final int height,
        final int seaLevel
    ) {
        return new WorldGenerationContext(
            new FlatLevelSource(new FlatLevelGeneratorSettings(Optional.empty(), dummyBiome, List.of())),
            LevelHeightAccessor.create(minY, height)
        ) {
            @Override
            public int getMinGenY() {
                return minY;
            }

            @Override
            public int getGenDepth() {
                return height;
            }

            @Override
            public int seaLevel() {
                return seaLevel;
            }
        };
    }

    private static String sanitizeDim(final String dimId) {
        final StringBuilder sb = new StringBuilder(dimId.length());
        for (int i = 0; i < dimId.length(); i++) {
            final char ch = dimId.charAt(i);
            sb.append(Character.isLetterOrDigit(ch) ? ch : '_');
        }
        return sb.toString();
    }

    private static long sha256First64(final String text) {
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

    private static String hex64(final long v) {
        return "0x" + String.format("%016X", v) + "ULL";
    }
}
