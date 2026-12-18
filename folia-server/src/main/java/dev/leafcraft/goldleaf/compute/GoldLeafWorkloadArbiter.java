package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free unified GPU/CPU workload priority arbiter ({@code goldleaf-ADR-027}).
 *
 * <p>Coordinates GPU admission, admission-level preemption, {@code worldgen-quiet-window-ms}
 * gating, {@code P3} cadence step-down signaling, and shared VRAM budget accounting across four
 * explicit priority lanes ({@link PriorityLane}). All internal state uses lock-free
 * {@link AtomicLong}/{@link AtomicInteger} CAS loops with zero references to
 * {@link GoldLeafComputeServiceImpl} or OpenCL mutexes, mechanically preventing lock-ordering
 * inversions across worldgen and steady-state compute threads.</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class GoldLeafWorkloadArbiter {

    public enum PriorityLane {
        P0_CRITICAL_BURST,
        P1_WORLDGEN,
        P2_STEADY_STATE_IO_NET,
        P3_PACED_ECOSYSTEM
    }

    public enum SpillReason {
        NONE,
        ARBITER_DISABLED,
        BELOW_BATCH_THRESHOLD,
        WORLDGEN_ACTIVE_PREEMPTED,
        P0_BURST_PREEMPTED,
        P2_QUEUE_SATURATED,
        VRAM_BUDGET_EXCEEDED,
        OFFHEAP_BUDGET_EXHAUSTED,
        CIRCUIT_BREAKER_OPEN
    }

    /**
     * Immutable policy snapshot derived from {@link GoldLeafConfig.Compute.Arbiter} or tests.
     */
    public record ArbiterPolicy(
        boolean enabled,
        long worldgenQuietWindowNanos,
        int steadyStateMaxVramSharePct,
        long maxTotalVramBytes,
        long p2MaxDispatchNanos,
        int maxConcurrentP2Dispatches,
        int pacerMaxLendPct,
        boolean autosaveLcaPackEnabled,
        int autosaveLcaPackMinSections,
        boolean antiXrayEnabled,
        int antiXrayMinSections,
        boolean dynamicLightEnabled,
        int dynamicLightMinChunks,
        boolean massExplosionEnabled,
        int massExplosionMinBatch,
        boolean trackerBroadphaseEnabled,
        int trackerBroadphaseMinPairs,
        boolean entitySlabOffloadEnabled,
        int entitySlabMinEntities,
        int entitySlabMaxCapacity,
        String entitySlabBackend,
        boolean entityOverflowDabEnabled,
        double entityOverflowEnterMspt,
        double entityOverflowExitMspt,
        double entityOverflowEmergencyMspt,
        int entityOverflowStartDistance,
        int entityOverflowMaxTickInterval,
        boolean entityK4PathEnabled,
        String entityK4Mode,
        double entityK4EnterMspt,
        double entityK4ExitMspt,
        boolean entityK4FarmExempt,
        int entityK4MaxHorizon,
        int entityK4StuckCooldownTicks,
        String entityK4WeightsPath,
        String entityK4Backend
    ) {
        public ArbiterPolicy(
            final boolean enabled,
            final long worldgenQuietWindowNanos,
            final int steadyStateMaxVramSharePct,
            final long maxTotalVramBytes,
            final long p2MaxDispatchNanos,
            final int maxConcurrentP2Dispatches,
            final int pacerMaxLendPct,
            final boolean autosaveLcaPackEnabled,
            final int autosaveLcaPackMinSections,
            final boolean antiXrayEnabled,
            final int antiXrayMinSections,
            final boolean dynamicLightEnabled,
            final int dynamicLightMinChunks,
            final boolean massExplosionEnabled,
            final int massExplosionMinBatch,
            final boolean trackerBroadphaseEnabled,
            final int trackerBroadphaseMinPairs,
            final boolean entitySlabOffloadEnabled,
            final int entitySlabMinEntities,
            final int entitySlabMaxCapacity,
            final String entitySlabBackend,
            final boolean entityOverflowDabEnabled,
            final double entityOverflowEnterMspt,
            final double entityOverflowExitMspt,
            final double entityOverflowEmergencyMspt,
            final int entityOverflowStartDistance,
            final int entityOverflowMaxTickInterval,
            final boolean entityK4PathEnabled,
            final String entityK4Mode,
            final double entityK4EnterMspt,
            final double entityK4ExitMspt,
            final boolean entityK4FarmExempt,
            final int entityK4MaxHorizon,
            final int entityK4StuckCooldownTicks,
            final String entityK4WeightsPath
        ) {
            this(
                enabled,
                worldgenQuietWindowNanos,
                steadyStateMaxVramSharePct,
                maxTotalVramBytes,
                p2MaxDispatchNanos,
                maxConcurrentP2Dispatches,
                pacerMaxLendPct,
                autosaveLcaPackEnabled,
                autosaveLcaPackMinSections,
                antiXrayEnabled,
                antiXrayMinSections,
                dynamicLightEnabled,
                dynamicLightMinChunks,
                massExplosionEnabled,
                massExplosionMinBatch,
                trackerBroadphaseEnabled,
                trackerBroadphaseMinPairs,
                entitySlabOffloadEnabled,
                entitySlabMinEntities,
                entitySlabMaxCapacity,
                entitySlabBackend,
                entityOverflowDabEnabled,
                entityOverflowEnterMspt,
                entityOverflowExitMspt,
                entityOverflowEmergencyMspt,
                entityOverflowStartDistance,
                entityOverflowMaxTickInterval,
                entityK4PathEnabled,
                entityK4Mode,
                entityK4EnterMspt,
                entityK4ExitMspt,
                entityK4FarmExempt,
                entityK4MaxHorizon,
                entityK4StuckCooldownTicks,
                entityK4WeightsPath,
                "auto"
            );
        }
        public ArbiterPolicy(
            final boolean enabled,
            final long worldgenQuietWindowNanos,
            final int steadyStateMaxVramSharePct,
            final long maxTotalVramBytes,
            final long p2MaxDispatchNanos,
            final int maxConcurrentP2Dispatches,
            final int pacerMaxLendPct,
            final boolean autosaveLcaPackEnabled,
            final int autosaveLcaPackMinSections,
            final boolean antiXrayEnabled,
            final int antiXrayMinSections,
            final boolean dynamicLightEnabled,
            final int dynamicLightMinChunks,
            final boolean massExplosionEnabled,
            final int massExplosionMinBatch,
            final boolean trackerBroadphaseEnabled,
            final int trackerBroadphaseMinPairs,
            final boolean entitySlabOffloadEnabled,
            final int entitySlabMinEntities,
            final int entitySlabMaxCapacity,
            final String entitySlabBackend,
            final boolean entityOverflowDabEnabled,
            final double entityOverflowEnterMspt,
            final double entityOverflowExitMspt,
            final double entityOverflowEmergencyMspt,
            final int entityOverflowStartDistance,
            final int entityOverflowMaxTickInterval
        ) {
            this(
                enabled,
                worldgenQuietWindowNanos,
                steadyStateMaxVramSharePct,
                maxTotalVramBytes,
                p2MaxDispatchNanos,
                maxConcurrentP2Dispatches,
                pacerMaxLendPct,
                autosaveLcaPackEnabled,
                autosaveLcaPackMinSections,
                antiXrayEnabled,
                antiXrayMinSections,
                dynamicLightEnabled,
                dynamicLightMinChunks,
                massExplosionEnabled,
                massExplosionMinBatch,
                trackerBroadphaseEnabled,
                trackerBroadphaseMinPairs,
                entitySlabOffloadEnabled,
                entitySlabMinEntities,
                entitySlabMaxCapacity,
                entitySlabBackend,
                entityOverflowDabEnabled,
                entityOverflowEnterMspt,
                entityOverflowExitMspt,
                entityOverflowEmergencyMspt,
                entityOverflowStartDistance,
                entityOverflowMaxTickInterval,
                false,
                "overflow",
                35.0D,
                30.0D,
                true,
                4,
                40,
                ""
            );
        }
        public ArbiterPolicy(
            final boolean enabled,
            final long worldgenQuietWindowNanos,
            final int steadyStateMaxVramSharePct,
            final long maxTotalVramBytes,
            final long p2MaxDispatchNanos,
            final int maxConcurrentP2Dispatches,
            final int pacerMaxLendPct,
            final boolean autosaveLcaPackEnabled,
            final int autosaveLcaPackMinSections,
            final boolean antiXrayEnabled,
            final int antiXrayMinSections,
            final boolean dynamicLightEnabled,
            final int dynamicLightMinChunks,
            final boolean massExplosionEnabled,
            final int massExplosionMinBatch,
            final boolean trackerBroadphaseEnabled,
            final int trackerBroadphaseMinPairs,
            final boolean entitySlabOffloadEnabled,
            final int entitySlabMinEntities,
            final int entitySlabMaxCapacity,
            final String entitySlabBackend
        ) {
            this(
                enabled,
                worldgenQuietWindowNanos,
                steadyStateMaxVramSharePct,
                maxTotalVramBytes,
                p2MaxDispatchNanos,
                maxConcurrentP2Dispatches,
                pacerMaxLendPct,
                autosaveLcaPackEnabled,
                autosaveLcaPackMinSections,
                antiXrayEnabled,
                antiXrayMinSections,
                dynamicLightEnabled,
                dynamicLightMinChunks,
                massExplosionEnabled,
                massExplosionMinBatch,
                trackerBroadphaseEnabled,
                trackerBroadphaseMinPairs,
                entitySlabOffloadEnabled,
                entitySlabMinEntities,
                entitySlabMaxCapacity,
                entitySlabBackend,
                false,
                42.0D,
                36.0D,
                48.0D,
                16,
                8
            );
        }
        public ArbiterPolicy(
            final boolean enabled,
            final long worldgenQuietWindowNanos,
            final int steadyStateMaxVramSharePct,
            final long maxTotalVramBytes,
            final long p2MaxDispatchNanos,
            final int maxConcurrentP2Dispatches,
            final int pacerMaxLendPct,
            final boolean autosaveLcaPackEnabled,
            final int autosaveLcaPackMinSections,
            final boolean antiXrayEnabled,
            final int antiXrayMinSections,
            final boolean dynamicLightEnabled,
            final int dynamicLightMinChunks,
            final boolean massExplosionEnabled,
            final int massExplosionMinBatch,
            final boolean trackerBroadphaseEnabled,
            final int trackerBroadphaseMinPairs
        ) {
            this(
                enabled,
                worldgenQuietWindowNanos,
                steadyStateMaxVramSharePct,
                maxTotalVramBytes,
                p2MaxDispatchNanos,
                maxConcurrentP2Dispatches,
                pacerMaxLendPct,
                autosaveLcaPackEnabled,
                autosaveLcaPackMinSections,
                antiXrayEnabled,
                antiXrayMinSections,
                dynamicLightEnabled,
                dynamicLightMinChunks,
                massExplosionEnabled,
                massExplosionMinBatch,
                trackerBroadphaseEnabled,
                trackerBroadphaseMinPairs,
                false,
                256,
                16384,
                "auto"
            );
        }

        public ArbiterPolicy {
            if (worldgenQuietWindowNanos < TimeUnit.MILLISECONDS.toNanos(50L)) {
                throw new IllegalArgumentException("worldgenQuietWindowNanos must be >= 50 ms");
            }
            if (steadyStateMaxVramSharePct < 10 || steadyStateMaxVramSharePct > 90) {
                throw new IllegalArgumentException("steadyStateMaxVramSharePct must be in [10, 90]");
            }
            if (maxTotalVramBytes <= 0L) {
                throw new IllegalArgumentException("maxTotalVramBytes must be > 0");
            }
            if (p2MaxDispatchNanos < TimeUnit.MILLISECONDS.toNanos(1L)
                || p2MaxDispatchNanos > TimeUnit.MILLISECONDS.toNanos(10L)) {
                throw new IllegalArgumentException("p2MaxDispatchNanos must be in [1, 10] ms");
            }
            if (maxConcurrentP2Dispatches < 1) {
                throw new IllegalArgumentException("maxConcurrentP2Dispatches must be >= 1");
            }
            if (pacerMaxLendPct < 0 || pacerMaxLendPct > 80) {
                throw new IllegalArgumentException("pacerMaxLendPct must be in [0, 80]");
            }
            if (entitySlabMinEntities < 1) {
                throw new IllegalArgumentException("entitySlabMinEntities must be >= 1");
            }
            if (entitySlabMaxCapacity < 256 || entitySlabMaxCapacity > 65536) {
                throw new IllegalArgumentException("entitySlabMaxCapacity must be in [256, 65536]");
            }
            entitySlabBackend = entitySlabBackend == null ? "auto" : entitySlabBackend.trim().toLowerCase(java.util.Locale.ROOT);
            if (!Double.isFinite(entityOverflowEnterMspt) || entityOverflowEnterMspt < 1.0D || entityOverflowEnterMspt > 200.0D) {
                throw new IllegalArgumentException("entityOverflowEnterMspt must be in [1.0, 200.0]");
            }
            if (!Double.isFinite(entityOverflowExitMspt) || entityOverflowExitMspt < 0.5D || entityOverflowExitMspt >= entityOverflowEnterMspt) {
                throw new IllegalArgumentException("entityOverflowExitMspt must be in [0.5, entityOverflowEnterMspt)");
            }
            if (!Double.isFinite(entityOverflowEmergencyMspt) || entityOverflowEmergencyMspt < entityOverflowEnterMspt || entityOverflowEmergencyMspt > 250.0D) {
                throw new IllegalArgumentException("entityOverflowEmergencyMspt must be in [entityOverflowEnterMspt, 250.0]");
            }
            if (entityOverflowStartDistance < 0 || entityOverflowStartDistance > 128) {
                throw new IllegalArgumentException("entityOverflowStartDistance must be in [0, 128]");
            }
            if (entityOverflowMaxTickInterval < 2 || entityOverflowMaxTickInterval > 20) {
                throw new IllegalArgumentException("entityOverflowMaxTickInterval must be in [2, 20]");
            }
            entityK4Mode = entityK4Mode == null ? "overflow" : entityK4Mode.trim().toLowerCase(java.util.Locale.ROOT);
            if (!"overflow".equals(entityK4Mode) && !"always".equals(entityK4Mode)) {
                entityK4Mode = "overflow";
            }
            if (!Double.isFinite(entityK4EnterMspt) || entityK4EnterMspt < 1.0D || entityK4EnterMspt > 200.0D) {
                throw new IllegalArgumentException("entityK4EnterMspt must be in [1.0, 200.0]");
            }
            if (!Double.isFinite(entityK4ExitMspt) || entityK4ExitMspt < 0.5D || entityK4ExitMspt >= entityK4EnterMspt) {
                throw new IllegalArgumentException("entityK4ExitMspt must be in [0.5, entityK4EnterMspt)");
            }
            if (entityK4MaxHorizon < 1 || entityK4MaxHorizon > 32) {
                throw new IllegalArgumentException("entityK4MaxHorizon must be in [1, 32]");
            }
            if (entityK4StuckCooldownTicks < 10 || entityK4StuckCooldownTicks > 400) {
                throw new IllegalArgumentException("entityK4StuckCooldownTicks must be in [10, 400]");
            }
            entityK4WeightsPath = entityK4WeightsPath == null ? "" : entityK4WeightsPath.trim();
            entityK4Backend = entityK4Backend == null || entityK4Backend.isBlank()
                ? "auto"
                : entityK4Backend.trim().toLowerCase(java.util.Locale.ROOT);
            if (!"auto".equals(entityK4Backend)
                && !"npu".equals(entityK4Backend)
                && !"vnni".equals(entityK4Backend)
                && !"cpu".equals(entityK4Backend)
                && !"gpu".equals(entityK4Backend)
                && !"vulkan".equals(entityK4Backend)
                && !"java".equals(entityK4Backend)) {
                throw new IllegalArgumentException(
                    "entityK4Backend must be one of auto|npu|vnni|cpu|gpu|vulkan|java, got " + entityK4Backend
                );
            }
        }

        public long maxSteadyStateVramBytes() {
            return Math.max(1L, (this.maxTotalVramBytes * this.steadyStateMaxVramSharePct) / 100L);
        }

        public static ArbiterPolicy fromGlobalConfig(final @Nullable GoldLeafConfig cfg) {
            return fromConfig(cfg != null ? cfg.compute : null, cfg != null ? cfg.entities : null);
        }

        public static ArbiterPolicy fromConfig(final GoldLeafConfig.@Nullable Compute computeCfg) {
            return fromConfig(computeCfg, null);
        }

        public static ArbiterPolicy fromConfig(
            final GoldLeafConfig.@Nullable Compute computeCfg,
            final GoldLeafConfig.@Nullable Entities entitiesCfg
        ) {
            final long totalVram = computeCfg != null && computeCfg.maxTotalVramBytes > 0L
                ? computeCfg.maxTotalVramBytes
                : 256L * 1024L * 1024L;
            final boolean computeEnabled = computeCfg == null || computeCfg.enabled;
            final GoldLeafConfig.Compute.@Nullable Arbiter arb = computeCfg != null ? computeCfg.arbiter : null;
            final GoldLeafConfig.Entities ent = entitiesCfg != null ? entitiesCfg : new GoldLeafConfig.Entities();
            final GoldLeafConfig.Entities.Advanced entAdv = ent.advanced != null
                ? ent.advanced
                : new GoldLeafConfig.Entities.Advanced();

            final String normalizedBackend = entAdv.backend != null
                ? entAdv.backend.trim().toLowerCase(java.util.Locale.ROOT)
                : "auto";
            final String safeBackend = ("gpu".equals(normalizedBackend) || "cpu".equals(normalizedBackend))
                ? normalizedBackend
                : "auto";

            final String normalizedFastPath = ent.fastPathfinding != null
                ? ent.fastPathfinding.trim().toLowerCase(java.util.Locale.ROOT)
                : "off";
            final boolean fastPathEnabled = "under-load".equals(normalizedFastPath) || "always".equals(normalizedFastPath);
            final String fastPathInternalMode = "always".equals(normalizedFastPath) ? "always" : "overflow";

            final double clampedEnter = Double.isFinite(entAdv.throttleEnterMspt)
                ? Math.max(1.0D, Math.min(200.0D, entAdv.throttleEnterMspt))
                : 42.0D;
            final double clampedExit = Double.isFinite(entAdv.throttleExitMspt)
                ? Math.max(0.5D, Math.min(clampedEnter - 0.5D, entAdv.throttleExitMspt))
                : Math.min(36.0D, clampedEnter - 0.5D);
            final double clampedEmergency = Double.isFinite(entAdv.throttleEmergencyMspt)
                ? Math.max(clampedEnter, Math.min(250.0D, entAdv.throttleEmergencyMspt))
                : Math.max(48.0D, clampedEnter);
            final double clampedK4Enter = Double.isFinite(entAdv.fastPathEnterMspt)
                ? Math.max(1.0D, Math.min(200.0D, entAdv.fastPathEnterMspt))
                : 35.0D;
            final double clampedK4Exit = Double.isFinite(entAdv.fastPathExitMspt)
                ? Math.max(0.5D, Math.min(clampedK4Enter - 0.5D, entAdv.fastPathExitMspt))
                : Math.min(30.0D, clampedK4Enter - 0.5D);

            final String normalizedK4Backend = entAdv.k4Backend != null
                ? entAdv.k4Backend.trim().toLowerCase(java.util.Locale.ROOT)
                : "auto";
            final String safeK4Backend = ("npu".equals(normalizedK4Backend)
                || "vnni".equals(normalizedK4Backend)
                || "cpu".equals(normalizedK4Backend)
                || "gpu".equals(normalizedK4Backend)
                || "vulkan".equals(normalizedK4Backend)
                || "java".equals(normalizedK4Backend))
                ? normalizedK4Backend
                : "auto";

            if (arb == null) {
                return new ArbiterPolicy(
                    computeEnabled,
                    TimeUnit.MILLISECONDS.toNanos(250L),
                    60,
                    totalVram,
                    TimeUnit.MILLISECONDS.toNanos(2L),
                    2,
                    50,
                    computeEnabled,
                    16,
                    false,
                    16,
                    false,
                    4,
                    false,
                    4,
                    false,
                    10000,
                    ent.gpuAcceleration,
                    Math.max(1, entAdv.minEntities),
                    Math.max(256, Math.min(65536, entAdv.maxEntitiesPerRegion)),
                    safeBackend,
                    ent.throttleDistantAiUnderLoad,
                    clampedEnter,
                    clampedExit,
                    clampedEmergency,
                    Math.max(0, Math.min(128, entAdv.throttleStartDistance)),
                    Math.max(2, Math.min(20, entAdv.throttleMaxInterval)),
                    fastPathEnabled,
                    fastPathInternalMode,
                    clampedK4Enter,
                    clampedK4Exit,
                    ent.protectMobFarms,
                    Math.max(1, Math.min(32, entAdv.fastPathMaxSteps)),
                    Math.max(10, Math.min(400, entAdv.fastPathRetryCooldownTicks)),
                    entAdv.fastPathWeightsFile != null ? entAdv.fastPathWeightsFile : "",
                    safeK4Backend
                );
            }
            return new ArbiterPolicy(
                computeEnabled && arb.enabled,
                TimeUnit.MILLISECONDS.toNanos(Math.max(50, arb.worldgenQuietWindowMs)),
                Math.max(10, Math.min(90, arb.steadyStateMaxVramSharePct)),
                totalVram,
                TimeUnit.MILLISECONDS.toNanos(Math.max(1, Math.min(10, arb.p2MaxDispatchMs))),
                2,
                Math.max(0, Math.min(80, arb.pacerMaxLendPct)),
                arb.autosaveLcaPackEnabled,
                Math.max(1, arb.autosaveLcaPackMinSections),
                arb.antiXrayEnabled,
                Math.max(1, arb.antiXrayMinSections),
                arb.dynamicLightEnabled,
                Math.max(1, arb.dynamicLightMinChunks),
                arb.massExplosionEnabled,
                Math.max(1, arb.massExplosionMinBatch),
                arb.trackerBroadphaseEnabled,
                Math.max(1, arb.trackerBroadphaseMinPairs),
                ent.gpuAcceleration,
                Math.max(1, entAdv.minEntities),
                Math.max(256, Math.min(65536, entAdv.maxEntitiesPerRegion)),
                safeBackend,
                ent.throttleDistantAiUnderLoad,
                clampedEnter,
                clampedExit,
                clampedEmergency,
                Math.max(0, Math.min(128, entAdv.throttleStartDistance)),
                Math.max(2, Math.min(20, entAdv.throttleMaxInterval)),
                fastPathEnabled,
                fastPathInternalMode,
                clampedK4Enter,
                clampedK4Exit,
                ent.protectMobFarms,
                Math.max(1, Math.min(32, entAdv.fastPathMaxSteps)),
                Math.max(10, Math.min(400, entAdv.fastPathRetryCooldownTicks)),
                entAdv.fastPathWeightsFile != null ? entAdv.fastPathWeightsFile : "",
                safeK4Backend
            );
        }
    }

    /**
     * Idempotent resource lease released automatically via try-with-resources ({@code S-002}).
     */
    public interface Lease extends AutoCloseable {
        PriorityLane lane();

        long reservedVramBytes();

        boolean isClosed();

        default void closeAt(final long nowNanos) {
            close();
        }

        @Override
        void close();
    }

    /**
     * Result of a GPU dispatch admission request.
     */
    public record DispatchAdmission(
        boolean admittedGpu,
        SpillReason spillReason,
        @Nullable Lease lease
    ) {
        public static DispatchAdmission admitted(final Lease lease) {
            return new DispatchAdmission(true, SpillReason.NONE, Objects.requireNonNull(lease, "lease"));
        }

        public static DispatchAdmission spill(final SpillReason reason) {
            return new DispatchAdmission(false, Objects.requireNonNull(reason, "reason"), null);
        }
    }

    /**
     * Point-in-time telemetry snapshot for diagnostics and verification tests.
     */
    public record ArbiterSnapshot(
        int activeP0Dispatches,
        int activeWorldgenWaves,
        int activeP2Dispatches,
        int activeP3Dispatches,
        long activeWorldgenVramBytes,
        long activeSteadyStateVramBytes,
        long p0Admitted,
        long p1Admitted,
        long p2Admitted,
        long p2SpilledCpu,
        long p3Admitted,
        long p3SpilledCpu,
        long p3StepDownSignals
    ) {
    }

    private record CachedConfigPolicy(@Nullable GoldLeafConfig config, ArbiterPolicy policy) {}

    private static final AtomicReference<@Nullable CachedConfigPolicy> CACHED_GLOBAL_POLICY = new AtomicReference<>();

    private static final GoldLeafWorkloadArbiter GLOBAL = new GoldLeafWorkloadArbiter(() -> {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final CachedConfigPolicy cached = CACHED_GLOBAL_POLICY.get();
        if (cached != null && cached.config() == cfg) {
            return cached.policy();
        }
        final ArbiterPolicy rebuilt = ArbiterPolicy.fromGlobalConfig(cfg);
        CACHED_GLOBAL_POLICY.compareAndSet(cached, new CachedConfigPolicy(cfg, rebuilt));
        return rebuilt;
    });

    public static void invalidateGlobalPolicyCache() {
        CACHED_GLOBAL_POLICY.set(null);
    }

    private static final int P2_ANTI_STARVATION_SPILL_THRESHOLD = 8;

    private final Supplier<ArbiterPolicy> policySupplier;

    private final AtomicInteger activeP0 = new AtomicInteger(0);
    private final AtomicInteger activeP1 = new AtomicInteger(0);
    private final AtomicInteger activeP2 = new AtomicInteger(0);
    private final AtomicInteger activeP3 = new AtomicInteger(0);
    private final AtomicInteger consecutiveP2WorldgenSpills = new AtomicInteger(0);

    private final AtomicLong lastWorldgenActiveNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong activeWorldgenVramBytes = new AtomicLong(0L);
    private final AtomicLong activeSteadyStateVramBytes = new AtomicLong(0L);

    private final AtomicLong p0Admitted = new AtomicLong(0L);
    private final AtomicLong p1Admitted = new AtomicLong(0L);
    private final AtomicLong p2Admitted = new AtomicLong(0L);
    private final AtomicLong p2SpilledCpu = new AtomicLong(0L);
    private final AtomicLong p3Admitted = new AtomicLong(0L);
    private final AtomicLong p3SpilledCpu = new AtomicLong(0L);
    private final AtomicLong p3StepDownSignals = new AtomicLong(0L);

    public GoldLeafWorkloadArbiter(final ArbiterPolicy policy) {
        this(() -> Objects.requireNonNull(policy, "policy"));
    }

    public GoldLeafWorkloadArbiter(final Supplier<ArbiterPolicy> policySupplier) {
        this.policySupplier = Objects.requireNonNull(policySupplier, "policySupplier");
    }

    public static GoldLeafWorkloadArbiter global() {
        return GLOBAL;
    }

    public ArbiterPolicy currentPolicy() {
        return this.policySupplier.get();
    }

    /**
     * Marks a {@code P1_WORLDGEN} wave active using the current wall-clock monotonic timestamp
     * and returns an idempotent {@link Lease} ({@code S-002}).
     */
    public Lease enterWorldgenWave(final long estimatedVramBytes) {
        return enterWorldgenWaveInternal(estimatedVramBytes, System.nanoTime(), true);
    }

    /**
     * Marks a {@code P1_WORLDGEN} wave active at an explicit deterministic timestamp {@code nowNanos}
     * and returns an idempotent {@link Lease} ({@code S-002}).
     */
    public Lease enterWorldgenWave(final long estimatedVramBytes, final long nowNanos) {
        return enterWorldgenWaveInternal(estimatedVramBytes, nowNanos, false);
    }

    private Lease enterWorldgenWaveInternal(
        final long estimatedVramBytes,
        final long nowNanos,
        final boolean useWallClockOnClose
    ) {
        final long vram = Math.max(0L, estimatedVramBytes);
        this.activeP1.incrementAndGet();
        recordMonotonicTimestamp(this.lastWorldgenActiveNanos, nowNanos);
        if (vram > 0L) {
            this.activeWorldgenVramBytes.addAndGet(vram);
        }
        this.p1Admitted.incrementAndGet();
        return new ActiveLease(PriorityLane.P1_WORLDGEN, vram, true, useWallClockOnClose);
    }

    /**
     * Returns {@code true} when no {@code P1_WORLDGEN} waves are active and the configured
     * {@code worldgen-quiet-window-ms} has elapsed since the last worldgen wave activity.
     */
    public boolean isWorldgenQuiescent(final long nowNanos) {
        if (this.activeP1.get() > 0) {
            return false;
        }
        final long last = this.lastWorldgenActiveNanos.get();
        if (last == Long.MIN_VALUE) {
            return true;
        }
        final long quietWindow = this.policySupplier.get().worldgenQuietWindowNanos();
        return (nowNanos - last) >= quietWindow;
    }

    /**
     * Returns {@code true} if {@code P3_PACED_ECOSYSTEM} sessions should step down cadence due
     * to active {@code P0_CRITICAL_BURST} or {@code P1_WORLDGEN} utilization.
     */
    public boolean shouldStepDownP3(final long nowNanos) {
        if (!this.policySupplier.get().enabled()) {
            return false;
        }
        final boolean busy = this.activeP0.get() > 0 || !isWorldgenQuiescent(nowNanos);
        if (busy) {
            this.p3StepDownSignals.incrementAndGet();
        }
        return busy;
    }

    /**
     * Attempts lock-free GPU dispatch admission for {@code lane}. When admitted, the caller MUST
     * close the returned {@link DispatchAdmission#lease()} in a {@code try-with-resources} block
     * ({@code S-002}). When spilled, the caller executes directly on Tier 1/Tier 0 CPU ({@code S-004}).
     */
    public DispatchAdmission tryAcquireGpuDispatch(
        final PriorityLane lane,
        final long estimatedVramBytes,
        final int batchSize,
        final int minBatchThreshold,
        final @Nullable OpenClFailureCircuitBreaker circuitBreaker,
        final long nowNanos
    ) {
        Objects.requireNonNull(lane, "lane");
        final ArbiterPolicy policy = this.policySupplier.get();
        final long vram = Math.max(0L, estimatedVramBytes);

        if (circuitBreaker != null && circuitBreaker.state() == OpenClFailureCircuitBreaker.State.OPEN) {
            recordSpill(lane);
            return DispatchAdmission.spill(SpillReason.CIRCUIT_BREAKER_OPEN);
        }
        if (batchSize < Math.max(1, minBatchThreshold)) {
            recordSpill(lane);
            return DispatchAdmission.spill(SpillReason.BELOW_BATCH_THRESHOLD);
        }

        if (lane == PriorityLane.P1_WORLDGEN) {
            if (!tryReserveWorldgenVram(vram, policy.maxTotalVramBytes())) {
                return DispatchAdmission.spill(SpillReason.VRAM_BUDGET_EXCEEDED);
            }
            this.activeP1.incrementAndGet();
            recordMonotonicTimestamp(this.lastWorldgenActiveNanos, nowNanos);
            this.p1Admitted.incrementAndGet();
            return DispatchAdmission.admitted(new ActiveLease(PriorityLane.P1_WORLDGEN, vram, true, false));
        }

        if (!policy.enabled()) {
            // When arbiter is disabled, P0/P3 still respect circuit breaker and batch threshold
            // while P2 steady-state offloads spill to CPU.
            if (lane == PriorityLane.P2_STEADY_STATE_IO_NET) {
                recordSpill(lane);
                return DispatchAdmission.spill(SpillReason.ARBITER_DISABLED);
            }
            return acquireUnarbited(lane, vram);
        }

        if (lane == PriorityLane.P0_CRITICAL_BURST) {
            if (!tryReserveSteadyStateVram(vram, policy.maxTotalVramBytes(), true)) {
                return DispatchAdmission.spill(SpillReason.VRAM_BUDGET_EXCEEDED);
            }
            this.activeP0.incrementAndGet();
            this.p0Admitted.incrementAndGet();
            return DispatchAdmission.admitted(new ActiveLease(PriorityLane.P0_CRITICAL_BURST, vram, false, false));
        }

        if (lane == PriorityLane.P2_STEADY_STATE_IO_NET) {
            if (this.activeP0.get() > 0) {
                this.p2SpilledCpu.incrementAndGet();
                return DispatchAdmission.spill(SpillReason.P0_BURST_PREEMPTED);
            }
            if (!isWorldgenQuiescent(nowNanos)) {
                if (this.activeP1.get() > 0 || !tryClaimP2AntiStarvationSlot()) {
                    this.consecutiveP2WorldgenSpills.incrementAndGet();
                    this.p2SpilledCpu.incrementAndGet();
                    return DispatchAdmission.spill(SpillReason.WORLDGEN_ACTIVE_PREEMPTED);
                }
            } else {
                this.consecutiveP2WorldgenSpills.set(0);
            }
            if (!tryIncrementCapped(this.activeP2, policy.maxConcurrentP2Dispatches())) {
                this.p2SpilledCpu.incrementAndGet();
                return DispatchAdmission.spill(SpillReason.P2_QUEUE_SATURATED);
            }
            if (!tryReserveSteadyStateVram(vram, policy.maxSteadyStateVramBytes(), false)) {
                this.activeP2.decrementAndGet();
                this.p2SpilledCpu.incrementAndGet();
                return DispatchAdmission.spill(SpillReason.VRAM_BUDGET_EXCEEDED);
            }
            this.p2Admitted.incrementAndGet();
            return DispatchAdmission.admitted(new ActiveLease(PriorityLane.P2_STEADY_STATE_IO_NET, vram, false, false));
        }

        // P3_PACED_ECOSYSTEM: preempted immediately during P0 bursts; bounded by steady-state VRAM share.
        if (this.activeP0.get() > 0) {
            this.p3SpilledCpu.incrementAndGet();
            return DispatchAdmission.spill(SpillReason.P0_BURST_PREEMPTED);
        }
        if (!tryReserveSteadyStateVram(vram, policy.maxSteadyStateVramBytes(), false)) {
            this.p3SpilledCpu.incrementAndGet();
            return DispatchAdmission.spill(SpillReason.VRAM_BUDGET_EXCEEDED);
        }
        this.activeP3.incrementAndGet();
        this.p3Admitted.incrementAndGet();
        return DispatchAdmission.admitted(new ActiveLease(PriorityLane.P3_PACED_ECOSYSTEM, vram, false, false));
    }

    public ArbiterSnapshot snapshot() {
        return new ArbiterSnapshot(
            this.activeP0.get(),
            this.activeP1.get(),
            this.activeP2.get(),
            this.activeP3.get(),
            this.activeWorldgenVramBytes.get(),
            this.activeSteadyStateVramBytes.get(),
            this.p0Admitted.get(),
            this.p1Admitted.get(),
            this.p2Admitted.get(),
            this.p2SpilledCpu.get(),
            this.p3Admitted.get(),
            this.p3SpilledCpu.get(),
            this.p3StepDownSignals.get()
        );
    }

    private DispatchAdmission acquireUnarbited(final PriorityLane lane, final long vram) {
        if (lane == PriorityLane.P0_CRITICAL_BURST) {
            this.activeP0.incrementAndGet();
            this.p0Admitted.incrementAndGet();
        } else {
            this.activeP3.incrementAndGet();
            this.p3Admitted.incrementAndGet();
        }
        if (vram > 0L) {
            this.activeSteadyStateVramBytes.addAndGet(vram);
        }
        return DispatchAdmission.admitted(new ActiveLease(lane, vram, false, false));
    }

    private void recordSpill(final PriorityLane lane) {
        if (lane == PriorityLane.P2_STEADY_STATE_IO_NET) {
            this.p2SpilledCpu.incrementAndGet();
        } else if (lane == PriorityLane.P3_PACED_ECOSYSTEM) {
            this.p3SpilledCpu.incrementAndGet();
        }
    }

    private boolean tryReserveWorldgenVram(final long requested, final long totalCap) {
        if (requested <= 0L) {
            return true;
        }
        while (true) {
            final long currentWorldgen = this.activeWorldgenVramBytes.get();
            final long currentSteady = this.activeSteadyStateVramBytes.get();
            if (currentWorldgen + currentSteady > totalCap - requested) {
                return false;
            }
            if (this.activeWorldgenVramBytes.compareAndSet(currentWorldgen, currentWorldgen + requested)) {
                return true;
            }
        }
    }

    private boolean tryClaimP2AntiStarvationSlot() {
        while (true) {
            final int spills = this.consecutiveP2WorldgenSpills.get();
            if (spills < P2_ANTI_STARVATION_SPILL_THRESHOLD) {
                return false;
            }
            if (this.consecutiveP2WorldgenSpills.compareAndSet(spills, 0)) {
                return true;
            }
        }
    }

    private boolean tryReserveSteadyStateVram(final long requested, final long steadyLimit, final boolean allowFullBudget) {
        if (requested <= 0L) {
            return true;
        }
        final long totalCap = this.policySupplier.get().maxTotalVramBytes();
        final long effectiveCap = allowFullBudget ? totalCap : Math.min(steadyLimit, totalCap);
        while (true) {
            final long currentSteady = this.activeSteadyStateVramBytes.get();
            final long currentWorldgen = this.activeWorldgenVramBytes.get();
            if (currentSteady > effectiveCap - requested) {
                return false;
            }
            if (currentSteady + currentWorldgen > totalCap - requested) {
                return false;
            }
            if (this.activeSteadyStateVramBytes.compareAndSet(currentSteady, currentSteady + requested)) {
                return true;
            }
        }
    }

    private static boolean tryIncrementCapped(final AtomicInteger counter, final int maxExclusiveOrInclusiveCap) {
        while (true) {
            final int cur = counter.get();
            if (cur >= maxExclusiveOrInclusiveCap) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    private static void recordMonotonicTimestamp(final AtomicLong target, final long nowNanos) {
        while (true) {
            final long prev = target.get();
            if (prev != Long.MIN_VALUE && nowNanos <= prev) {
                return;
            }
            if (target.compareAndSet(prev, nowNanos)) {
                return;
            }
        }
    }

    private static void decrementNonNegative(final AtomicInteger counter) {
        while (true) {
            final int cur = counter.get();
            if (cur <= 0) {
                return;
            }
            if (counter.compareAndSet(cur, cur - 1)) {
                return;
            }
        }
    }

    private static void subtractNonNegative(final AtomicLong counter, final long delta) {
        if (delta <= 0L) {
            return;
        }
        while (true) {
            final long cur = counter.get();
            final long next = Math.max(0L, cur - delta);
            if (counter.compareAndSet(cur, next)) {
                return;
            }
        }
    }

    private final class ActiveLease implements Lease {
        private final PriorityLane lane;
        private final long reservedVramBytes;
        private final boolean worldgenVramPool;
        private final boolean useWallClockOnClose;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private ActiveLease(
            final PriorityLane lane,
            final long reservedVramBytes,
            final boolean worldgenVramPool,
            final boolean useWallClockOnClose
        ) {
            this.lane = lane;
            this.reservedVramBytes = reservedVramBytes;
            this.worldgenVramPool = worldgenVramPool;
            this.useWallClockOnClose = useWallClockOnClose;
        }

        @Override
        public PriorityLane lane() {
            return this.lane;
        }

        @Override
        public long reservedVramBytes() {
            return this.reservedVramBytes;
        }

        @Override
        public boolean isClosed() {
            return this.closed.get();
        }

        @Override
        public void closeAt(final long nowNanos) {
            release(nowNanos, true);
        }

        @Override
        public void close() {
            release(this.useWallClockOnClose ? System.nanoTime() : Long.MIN_VALUE, this.useWallClockOnClose);
        }

        private void release(final long closeNowNanos, final boolean updateTimestamp) {
            if (!this.closed.compareAndSet(false, true)) {
                return;
            }
            if (this.worldgenVramPool) {
                subtractNonNegative(GoldLeafWorkloadArbiter.this.activeWorldgenVramBytes, this.reservedVramBytes);
            } else {
                subtractNonNegative(GoldLeafWorkloadArbiter.this.activeSteadyStateVramBytes, this.reservedVramBytes);
            }
            switch (this.lane) {
                case P0_CRITICAL_BURST -> decrementNonNegative(GoldLeafWorkloadArbiter.this.activeP0);
                case P1_WORLDGEN -> {
                    if (updateTimestamp) {
                        recordMonotonicTimestamp(GoldLeafWorkloadArbiter.this.lastWorldgenActiveNanos, closeNowNanos);
                    }
                    decrementNonNegative(GoldLeafWorkloadArbiter.this.activeP1);
                }
                case P2_STEADY_STATE_IO_NET -> decrementNonNegative(GoldLeafWorkloadArbiter.this.activeP2);
                case P3_PACED_ECOSYSTEM -> decrementNonNegative(GoldLeafWorkloadArbiter.this.activeP3);
            }
        }
    }
}
