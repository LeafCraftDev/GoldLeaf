package dev.leafcraft.goldleaf.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.spi.SectionBiomeView;
import dev.leafcraft.goldleaf.worldgen.WorldgenStageDriver.FeaturePassOutcome;
import dev.leafcraft.goldleaf.worldgen.WorldgenStageDriver.Stage;
import dev.leafcraft.goldleaf.worldgen.WorldgenStageDriver.StageBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Gate 3A verification for the 6-entrypoint coarse {@link WorldgenStageDriver} boundary,
 * automatic {@code FALLBACK_VANILLA} on unsupported datapack stages, per-feature vanilla fallback
 * inside {@code FEATURES}, and {@code MC 26.3 / 26.4} biome-resolution neutrality
 * ({@code goldleaf-ADR-048} {@code FOLIO-05..07}, {@code S-004}).
 */
final class WorldgenStageDriverParityTest {

    @Test
    void compilesSixCoarseStagesAndFallsBackCleanlyOnUnsupportedDatapackConstructs() {
        final Map<Stage, StageBackend> requested = Map.of(
            Stage.BIOMES, StageBackend.NATIVE_CPU_SIMD,
            Stage.NOISE, StageBackend.GPU_OPENCL,
            Stage.SURFACE, StageBackend.GPU_OPENCL,
            Stage.CARVERS, StageBackend.NATIVE_CPU_SIMD,
            Stage.FEATURES, StageBackend.NATIVE_CPU_SIMD,
            Stage.LIGHT_HANDOFF, StageBackend.GPU_VULKAN
        );

        // Custom datapack where SURFACE and CARVERS use unsupported custom IR nodes -> fall back cleanly
        final WorldgenStageDriver driver = WorldgenStageDriver.compileForDimension(
            "custom:sky_islands",
            SectionBiomeView.Resolution.BLOCK_16X16X16,
            requested,
            stage -> stage != Stage.SURFACE && stage != Stage.CARVERS
        );

        assertEquals("custom:sky_islands", driver.dimensionKey());
        assertEquals(SectionBiomeView.Resolution.BLOCK_16X16X16, driver.biomeResolution());
        assertEquals(StageBackend.NATIVE_CPU_SIMD, driver.backendFor(Stage.BIOMES));
        assertEquals(StageBackend.GPU_OPENCL, driver.backendFor(Stage.NOISE));
        assertEquals(StageBackend.FALLBACK_VANILLA, driver.backendFor(Stage.SURFACE));
        assertEquals(StageBackend.FALLBACK_VANILLA, driver.backendFor(Stage.CARVERS));
        assertEquals(StageBackend.NATIVE_CPU_SIMD, driver.backendFor(Stage.FEATURES));
        assertEquals(StageBackend.GPU_VULKAN, driver.backendFor(Stage.LIGHT_HANDOFF));
        assertFalse(driver.isAccelerated(Stage.SURFACE));
        assertTrue(driver.isAccelerated(Stage.FEATURES));
    }

    @Test
    void featuresStageAcceleratesVanillaFeaturesAndFallsBackPerFeatureForCustomDatapacks() {
        final WorldgenStageDriver driver = WorldgenStageDriver.compileForDimension(
            "minecraft:overworld",
            SectionBiomeView.Resolution.QUART_4X4X4,
            Map.of(Stage.FEATURES, StageBackend.NATIVE_CPU_SIMD),
            stage -> true
        );

        final List<String> placedOrder = new ArrayList<>();
        final List<String> features = List.of(
            "minecraft:ore_iron",
            "datapack:custom_crystal_spire",
            "minecraft:ore_diamond",
            "datapack:custom_ruined_arch"
        );

        final FeaturePassOutcome outcome = driver.dispatchFeaturesPerFeature(
            features,
            name -> name.startsWith("minecraft:ore_"),
            name -> {
                placedOrder.add("ACCEL:" + name);
                return true;
            },
            name -> {
                placedOrder.add("VANILLA:" + name);
                return true;
            }
        );

        assertTrue(outcome.allHandled());
        assertEquals(4, outcome.totalFeatures());
        assertEquals(2, outcome.acceleratedCount());
        assertEquals(2, outcome.vanillaFallbackCount());
        assertEquals(
            List.of(
                "ACCEL:minecraft:ore_iron",
                "VANILLA:datapack:custom_crystal_spire",
                "ACCEL:minecraft:ore_diamond",
                "VANILLA:datapack:custom_ruined_arch"
            ),
            placedOrder,
            "Per-feature dispatch must preserve deterministic vanilla feature placement order"
        );
    }
}
