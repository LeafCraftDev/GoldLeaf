package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.config.HardwareEnvelope;
import dev.leafcraft.goldleaf.threading.TickThreadAutoTuner;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic boot-time Moonrise generation worker thread resolver coordinated with
 * {@link TickThreadAutoTuner} ({@code goldleaf-ADR-003}, {@code goldleaf-ADR-004} §2.1).
 *
 * <p>Ensures background worldgen workers do not starve active Folia region tick threads on
 * 4–8 core floor machines while preserving explicit {@code configWorkerThreads > 0} overrides
 * and scaling cleanly on workstation/ceiling hardware. Sizing is purely boot-time and
 * deterministic (never driven by live telemetry).</p>
 */
public final class WorldgenWorkerPacer {

    private WorldgenWorkerPacer() {
    }

    public static int resolveWorkerThreads(
        final int configuredWorkerThreads,
        final @Nullable GoldLeafConfig config,
        final HardwareEnvelope envelope
    ) {
        if (configuredWorkerThreads > 0) {
            return configuredWorkerThreads;
        }

        final int totalCores = Math.max(1, envelope.logicalCores());
        final GoldLeafConfig effectiveConfig = config != null ? config : GoldLeafConfig.defaults();
        final GoldLeafConfig.Worldgen worldgen = effectiveConfig.worldgen != null
            ? effectiveConfig.worldgen
            : new GoldLeafConfig.Worldgen();

        if (!worldgen.autoPaceGenerationWorkers) {
            return resolveUpstreamMoonriseWorkers(totalCores);
        }

        final int tickThreads = TickThreadAutoTuner.resolveTickThreads(-1, effectiveConfig, envelope);
        if (worldgen.smtHeadroomPacing) {
            return computeSmtHeadroomWorkerThreads(totalCores, tickThreads);
        }
        return computePacedWorkerThreads(totalCores, tickThreads);
    }

    public static int resolveUpstreamMoonriseWorkers(final int totalCores) {
        final int halfCores = Math.max(1, totalCores) / 2;
        if (halfCores <= 4) {
            return halfCores <= 3 ? 1 : 2;
        }
        return halfCores / 2;
    }

    static int computePacedWorkerThreads(final int totalCores, final int tickThreads) {
        if (totalCores <= 4) {
            return 1;
        }
        final int remainingForWorkers = Math.max(1, totalCores - Math.max(1, tickThreads) - 1);
        return Math.max(2, Math.min(remainingForWorkers, totalCores / 2));
    }

    static int computeSmtHeadroomWorkerThreads(final int totalCores, final int tickThreads) {
        final int basePaced = computePacedWorkerThreads(totalCores, tickThreads);
        if (totalCores < 8) {
            return basePaced;
        }
        final int estimatedPhysicalCores = Math.max(2, totalCores / 2);
        final int physicalHeadroom = Math.max(2, estimatedPhysicalCores - Math.max(1, tickThreads));
        return Math.min(basePaced, physicalHeadroom);
    }

    /**
     * Deterministic boot-time thread count for the dedicated Tier-1 Native CPU spillover executor
     * shared by GPU terrain accelerators ({@code goldleaf-ADR-029}, {@code goldleaf-ADR-053}).
     *
     * <p>Honors explicit {@code configuredSpilloverThreads > 0} overrides (clamped to {@code [1, 64]})
     * and otherwise mirrors {@link #resolveWorkerThreads(int, GoldLeafConfig, HardwareEnvelope)} so
     * Tier-1 spillover saturates the CPU worldgen envelope without starving Folia region ticks.</p>
     */
    public static int resolveTier1SpilloverThreads(
        final int configuredSpilloverThreads,
        final @Nullable GoldLeafConfig config,
        final HardwareEnvelope envelope
    ) {
        if (configuredSpilloverThreads > 0) {
            return Math.min(64, configuredSpilloverThreads);
        }
        final int paced = resolveWorkerThreads(0, config, envelope);
        return Math.max(1, Math.min(64, paced));
    }

    /**
     * Deterministic boot-time thread count for per-GPU {@code hostApplyExecutor} writeback pools
     * once heavy Tier-1 Native CPU compute is isolated onto the dedicated spillover executor.
     */
    public static int resolveHostApplyThreads(
        final int configuredApplyThreads,
        final int totalCores,
        final int deviceCount
    ) {
        final int safeDevices = Math.max(1, deviceCount);
        if (configuredApplyThreads > 0) {
            return Math.max(2, Math.min(64, configuredApplyThreads) / safeDevices);
        }
        final int safeCores = Math.max(1, totalCores);
        return Math.max(2, Math.min(8, safeCores / (4 * safeDevices)));
    }
}
