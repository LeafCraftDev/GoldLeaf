package dev.leafcraft.goldleaf.scheduler;

import java.util.Objects;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Per-region closed-loop dynamic simulation-distance controller with asymmetric hysteresis and
 * forward velocity-cone retention ({@code goldleaf-ADR-038}).
 *
 * <p>Owned exclusively by a single Folia tick region alongside {@link RegionChunkPacer} and
 * mutated/read only on that region's tick thread ({@code F-001}..{@code F-003}), with zero raw
 * threads, zero blocking I/O ({@code S-005}), and zero hot-path allocations. When disabled
 * (default opt-in policy), {@link #tickRegionSample(int, double, double, double)} returns
 * {@code configuredMaxSim} unchanged.</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-033, goldleaf-ADR-020
 * @trace S-001, S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class DynamicSimulationDistanceController {

    public static final int DEFAULT_MIN_SIM_DISTANCE = 4;
    public static final double DEFAULT_PRESSURE_MSPT_MS = 40.0D;
    public static final double DEFAULT_HEAP_TRIGGER_RATIO = 0.75D;
    public static final double DEFAULT_SLAB_TRIGGER_RATIO = 0.80D;
    public static final int DEFAULT_STEP_DOWN_HOLD_TICKS = 40;
    public static final int DEFAULT_STEP_UP_CALM_TICKS = 200;

    /** Calm MSPT hysteresis multiplier relative to {@link Config#pressureMsptMs()}. */
    public static final double CALM_MSPT_HYSTERESIS_FACTOR = 0.75D;
    /** Neutral deadband subtracted from heap/slab trigger ratios to derive calm recovery thresholds. */
    public static final double RATIO_CALM_DEADBAND = 0.10D;

    /** Forward cone cosine threshold ({@code cos(60 deg) = 0.5}) for asymmetric velocity-ring retention. */
    public static final double FORWARD_CONE_COS_THRESHOLD = 0.5D;
    private static final double MIN_DIRECTION_LENGTH_SQUARED = 1e-12D;

    /**
     * Immutable validated configuration snapshot for {@link DynamicSimulationDistanceController}.
     *
     * <p>Rejects non-finite, negative, or out-of-range bounds in its compact constructor
     * ({@code S-004}). Calm recovery thresholds derive a clear neutral deadband below each trigger
     * ({@code 0.75 * pressureMsptMs} for MSPT and {@code triggerRatio - 0.10} for heap/slab ratios)
     * so noisy telemetry around thresholds never thrashes chunk borders.</p>
     */
    public record Config(
        boolean enabled,
        int minSimDistance,
        double pressureMsptMs,
        double heapTriggerRatio,
        double slabTriggerRatio,
        int stepDownHoldTicks,
        int stepUpCalmTicks
    ) {
        public Config {
            if (minSimDistance < 2) {
                throw new IllegalArgumentException("minSimDistance must be >= 2, got " + minSimDistance);
            }
            if (!Double.isFinite(pressureMsptMs) || pressureMsptMs <= 0.0D) {
                throw new IllegalArgumentException("pressureMsptMs must be finite and > 0, got " + pressureMsptMs);
            }
            if (!Double.isFinite(heapTriggerRatio) || heapTriggerRatio <= 0.0D || heapTriggerRatio > 1.0D) {
                throw new IllegalArgumentException(
                    "heapTriggerRatio must be finite and in (0, 1], got " + heapTriggerRatio
                );
            }
            if (!Double.isFinite(slabTriggerRatio) || slabTriggerRatio <= 0.0D || slabTriggerRatio > 1.0D) {
                throw new IllegalArgumentException(
                    "slabTriggerRatio must be finite and in (0, 1], got " + slabTriggerRatio
                );
            }
            if (stepDownHoldTicks < 1) {
                throw new IllegalArgumentException("stepDownHoldTicks must be >= 1, got " + stepDownHoldTicks);
            }
            if (stepUpCalmTicks < 1) {
                throw new IllegalArgumentException("stepUpCalmTicks must be >= 1, got " + stepUpCalmTicks);
            }
        }

        /**
         * Returns the calm recovery MSPT threshold ({@code 0.75 * pressureMsptMs}), strictly below
         * {@link #pressureMsptMs()}.
         */
        public double calmMsptMs() {
            return this.pressureMsptMs * CALM_MSPT_HYSTERESIS_FACTOR;
        }

        /**
         * Returns the calm recovery threshold for JVM heap usage ratio, strictly below
         * {@link #heapTriggerRatio()}.
         */
        public double heapCalmRatio() {
            return computeCalmRatio(this.heapTriggerRatio);
        }

        /**
         * Returns the calm recovery threshold for off-heap slab arena usage ratio, strictly below
         * {@link #slabTriggerRatio()}.
         */
        public double slabCalmRatio() {
            return computeCalmRatio(this.slabTriggerRatio);
        }

        private static double computeCalmRatio(final double triggerRatio) {
            return triggerRatio > RATIO_CALM_DEADBAND
                ? triggerRatio - RATIO_CALM_DEADBAND
                : triggerRatio * 0.5D;
        }

        /**
         * Returns the default opt-in configuration ({@code enabled = false}).
         */
        public static Config defaults() {
            return new Config(
                false,
                DEFAULT_MIN_SIM_DISTANCE,
                DEFAULT_PRESSURE_MSPT_MS,
                DEFAULT_HEAP_TRIGGER_RATIO,
                DEFAULT_SLAB_TRIGGER_RATIO,
                DEFAULT_STEP_DOWN_HOLD_TICKS,
                DEFAULT_STEP_UP_CALM_TICKS
            );
        }
    }

    private final Supplier<Config> configSupplier;
    private boolean initialized;
    private int effectiveSimDistance;
    private int pressureStreak;
    private int calmStreak;
    private long stepDownCount;
    private long stepUpCount;

    public DynamicSimulationDistanceController() {
        this(Config.defaults());
    }

    public DynamicSimulationDistanceController(final Config config) {
        final Config nonNull = Objects.requireNonNull(config, "config");
        this.configSupplier = () -> nonNull;
    }

    public DynamicSimulationDistanceController(final Supplier<Config> configSupplier) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
    }

    public Config currentConfig() {
        final Config cfg = this.configSupplier.get();
        return cfg != null ? cfg : Config.defaults();
    }

    /**
     * Evaluates one region tick sample and returns the clamped effective simulation distance in
     * {@code [min(minSimDistance, configuredMaxSim), configuredMaxSim]}.
     *
     * <p>Applies asymmetric hysteresis: sustained pressure increments {@link #pressureStreak()} and
     * steps down by at most {@code 1} after {@link Config#stepDownHoldTicks()}; sustained calm
     * across all three signals increments {@link #calmStreak()} and steps up by at most {@code 1}
     * after {@link Config#stepUpCalmTicks()}; readings in the neutral deadband or non-finite
     * telemetry fail closed without stepping up and reset both streaks cleanly.</p>
     */
    public int tickRegionSample(
        final int configuredMaxSim,
        final double regionEwmaMspt,
        final double heapUsedRatio,
        final double slabUsedRatio
    ) {
        final Config cfg = currentConfig();
        final int safeMaxSim = Math.max(0, configuredMaxSim);
        if (!cfg.enabled() || safeMaxSim <= cfg.minSimDistance()) {
            this.effectiveSimDistance = safeMaxSim;
            this.initialized = true;
            this.pressureStreak = 0;
            this.calmStreak = 0;
            return safeMaxSim;
        }

        final int floorSim = Math.min(cfg.minSimDistance(), safeMaxSim);
        if (!this.initialized) {
            this.effectiveSimDistance = safeMaxSim;
            this.initialized = true;
        } else if (this.effectiveSimDistance > safeMaxSim) {
            this.effectiveSimDistance = safeMaxSim;
            this.calmStreak = 0;
        } else if (this.effectiveSimDistance < floorSim) {
            this.effectiveSimDistance = floorSim;
            this.pressureStreak = 0;
        }

        final boolean allFinite = Double.isFinite(regionEwmaMspt)
            && Double.isFinite(heapUsedRatio)
            && Double.isFinite(slabUsedRatio);

        final boolean underPressure = isSignalPressured(regionEwmaMspt, cfg.pressureMsptMs())
            || isSignalPressured(heapUsedRatio, cfg.heapTriggerRatio())
            || isSignalPressured(slabUsedRatio, cfg.slabTriggerRatio());

        final boolean calm = !underPressure
            && isSignalCalm(regionEwmaMspt, cfg.calmMsptMs())
            && isSignalCalm(heapUsedRatio, cfg.heapCalmRatio())
            && isSignalCalm(slabUsedRatio, cfg.slabCalmRatio());

        if (underPressure) {
            this.calmStreak = 0;
            if (this.effectiveSimDistance > floorSim) {
                this.pressureStreak++;
                if (this.pressureStreak >= cfg.stepDownHoldTicks()) {
                    this.effectiveSimDistance--;
                    this.stepDownCount++;
                    this.pressureStreak = 0;
                }
            } else {
                this.pressureStreak = 0;
            }
        } else if (calm) {
            this.pressureStreak = Math.max(0, this.pressureStreak - 2);
            if (this.effectiveSimDistance < safeMaxSim) {
                this.calmStreak++;
                if (this.calmStreak >= cfg.stepUpCalmTicks()) {
                    this.effectiveSimDistance++;
                    this.stepUpCount++;
                    this.calmStreak = 0;
                }
            } else {
                this.calmStreak = 0;
            }
        } else {
            this.pressureStreak = Math.max(0, this.pressureStreak - 1);
            this.calmStreak = allFinite ? Math.max(0, this.calmStreak - 1) : 0;
        }

        return this.effectiveSimDistance;
    }

    /**
     * Evaluates whether a candidate chunk at signed offset {@code (dx, dz)} relative to the player
     * ({@code chunkX - playerChunkX, chunkZ - playerChunkZ}) lies within the player's effective
     * simulation ring, optionally retaining a 1-chunk forward velocity cone when moving fast while
     * demoting the trailing wake immediately.
     *
     * <p>Zero, near-zero, NaN, or infinite heading vectors fail closed to the symmetric
     * {@code effectiveSim} ring.</p>
     */
    public boolean isWithinAsymmetricSimRing(
        final int dx,
        final int dz,
        final int effectiveSim,
        final int configuredMaxSim,
        final double dirX,
        final double dirZ,
        final boolean movingFast
    ) {
        final long chebyshevDistance = Math.max(Math.abs((long) dx), Math.abs((long) dz));
        if (chebyshevDistance > configuredMaxSim) {
            return false;
        }
        if (chebyshevDistance <= effectiveSim) {
            return true;
        }
        if (!movingFast || effectiveSim >= configuredMaxSim || chebyshevDistance != (long) effectiveSim + 1L) {
            return false;
        }
        if (!Double.isFinite(dirX) || !Double.isFinite(dirZ)) {
            return false;
        }
        final double dirLenSq = (dirX * dirX) + (dirZ * dirZ);
        if (!Double.isFinite(dirLenSq) || dirLenSq <= MIN_DIRECTION_LENGTH_SQUARED) {
            return false;
        }
        final double chunkLenSq = ((double) dx * (double) dx) + ((double) dz * (double) dz);
        if (chunkLenSq <= 0.0D) {
            return true;
        }
        final double dot = ((double) dx * dirX) + ((double) dz * dirZ);
        if (!Double.isFinite(dot) || dot <= 0.0D) {
            return false;
        }
        final double normalizedDot = dot / (Math.sqrt(dirLenSq) * Math.sqrt(chunkLenSq));
        return Double.isFinite(normalizedDot) && normalizedDot >= FORWARD_CONE_COS_THRESHOLD;
    }

    public int effectiveSimDistance() {
        return this.effectiveSimDistance;
    }

    /**
     * Returns the currently active clamped effective simulation distance in
     * {@code [min(minSimDistance, configuredMaxSim), configuredMaxSim]} without advancing
     * pressure or calm hysteresis streaks ({@code goldleaf-ADR-038}).
     */
    public int currentEffectiveSimulationDistance(final int configuredMaxSim) {
        final int safeMaxSim = Math.max(0, configuredMaxSim);
        final Config cfg = currentConfig();
        if (!cfg.enabled() || !this.initialized || safeMaxSim <= cfg.minSimDistance()) {
            return safeMaxSim;
        }
        final int floorSim = Math.min(cfg.minSimDistance(), safeMaxSim);
        return Math.min(safeMaxSim, Math.max(floorSim, this.effectiveSimDistance));
    }

    public boolean isInitialized() {
        return this.initialized;
    }

    public long stepDownCount() {
        return this.stepDownCount;
    }

    public long stepUpCount() {
        return this.stepUpCount;
    }

    public int pressureStreak() {
        return this.pressureStreak;
    }

    public int calmStreak() {
        return this.calmStreak;
    }

    /**
     * Resets the controller state to {@code configuredMaxSim} and clears hysteresis streaks and
     * step counters.
     */
    public void reset(final int configuredMaxSim) {
        this.effectiveSimDistance = Math.max(0, configuredMaxSim);
        this.initialized = true;
        this.pressureStreak = 0;
        this.calmStreak = 0;
        this.stepDownCount = 0L;
        this.stepUpCount = 0L;
    }

    /**
     * Creates a child controller inheriting this region's effective simulation distance and
     * hysteresis streak state across a Folia region split.
     */
    public DynamicSimulationDistanceController copyForSplit() {
        final DynamicSimulationDistanceController copy = new DynamicSimulationDistanceController(this.configSupplier);
        copy.initialized = this.initialized;
        copy.effectiveSimDistance = this.effectiveSimDistance;
        copy.pressureStreak = this.pressureStreak;
        copy.calmStreak = this.calmStreak;
        return copy;
    }

    /**
     * Conservatively merges controller state from {@code other} during a Folia region merge,
     * retaining the lower effective simulation distance, maximum pressure streak, and minimum calm
     * streak.
     */
    public void mergeFrom(final @Nullable DynamicSimulationDistanceController other) {
        if (other == null || !other.initialized) {
            return;
        }
        if (!this.initialized || other.effectiveSimDistance < this.effectiveSimDistance) {
            this.effectiveSimDistance = other.effectiveSimDistance;
            this.initialized = true;
        }
        this.pressureStreak = Math.max(this.pressureStreak, other.pressureStreak);
        this.calmStreak = Math.min(this.calmStreak, other.calmStreak);
    }

    private static boolean isSignalPressured(final double value, final double triggerThreshold) {
        if (Double.isFinite(value)) {
            return value >= triggerThreshold;
        }
        return value == Double.POSITIVE_INFINITY;
    }

    private static boolean isSignalCalm(final double value, final double calmThreshold) {
        return Double.isFinite(value) && value >= 0.0D && value < calmThreshold;
    }
}
