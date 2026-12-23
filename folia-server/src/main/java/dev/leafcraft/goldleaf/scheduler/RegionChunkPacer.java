package dev.leafcraft.goldleaf.scheduler;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.leaf.predict.AimdLimiter;
import net.leaf.predict.BudgetPacer;
import net.leaf.predict.EwmaEstimator;
import net.leaf.predict.WaterFillingAllocator;

/**
 * Region-owned closed-loop chunk pacer backed by {@code api/predict-api}
 * ({@code goldleaf-ADR-033}).
 *
 * <p>Owned exclusively by a single Folia {@code TickRegions.TickRegionData} instance and mutated/read
 * only on that region's tick thread ({@code F-001}..{@code F-003}), eliminating lock contention and
 * map-lookup overhead. Healthy regions below {@code targetMsptMs} remain at {@code aimdScale == 1.0}
 * with zero throttling and zero water-filling allocations.</p>
 *
 * @governedBy goldleaf-ADR-033, goldleaf-ADR-001, goldleaf-ADR-002, goldleaf-ADR-012, goldleaf-ADR-020
 * @trace S-001, S-002, S-004, S-005
 */
public final class RegionChunkPacer {

    public static final double DEFAULT_TARGET_MSPT_MS = 38.0D;
    public static final double DEFAULT_MIN_SCALE = 0.15D;
    public static final int DEFAULT_BASE_TICKING_PROMOTIONS = 8;
    public static final int DEFAULT_MIN_TICKING_PROMOTIONS = 1;
    public static final double DEFAULT_DRAIN_SAFETY_MULTIPLIER = 1.10D;
    public static final double DEFAULT_GEN_MSPT_SOFT_THRESHOLD_MS = 30.0D;
    public static final double DEFAULT_GEN_MSPT_HARD_THRESHOLD_MS = 42.0D;
    public static final double MIN_GEN_MSPT_SOFT_SCALE = 0.02D;
    public static final double DEFAULT_OFFHEAP_SLAB_PENDING_GEN_SOFT_OCCUPANCY = 0.65D;
    public static final int DEFAULT_OFFHEAP_MAX_PENDING_GEN_SOFT = 256;
    public static final int DEFAULT_OFFHEAP_MAX_PENDING_GEN_TIGHT = 64;
    public static final double DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY = 0.75D;
    public static final double DEFAULT_OFFHEAP_SLAB_GEN_HARD_OCCUPANCY = 0.85D;
    public static final double DEFAULT_OFFHEAP_SLAB_LOAD_SOFT_OCCUPANCY = 0.82D;
    public static final double DEFAULT_OFFHEAP_SLAB_LOAD_HARD_OCCUPANCY = 0.90D;

    /**
     * Per-region fresh chunk-generation budget computed strictly from the owning region's AIMD
     * scale and EWMA MSPT ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-012}).
     */
    public record RegionGenBudget(int totalBudget, int minPerPlayer) {
    }

    static final double AIMD_CUT_FACTOR = 0.75D;
    static final double AIMD_RECOVERY_FRACTION_PER_WINDOW = 0.20D;
    static final double AIMD_DEADBAND_FRACTION = 0.05D;
    static final long AIMD_CUT_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(250L);
    static final long AIMD_RECOVERY_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(1_000L);
    static final long AIMD_RECOVERY_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(2_000L);
    static final long INITIAL_CHUNK_TASK_EWMA_NANOS = TimeUnit.MICROSECONDS.toNanos(500L);

    /**
     * Immutable fail-closed configuration snapshot for {@link RegionChunkPacer}.
     */
    public record Config(
        boolean enabled,
        double targetMsptMs,
        double minScale,
        int baseTickingPromotionsPerPlayer,
        int minTickingPromotionsPerPlayer,
        double drainSafetyMultiplier
    ) {
        public Config {
            targetMsptMs = clampDouble(targetMsptMs, 15.0D, 48.0D, DEFAULT_TARGET_MSPT_MS);
            minScale = clampDouble(minScale, 0.05D, 1.0D, DEFAULT_MIN_SCALE);
            baseTickingPromotionsPerPlayer = clampInt(baseTickingPromotionsPerPlayer, 1, 64);
            minTickingPromotionsPerPlayer = Math.min(
                baseTickingPromotionsPerPlayer,
                clampInt(minTickingPromotionsPerPlayer, 1, 16)
            );
            drainSafetyMultiplier = clampDouble(drainSafetyMultiplier, 1.0D, 2.0D, DEFAULT_DRAIN_SAFETY_MULTIPLIER);
        }

        public static Config defaults() {
            return new Config(
                true,
                DEFAULT_TARGET_MSPT_MS,
                DEFAULT_MIN_SCALE,
                DEFAULT_BASE_TICKING_PROMOTIONS,
                DEFAULT_MIN_TICKING_PROMOTIONS,
                DEFAULT_DRAIN_SAFETY_MULTIPLIER
            );
        }

        public static Config fromGoldLeafConfig() {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            if (cfg == null || cfg.threading == null) {
                return defaults();
            }
            final GoldLeafConfig.Threading t = cfg.threading;
            return new Config(
                t.regionChunkPacerEnabled,
                t.regionPacerTargetMsptMs,
                t.regionPacerMinScale,
                t.regionPacerBaseTickingPromotions,
                t.regionPacerMinTickingPromotions,
                DEFAULT_DRAIN_SAFETY_MULTIPLIER
            );
        }
    }

    private static final double REGION_EWMA_ALPHA = 0.10D;
    private static final double SPIKE_ENVELOPE_ALPHA_UP = 0.35D;
    private static final double SPIKE_ENVELOPE_ALPHA_DOWN = 0.08D;
    private static final double CHUNK_DRAIN_EWMA_ALPHA = 0.125D;
    private static final double CHUNK_DRAIN_STDDEV_MULTIPLIER = 1.0D;

    private final Supplier<Config> configSupplier;
    private AimdLimiter aimdLimiter;
    private BudgetPacer chunkDrainPacer;
    private DynamicSimulationDistanceController dynamicSimController;
    private ChunkFarmPinEvaluator farmPinEvaluator;
    private final RegionGracefulDegradationController degradationController = new RegionGracefulDegradationController();
    private final dev.leafcraft.goldleaf.network.RegionBandwidthLimiter bandwidthLimiter =
        new dev.leafcraft.goldleaf.network.RegionBandwidthLimiter();
    private double regionEwmaMsptMs = Double.NaN;
    private double regionSpikeEnvelopeMsptMs = Double.NaN;
    private long currentTickStartNanos = Long.MIN_VALUE;

    public RegionChunkPacer() {
        this(Config::fromGoldLeafConfig);
    }

    public RegionChunkPacer(final Config config) {
        this(() -> Objects.requireNonNull(config, "config"));
    }

    public RegionChunkPacer(final Supplier<Config> configSupplier) {
        this(
            configSupplier,
            1.0D,
            INITIAL_CHUNK_TASK_EWMA_NANOS,
            new DynamicSimulationDistanceController(RegionChunkPacer::dynamicSimConfigFromGoldLeaf),
            new ChunkFarmPinEvaluator(RegionChunkPacer::farmPinConfigFromGoldLeaf),
            Double.NaN,
            Double.NaN
        );
    }

    private RegionChunkPacer(
        final Supplier<Config> configSupplier,
        final double initialScale,
        final long initialChunkTaskNanos,
        final DynamicSimulationDistanceController dynamicSimController,
        final ChunkFarmPinEvaluator farmPinEvaluator,
        final double initialRegionEwmaMsptMs,
        final double initialSpikeEnvelopeMsptMs
    ) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        final Config cfg = currentConfig();
        this.aimdLimiter = createAimdLimiter(cfg.minScale(), initialScale);
        this.chunkDrainPacer = BudgetPacer.ofEstimator(
            EwmaEstimator.ofAlpha(CHUNK_DRAIN_EWMA_ALPHA, (double) Math.max(1L, initialChunkTaskNanos)),
            cfg.drainSafetyMultiplier(),
            CHUNK_DRAIN_STDDEV_MULTIPLIER
        );
        this.dynamicSimController = Objects.requireNonNull(dynamicSimController, "dynamicSimController");
        this.farmPinEvaluator = Objects.requireNonNull(farmPinEvaluator, "farmPinEvaluator");
        this.regionEwmaMsptMs = initialRegionEwmaMsptMs;
        this.regionSpikeEnvelopeMsptMs = initialSpikeEnvelopeMsptMs;
    }

    private static DynamicSimulationDistanceController.Config dynamicSimConfigFromGoldLeaf() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.threading == null) {
            return DynamicSimulationDistanceController.Config.defaults();
        }
        final GoldLeafConfig.Threading t = cfg.threading;
        return new DynamicSimulationDistanceController.Config(
            t.dynamicSimulationDistanceEnabled,
            Math.max(2, t.dynamicSimMinDistance),
            clampDouble(t.dynamicSimPressureMsptMs, 15.0D, 48.0D, DynamicSimulationDistanceController.DEFAULT_PRESSURE_MSPT_MS),
            clampDouble(t.dynamicSimHeapTriggerRatio, 0.05D, 1.0D, DynamicSimulationDistanceController.DEFAULT_HEAP_TRIGGER_RATIO),
            clampDouble(t.dynamicSimSlabTriggerRatio, 0.05D, 1.0D, DynamicSimulationDistanceController.DEFAULT_SLAB_TRIGGER_RATIO),
            Math.max(1, t.dynamicSimStepDownHoldTicks),
            Math.max(1, t.dynamicSimStepUpCalmTicks)
        );
    }

    private static ChunkFarmPinEvaluator.Config farmPinConfigFromGoldLeaf() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.threading == null) {
            return ChunkFarmPinEvaluator.Config.defaults();
        }
        final GoldLeafConfig.Threading t = cfg.threading;
        return new ChunkFarmPinEvaluator.Config(
            t.dynamicSimPinContraptions,
            ChunkFarmPinEvaluator.DEFAULT_MIN_SCHEDULED_BLOCK_TICKS,
            ChunkFarmPinEvaluator.DEFAULT_MIN_ACTIVE_BLOCK_ENTITIES,
            ChunkFarmPinEvaluator.DEFAULT_MIN_MECHANICAL_OPS_PER_TICK,
            ChunkFarmPinEvaluator.DEFAULT_MIN_ACTIVE_SAMPLES,
            ChunkFarmPinEvaluator.DEFAULT_QUALIFICATION_WINDOW_TICKS,
            ChunkFarmPinEvaluator.DEFAULT_PIN_GRACE_TICKS,
            ChunkFarmPinEvaluator.DEFAULT_MAX_SCHEDULED_TICKS_BEFORE_UNPIN,
            ChunkFarmPinEvaluator.DEFAULT_MAX_MECHANICAL_OPS_PER_TICK,
            clampDouble(t.dynamicSimPinEmergencyMsptMs, 1.0D, 250.0D, ChunkFarmPinEvaluator.DEFAULT_EMERGENCY_OVERRIDE_MSPT_MS),
            Math.max(1, t.dynamicSimMaxPinnedChunks)
        );
    }

    private static AimdLimiter createAimdLimiter(final double minScale, final double initialScale) {
        return new AimdLimiter(
            minScale,
            1.0D,
            Math.max(minScale, Math.min(1.0D, initialScale)),
            AIMD_CUT_FACTOR,
            AIMD_RECOVERY_FRACTION_PER_WINDOW,
            AIMD_DEADBAND_FRACTION,
            AIMD_CUT_COOLDOWN_NANOS,
            AIMD_RECOVERY_WAIT_NANOS,
            AIMD_RECOVERY_WINDOW_NANOS
        );
    }

    public Config currentConfig() {
        final Config cfg = this.configSupplier.get();
        return cfg != null ? cfg : Config.defaults();
    }

    /**
     * Records the start timestamp of the currently executing region tick.
     */
    public void onTickStart(final long tickStartNanos) {
        this.currentTickStartNanos = tickStartNanos;
    }

    public long currentTickStartNanos() {
        return this.currentTickStartNanos;
    }

    /**
     * Feeds the completed region tick duration into the per-region {@link AimdLimiter}.
     */
    public void onTickEnd(final long tickDurationNanos, final long nowNanos) {
        final double tickMs = Math.max(0.0D, (double) tickDurationNanos / 1_000_000.0D);
        if (!Double.isFinite(this.regionEwmaMsptMs)) {
            this.regionEwmaMsptMs = tickMs;
        } else {
            this.regionEwmaMsptMs += REGION_EWMA_ALPHA * (tickMs - this.regionEwmaMsptMs);
        }
        if (!Double.isFinite(this.regionSpikeEnvelopeMsptMs)) {
            this.regionSpikeEnvelopeMsptMs = tickMs;
        } else {
            final double envAlpha = tickMs > this.regionSpikeEnvelopeMsptMs
                ? SPIKE_ENVELOPE_ALPHA_UP
                : SPIKE_ENVELOPE_ALPHA_DOWN;
            this.regionSpikeEnvelopeMsptMs += envAlpha * (tickMs - this.regionSpikeEnvelopeMsptMs);
        }
        this.degradationController.observeRegionMspt(this.regionEwmaMsptMs);
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return;
        }
        if (Math.abs(this.aimdLimiter.floor() - cfg.minScale()) > 1e-9D) {
            this.aimdLimiter.updateBounds(cfg.minScale(), 1.0D);
        }
        final double targetMs = cfg.targetMsptMs();
        final double breachSeverity = tickMs <= targetMs
            ? 0.0D
            : Math.min(2.0D, (tickMs - targetMs) / Math.max(1.0D, 50.0D - targetMs));
        this.aimdLimiter.evaluateGraded(1.0D, breachSeverity, 0L, false, false, nowNanos);
    }

    public double regionEwmaMsptMs() {
        return Double.isFinite(this.regionEwmaMsptMs) ? this.regionEwmaMsptMs : 0.0D;
    }

    public double regionSpikeEnvelopeMsptMs() {
        return Double.isFinite(this.regionSpikeEnvelopeMsptMs) ? this.regionSpikeEnvelopeMsptMs : 0.0D;
    }

    public double effectiveRegionMsptMs() {
        return Math.max(regionEwmaMsptMs(), regionSpikeEnvelopeMsptMs());
    }

    public DynamicSimulationDistanceController dynamicSimController() {
        return this.dynamicSimController;
    }

    public ChunkFarmPinEvaluator farmPinEvaluator() {
        return this.farmPinEvaluator;
    }

    public RegionGracefulDegradationController degradationController() {
        return this.degradationController;
    }

    public dev.leafcraft.goldleaf.network.RegionBandwidthLimiter bandwidthLimiter() {
        return this.bandwidthLimiter;
    }

    public int sampleEffectiveSimulationDistance(
        final int configuredMaxSim,
        final double heapUsedRatio,
        final double slabUsedRatio
    ) {
        return this.dynamicSimController.tickRegionSample(
            configuredMaxSim,
            regionEwmaMsptMs(),
            heapUsedRatio,
            slabUsedRatio
        );
    }

    /**
     * Returns the currently active dynamic simulation distance without advancing hysteresis streaks,
     * for read-only callers such as player movement updates ({@code goldleaf-ADR-038}).
     */
    public int currentEffectiveSimulationDistance(final int configuredMaxSim) {
        return this.dynamicSimController.currentEffectiveSimulationDistance(configuredMaxSim);
    }

    /**
     * Returns the current published AIMD scale in {@code [minScale, 1.0]} ({@code 1.0} when healthy or disabled).
     */
    public double aimdScale() {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return 1.0D;
        }
        return this.aimdLimiter.publishedValue();
    }

    /**
     * Returns {@code true} when pacing is enabled and the region's AIMD scale has been reduced below {@code 1.0}.
     */
    public boolean isPacingActive() {
        final Config cfg = currentConfig();
        return cfg.enabled() && this.aimdLimiter.publishedValue() < 0.999D;
    }

    /**
     * Computes the per-region fresh chunk-generation scale factor in {@code [0.0, 1.0]} strictly
     * from the owning region's EWMA MSPT ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-012}):
     * {@code 1.0} below {@code 30.0 ms} (or non-finite), smooth linear ramp down to
     * {@value #MIN_GEN_MSPT_SOFT_SCALE} across {@code [30.0, 42.0) ms}, and {@code 0.0}
     * (hard pause on fresh generation while disk loads and visual sends remain unthrottled) at
     * {@code >= 42.0 ms}.
     */
    public static double computeRegionGenMsptScale(final double regionEwmaMsptMs) {
        if (!Double.isFinite(regionEwmaMsptMs) || regionEwmaMsptMs < DEFAULT_GEN_MSPT_SOFT_THRESHOLD_MS) {
            return 1.0D;
        }
        if (regionEwmaMsptMs >= DEFAULT_GEN_MSPT_HARD_THRESHOLD_MS) {
            return 0.0D;
        }
        final double span = DEFAULT_GEN_MSPT_HARD_THRESHOLD_MS - DEFAULT_GEN_MSPT_SOFT_THRESHOLD_MS;
        return Math.max(
            MIN_GEN_MSPT_SOFT_SCALE,
            Math.min(1.0D, (DEFAULT_GEN_MSPT_HARD_THRESHOLD_MS - regionEwmaMsptMs) / span)
        );
    }

    /**
     * Returns this region's fresh chunk-generation MSPT scale in {@code [0.0, 1.0]}
     * ({@code 1.0} when pacing is disabled or below {@code 30.0 ms}).
     */
    public double regionGenMsptScale() {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return 1.0D;
        }
        return computeRegionGenMsptScale(effectiveRegionMsptMs());
    }

    /**
     * Returns {@code true} when pacing is enabled and either this region's effective MSPT
     * ({@code >= 30.0 ms}) or unified off-heap slab occupancy ({@code >= 75%}) is actively gating
     * fresh chunk generation ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-045}).
     */
    public boolean isGenMsptGatingActive() {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return false;
        }
        return computeRegionGenMsptScale(effectiveRegionMsptMs()) < 0.999D
            || computeOffHeapSlabGenScale(NativeOffHeapAllocator.globalBudgetOccupancyRatio()) < 0.999D;
    }

    /**
     * Computes a fresh chunk-generation backpressure multiplier in {@code [0.0, 1.0]} from unified
     * off-heap slab occupancy ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-045}, {@code goldleaf-ADR-053}):
     * returns {@code 1.0} below {@code 75%}, tapers linearly across {@code [75%, 85%)}, and returns
     * {@code 0.0} at {@code >= 85%} so in-flight {@code ChunkTaskScheduler} terrain/features waves
     * retain sufficient landing runway while unloads and sparse-slab evacuation reclaim headroom.
     */
    public static double computeOffHeapSlabGenScale(final double slabOccupancyRatio) {
        if (!Double.isFinite(slabOccupancyRatio) || slabOccupancyRatio < DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY) {
            return 1.0D;
        }
        if (slabOccupancyRatio >= DEFAULT_OFFHEAP_SLAB_GEN_HARD_OCCUPANCY) {
            return 0.0D;
        }
        final double span = DEFAULT_OFFHEAP_SLAB_GEN_HARD_OCCUPANCY - DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY;
        final double progress = (slabOccupancyRatio - DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY) / span;
        return Math.max(0.0D, Math.min(1.0D, 1.0D - progress));
    }

    /**
     * Computes the maximum aggregate in-flight chunk-generation queue depth permitted under
     * unified off-heap slab occupancy ({@code goldleaf-ADR-012}, {@code goldleaf-ADR-045},
     * {@code S-002}, {@code S-004}): returns {@link Integer#MAX_VALUE} below {@code 65%},
     * {@code 256} across {@code [65%, 75%)}, tapers linearly {@code 256 -> 64} across
     * {@code [75%, 85%)}, and returns {@code 0} at {@code >= 85%} so simultaneous join bursts
     * cannot queue more in-flight terrain work than fits inside the remaining off-heap runway.
     */
    public static int computeOffHeapMaxPendingGen(final double slabOccupancyRatio) {
        if (!Double.isFinite(slabOccupancyRatio) || slabOccupancyRatio < DEFAULT_OFFHEAP_SLAB_PENDING_GEN_SOFT_OCCUPANCY) {
            return Integer.MAX_VALUE;
        }
        if (slabOccupancyRatio >= DEFAULT_OFFHEAP_SLAB_GEN_HARD_OCCUPANCY) {
            return 0;
        }
        if (slabOccupancyRatio < DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY) {
            return DEFAULT_OFFHEAP_MAX_PENDING_GEN_SOFT;
        }
        final double span = DEFAULT_OFFHEAP_SLAB_GEN_HARD_OCCUPANCY - DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY;
        final double progress = (slabOccupancyRatio - DEFAULT_OFFHEAP_SLAB_GEN_SOFT_OCCUPANCY) / span;
        final double cap = DEFAULT_OFFHEAP_MAX_PENDING_GEN_SOFT
            - progress * (DEFAULT_OFFHEAP_MAX_PENDING_GEN_SOFT - DEFAULT_OFFHEAP_MAX_PENDING_GEN_TIGHT);
        return Math.max(DEFAULT_OFFHEAP_MAX_PENDING_GEN_TIGHT, (int) Math.round(cap));
    }

    /**
     * Computes a disk-chunk load-admission backpressure multiplier in {@code [0.0, 1.0]} from unified
     * off-heap slab occupancy ({@code goldleaf-ADR-012}, {@code goldleaf-ADR-045}, {@code goldleaf-ADR-053}):
     * returns {@code 1.0} below {@code 82%}, tapers linearly across {@code [82%, 90%)}, and returns
     * {@code 0.0} at {@code >= 90%} so disk reloads keep priority over fresh terrain generation while
     * pausing before saturating the off-heap slab ceiling.
     */
    public static double computeOffHeapSlabLoadScale(final double slabOccupancyRatio) {
        if (!Double.isFinite(slabOccupancyRatio) || slabOccupancyRatio < DEFAULT_OFFHEAP_SLAB_LOAD_SOFT_OCCUPANCY) {
            return 1.0D;
        }
        if (slabOccupancyRatio >= DEFAULT_OFFHEAP_SLAB_LOAD_HARD_OCCUPANCY) {
            return 0.0D;
        }
        final double span = DEFAULT_OFFHEAP_SLAB_LOAD_HARD_OCCUPANCY - DEFAULT_OFFHEAP_SLAB_LOAD_SOFT_OCCUPANCY;
        final double progress = (slabOccupancyRatio - DEFAULT_OFFHEAP_SLAB_LOAD_SOFT_OCCUPANCY) / span;
        return Math.max(0.0D, Math.min(1.0D, 1.0D - progress));
    }

    /**
     * Computes the owning region's fresh chunk-generation budget and per-player floor strictly
     * from that region's {@code aimdScale}, {@code regionEwmaMsptMs}, and unified off-heap slab
     * occupancy backpressure ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-045}).
     */
    public static RegionGenBudget computeRegionGenBudget(
        final long sumBaseGenCaps,
        final int activeGenPlayers,
        final double aimdScale,
        final double regionEwmaMsptMs
    ) {
        if (activeGenPlayers <= 0 || sumBaseGenCaps <= 0L) {
            return new RegionGenBudget(0, 0);
        }
        final double clampedAimd = Double.isFinite(aimdScale)
            ? Math.max(0.0D, Math.min(1.0D, aimdScale))
            : 1.0D;
        final double msptScale = computeRegionGenMsptScale(regionEwmaMsptMs);
        final double slabScale = computeOffHeapSlabGenScale(NativeOffHeapAllocator.globalBudgetOccupancyRatio());
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final double sendScale = (cfg != null && cfg.network != null && cfg.network.sendDrivenComputeGating)
            ? dev.leafcraft.goldleaf.network.OutboundBandwidthTelemetry.global().snapshot().globalSendHeadroom()
            : 1.0D;
        final double combinedScale = msptScale * slabScale * sendScale;
        if (combinedScale <= 0.0D) {
            return new RegionGenBudget(0, 0);
        }
        if (combinedScale < 1.0D) {
            final int budget = Math.max(
                1,
                (int) Math.min(Integer.MAX_VALUE, Math.round(sumBaseGenCaps * clampedAimd * combinedScale))
            );
            return new RegionGenBudget(budget, 0);
        }
        if (clampedAimd < 0.999D) {
            final int scaledFloor = Math.max(
                1,
                (int) Math.min(Integer.MAX_VALUE, Math.round(activeGenPlayers * clampedAimd))
            );
            final int budget = Math.max(
                scaledFloor,
                (int) Math.min(Integer.MAX_VALUE, Math.round(sumBaseGenCaps * clampedAimd))
            );
            return new RegionGenBudget(budget, 0);
        }
        final int budget = Math.max(
            activeGenPlayers,
            (int) Math.min(Integer.MAX_VALUE, Math.round(sumBaseGenCaps * clampedAimd))
        );
        return new RegionGenBudget(budget, 1);
    }

    /**
     * Computes the remaining chunk-task drain budget for this tick as
     * {@code min(staticMaxDrainNanos, max(0, targetMsptNanos - tickElapsedNanos))}.
     */
    public long computeChunkDrainBudgetNanos(final long nowNanos, final long staticMaxDrainNanos) {
        if (staticMaxDrainNanos <= 0L) {
            return 0L;
        }
        final Config cfg = currentConfig();
        if (!cfg.enabled() || this.currentTickStartNanos == Long.MIN_VALUE) {
            return staticMaxDrainNanos;
        }
        final long targetNanos = Math.round(cfg.targetMsptMs() * 1_000_000.0D);
        final long tickElapsed = Math.max(0L, nowNanos - this.currentTickStartNanos);
        final long remainingHeadroom = Math.max(0L, targetNanos - tickElapsed);
        return Math.min(staticMaxDrainNanos, remainingHeadroom);
    }

    /**
     * Evaluates whether another chunk task may run in {@code drainTasks()}, guaranteeing at least one
     * chunk task per tick for forward progress when {@code ranAnyChunkTask == false}.
     */
    public boolean canDrainAnotherChunkTask(
        final long drainElapsedNanos,
        final long budgetNanos,
        final boolean ranAnyChunkTask
    ) {
        if (!ranAnyChunkTask) {
            return true;
        }
        return this.chunkDrainPacer.canExecute(drainElapsedNanos, budgetNanos, true);
    }

    public BudgetPacer chunkDrainPacer() {
        return this.chunkDrainPacer;
    }

    /**
     * Records a measured chunk-task duration into the region's chunk-task EWMA estimator.
     */
    public void recordChunkTaskDuration(final long durationNanos) {
        this.chunkDrainPacer.recordDuration(Math.max(0L, durationNanos));
    }

    /**
     * Creates a child pacer inheriting this region's AIMD scale and chunk-task EWMA on region split.
     */
    public RegionChunkPacer copyForSplit() {
        final double inheritedScale = Math.min(this.aimdLimiter.rawLimit(), this.aimdLimiter.publishedValue());
        final long inheritedEwma = Math.max(1L, this.chunkDrainPacer.estimator().meanNanos());
        final RegionChunkPacer copy = new RegionChunkPacer(
            this.configSupplier,
            inheritedScale,
            inheritedEwma,
            this.dynamicSimController.copyForSplit(),
            this.farmPinEvaluator.copyForSplit(),
            this.regionEwmaMsptMs,
            this.regionSpikeEnvelopeMsptMs
        );
        copy.currentTickStartNanos = this.currentTickStartNanos;
        return copy;
    }

    /**
     * Conservatively merges pacer state from {@code other} during a Folia region merge,
     * retaining {@code min(aimdScale)} and {@code max(ewmaNanos)}.
     */
    public void mergeConservativeFrom(final RegionChunkPacer other) {
        if (other == null) {
            return;
        }
        final Config cfg = currentConfig();
        final double thisScale = Math.min(this.aimdLimiter.rawLimit(), this.aimdLimiter.publishedValue());
        final double otherScale = Math.min(other.aimdLimiter.rawLimit(), other.aimdLimiter.publishedValue());
        if (otherScale < thisScale - 1e-9D) {
            this.aimdLimiter = createAimdLimiter(cfg.minScale(), otherScale);
        }

        final long thisEwma = this.chunkDrainPacer.estimator().meanNanos();
        final long otherEwma = other.chunkDrainPacer.estimator().meanNanos();
        if (otherEwma > thisEwma) {
            this.chunkDrainPacer = BudgetPacer.ofEstimator(
                EwmaEstimator.ofAlpha(CHUNK_DRAIN_EWMA_ALPHA, (double) Math.max(1L, otherEwma)),
                cfg.drainSafetyMultiplier(),
                CHUNK_DRAIN_STDDEV_MULTIPLIER
            );
        }

        if (Double.isFinite(other.regionEwmaMsptMs)) {
            this.regionEwmaMsptMs = Double.isFinite(this.regionEwmaMsptMs)
                ? Math.max(this.regionEwmaMsptMs, other.regionEwmaMsptMs)
                : other.regionEwmaMsptMs;
        }
        if (Double.isFinite(other.regionSpikeEnvelopeMsptMs)) {
            this.regionSpikeEnvelopeMsptMs = Double.isFinite(this.regionSpikeEnvelopeMsptMs)
                ? Math.max(this.regionSpikeEnvelopeMsptMs, other.regionSpikeEnvelopeMsptMs)
                : other.regionSpikeEnvelopeMsptMs;
        }
        this.dynamicSimController.mergeFrom(other.dynamicSimController);
        this.farmPinEvaluator.mergeFrom(other.farmPinEvaluator);

        if (this.currentTickStartNanos == Long.MIN_VALUE) {
            this.currentTickStartNanos = other.currentTickStartNanos;
        } else if (other.currentTickStartNanos != Long.MIN_VALUE) {
            this.currentTickStartNanos = Math.min(this.currentTickStartNanos, other.currentTickStartNanos);
        }
    }

    /**
     * Computes a multi-player water-filling urgency weight from forward lookahead deficit along the
     * player's movement or facing ray ({@code goldleaf-ADR-020}, {@code goldleaf-ADR-033}).
     */
    public static double computeLookaheadUrgencyWeight(
        final int forwardLookaheadChunks,
        final int targetLookaheadChunks,
        final boolean movingFast
    ) {
        final int clampedTarget = Math.max(1, targetLookaheadChunks);
        final int clampedForward = Math.max(0, forwardLookaheadChunks);
        final int deficit = Math.max(0, clampedTarget - clampedForward);
        return 1.0D + ((double) (deficit * deficit)) * (movingFast ? 2.0D : 1.0D);
    }

    /**
     * Allocates integer per-player budgets via {@link WaterFillingAllocator#allocate(Map, Map, double)},
     * guaranteeing {@code 0 <= grant[k] <= demand[k]} and {@code sum(grants) <= Math.max(0, totalBudget)}
     * for all inputs while honoring {@code min(demand, minPerActive)} floors whenever
     * {@code sum(minGrants) <= totalBudget}.
     */
    public static Map<Long, Integer> allocateIntegerBudgets(
        final Map<Long, Integer> demands,
        final Map<Long, Double> weights,
        final int totalBudget,
        final int minPerActive
    ) {
        if (demands == null || demands.isEmpty()) {
            return Collections.emptyMap();
        }

        final int safeBudget = Math.max(0, totalBudget);
        final Map<Long, Integer> grants = new LinkedHashMap<>(demands.size() * 2);
        if (safeBudget == 0) {
            for (final Long key : demands.keySet()) {
                grants.put(key, 0);
            }
            return grants;
        }

        final Map<Long, Double> minCaps = new LinkedHashMap<>(demands.size() * 2);
        final Map<Long, Double> residualDemands = new LinkedHashMap<>(demands.size() * 2);
        final int safeMin = Math.max(0, minPerActive);
        long sumMinGrants = 0L;

        for (final Map.Entry<Long, Integer> entry : demands.entrySet()) {
            final Long key = entry.getKey();
            final int demand = entry.getValue() != null ? Math.max(0, entry.getValue()) : 0;
            if (demand <= 0) {
                grants.put(key, 0);
                continue;
            }
            final int minGrant = Math.min(demand, safeMin);
            grants.put(key, minGrant);
            sumMinGrants += minGrant;
            if (minGrant > 0) {
                minCaps.put(key, (double) minGrant);
            }
            final int residual = demand - minGrant;
            if (residual > 0) {
                residualDemands.put(key, (double) residual);
            }
        }

        if (sumMinGrants > safeBudget) {
            for (final Long key : demands.keySet()) {
                grants.put(key, 0);
            }
            allocateWaterFilledIntegers(grants, minCaps, weights, safeBudget);
            return grants;
        }

        final int remainingBudget = safeBudget - (int) sumMinGrants;
        if (remainingBudget <= 0 || residualDemands.isEmpty()) {
            return grants;
        }

        allocateWaterFilledIntegers(grants, residualDemands, weights, remainingBudget);
        return grants;
    }

    private static void allocateWaterFilledIntegers(
        final Map<Long, Integer> grants,
        final Map<Long, Double> caps,
        final Map<Long, Double> weights,
        final int budget
    ) {
        if (budget <= 0 || caps.isEmpty()) {
            return;
        }

        final Map<Long, Double> waterFilled = WaterFillingAllocator.allocate(
            caps,
            weights,
            (double) budget
        );

        int allocated = 0;
        final List<ResidualRemainder> remainders = new ArrayList<>(caps.size());
        for (final Map.Entry<Long, Double> entry : caps.entrySet()) {
            final Long key = entry.getKey();
            final int maxCap = (int) Math.round(entry.getValue());
            final double raw = waterFilled.getOrDefault(key, 0.0D);
            final int allowed = Math.min(maxCap, Math.max(0, budget - allocated));
            final int floored = Math.min(allowed, Math.max(0, (int) Math.floor(raw + 1e-9D)));
            grants.put(key, grants.getOrDefault(key, 0) + floored);
            allocated += floored;
            if (floored < maxCap) {
                final double frac = Math.max(0.0D, raw - floored);
                final double w = weights != null && weights.get(key) != null ? weights.get(key) : 1.0D;
                remainders.add(new ResidualRemainder(key, frac, w, maxCap - floored));
            }
        }

        int leftover = budget - allocated;
        if (leftover > 0 && !remainders.isEmpty()) {
            remainders.sort((a, b) -> {
                int cmp = Double.compare(b.fraction, a.fraction);
                if (cmp != 0) {
                    return cmp;
                }
                cmp = Double.compare(b.weight, a.weight);
                if (cmp != 0) {
                    return cmp;
                }
                return Long.compare(a.key, b.key);
            });
            for (final ResidualRemainder rem : remainders) {
                if (leftover <= 0) {
                    break;
                }
                if (rem.headroom > 0) {
                    grants.put(rem.key, grants.getOrDefault(rem.key, 0) + 1);
                    leftover--;
                }
            }
        }
    }

    private record ResidualRemainder(Long key, double fraction, double weight, int headroom) {}

    private static double clampDouble(final double value, final double min, final double max, final double fallback) {
        if (!Double.isFinite(value)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(final int value, final int min, final int max) {
        return Math.max(min, Math.min(max, value));
    }
}
