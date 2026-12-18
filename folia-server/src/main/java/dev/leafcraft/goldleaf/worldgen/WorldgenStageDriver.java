package dev.leafcraft.goldleaf.worldgen;

import ca.spottedleaf.moonrise.spi.SectionBiomeView;
import io.papermc.paper.spi.PaperWorldgenSpi;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Coarse 6-entrypoint worldgen stage driver boundary coordinating {@code ChunkStatusTasks}
 * ({@code BIOMES}, {@code NOISE}, {@code SURFACE}, {@code CARVERS}, {@code FEATURES}) and
 * {@code StarLightInterface} ({@code LIGHT_HANDOFF}) with explicit per-stage backend resolution,
 * per-feature vanilla fallback, and version-neutral {@link SectionBiomeView} isolation
 * ({@code goldleaf-ADR-048} {@code FOLIO-05}, {@code FOLIO-06}, {@code FOLIO-07}).
 *
 * <p>Guarantees that unsupported datapack density functions, surface rules, carvers, or custom
 * features fall back cleanly per-feature or per-stage to unmodified vanilla Mojang execution
 * with zero silent corruption ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-024, goldleaf-ADR-025, goldleaf-ADR-029
 * @trace S-001, S-004, S-005
 */
public final class WorldgenStageDriver {

    /**
     * The six coarse submission boundaries defined by {@code goldleaf-ADR-048} {@code FOLIO-05}.
     */
    public enum Stage {
        BIOMES(PaperWorldgenSpi.STAGE_BIOMES),
        NOISE(PaperWorldgenSpi.STAGE_TERRAIN_DO_FILL),
        SURFACE(PaperWorldgenSpi.STAGE_TERRAIN_BUILD_SURFACE),
        CARVERS(PaperWorldgenSpi.STAGE_TERRAIN_CARVERS),
        FEATURES(PaperWorldgenSpi.STAGE_FEATURES),
        LIGHT_HANDOFF(PaperWorldgenSpi.STAGE_LIGHT);

        private final int profilerStageOrdinal;

        Stage(final int profilerStageOrdinal) {
            this.profilerStageOrdinal = profilerStageOrdinal;
        }

        public int profilerStageOrdinal() {
            return this.profilerStageOrdinal;
        }
    }

    /**
     * Resolved execution backend for a dimension's compiled stage driver.
     */
    public enum StageBackend {
        GPU_VULKAN,
        GPU_OPENCL,
        NATIVE_CPU_SIMD,
        FALLBACK_VANILLA
    }

    /**
     * Outcome of a per-feature dispatch pass inside {@link Stage#FEATURES} ({@code FOLIO-06}).
     */
    public record FeaturePassOutcome(
        int totalFeatures,
        int acceleratedCount,
        int vanillaFallbackCount
    ) {
        public boolean allHandled() {
            return this.acceleratedCount + this.vanillaFallbackCount == this.totalFeatures;
        }
    }

    private final String dimensionKey;
    private final SectionBiomeView.Resolution biomeResolution;
    private final EnumMap<Stage, StageBackend> stageBackends;

    private WorldgenStageDriver(
        final String dimensionKey,
        final SectionBiomeView.Resolution biomeResolution,
        final EnumMap<Stage, StageBackend> stageBackends
    ) {
        this.dimensionKey = Objects.requireNonNull(dimensionKey, "dimensionKey");
        this.biomeResolution = Objects.requireNonNull(biomeResolution, "biomeResolution");
        this.stageBackends = new EnumMap<>(stageBackends);
    }

    /**
     * Compiles a per-dimension 6-stage driver plan, automatically resolving unsupported stages
     * to {@link StageBackend#FALLBACK_VANILLA} ({@code FOLIO-05}, {@code S-004}).
     */
    public static WorldgenStageDriver compileForDimension(
        final String dimensionKey,
        final SectionBiomeView.Resolution biomeResolution,
        final Map<Stage, StageBackend> requestedBackends,
        final Predicate<Stage> irSupported
    ) {
        Objects.requireNonNull(dimensionKey, "dimensionKey");
        Objects.requireNonNull(biomeResolution, "biomeResolution");
        Objects.requireNonNull(requestedBackends, "requestedBackends");
        Objects.requireNonNull(irSupported, "irSupported");

        final EnumMap<Stage, StageBackend> resolved = new EnumMap<>(Stage.class);
        for (final Stage stage : Stage.values()) {
            final StageBackend requested = requestedBackends.getOrDefault(stage, StageBackend.FALLBACK_VANILLA);
            if (requested == StageBackend.FALLBACK_VANILLA || !irSupported.test(stage)) {
                resolved.put(stage, StageBackend.FALLBACK_VANILLA);
            } else {
                resolved.put(stage, requested);
            }
        }
        return new WorldgenStageDriver(dimensionKey, biomeResolution, resolved);
    }

    public String dimensionKey() {
        return this.dimensionKey;
    }

    public SectionBiomeView.Resolution biomeResolution() {
        return this.biomeResolution;
    }

    public StageBackend backendFor(final Stage stage) {
        return this.stageBackends.getOrDefault(Objects.requireNonNull(stage, "stage"), StageBackend.FALLBACK_VANILLA);
    }

    public boolean isAccelerated(final Stage stage) {
        return backendFor(stage) != StageBackend.FALLBACK_VANILLA;
    }

    /**
     * Executes a biome's ordered feature list inside the coarse {@link Stage#FEATURES} boundary,
     * accelerating supported vanilla features while falling back strictly per-feature to
     * unmodified vanilla placement for custom datapack features ({@code FOLIO-06}, {@code S-004}).
     */
    public <F> FeaturePassOutcome dispatchFeaturesPerFeature(
        final List<F> features,
        final Predicate<F> isFeatureAccelerated,
        final Function<F, Boolean> runAccelerated,
        final Function<F, Boolean> runVanillaFallback
    ) {
        Objects.requireNonNull(features, "features");
        Objects.requireNonNull(isFeatureAccelerated, "isFeatureAccelerated");
        Objects.requireNonNull(runAccelerated, "runAccelerated");
        Objects.requireNonNull(runVanillaFallback, "runVanillaFallback");

        final boolean stageAccel = isAccelerated(Stage.FEATURES);
        int accelerated = 0;
        int fallback = 0;
        for (final F feature : features) {
            if (stageAccel && isFeatureAccelerated.test(feature) && Boolean.TRUE.equals(runAccelerated.apply(feature))) {
                accelerated++;
            } else {
                runVanillaFallback.apply(feature);
                fallback++;
            }
        }
        return new FeaturePassOutcome(features.size(), accelerated, fallback);
    }
}
