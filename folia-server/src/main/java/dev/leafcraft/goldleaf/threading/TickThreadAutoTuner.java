package dev.leafcraft.goldleaf.threading;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.config.HardwareEnvelope;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic Folia tick-thread resolver for GoldLeaf.
 * Preserves explicit {@code paper-global.yml} overrides and upstream Folia behavior
 * when disabled, while unlocking multi-region parallelism on 4–8+ core workstations.
 */
public final class TickThreadAutoTuner {

    private TickThreadAutoTuner() {
    }

    public static int resolveTickThreads(
        final int configuredThreads,
        final @Nullable GoldLeafConfig config,
        final HardwareEnvelope envelope
    ) {
        if (configuredThreads > 0) {
            return configuredThreads;
        }

        final int totalCores = envelope.logicalCores();
        final GoldLeafConfig effectiveConfig = config != null ? config : GoldLeafConfig.defaults();
        final GoldLeafConfig.Threading threading = effectiveConfig.threading != null
            ? effectiveConfig.threading
            : new GoldLeafConfig.Threading();

        if (!threading.autoTuneWorkstation) {
            return resolveUpstreamFoliaThreads(totalCores);
        }

        int resolved = computeWorkstationAwareThreads(totalCores);
        final int minThreads = Math.max(1, threading.minAutoThreads);
        resolved = Math.max(minThreads, resolved);
        if (threading.maxAutoThreads > 0) {
            resolved = Math.min(threading.maxAutoThreads, resolved);
        }
        return Math.max(1, resolved);
    }

    public static int resolveUpstreamFoliaThreads(final int totalCores) {
        final int halfCores = Math.max(1, totalCores) / 2;
        if (halfCores <= 4) {
            return 1;
        }
        return halfCores / 4;
    }

    static int computeWorkstationAwareThreads(final int totalCores) {
        if (totalCores <= 3) {
            return 1;
        }
        if (totalCores <= 8) {
            return Math.max(2, totalCores / 2);
        }
        if (totalCores <= 16) {
            return 4;
        }
        return Math.max(4, totalCores / 4);
    }

    /**
     * Resolves Netty I/O event-loop threads for workstation and multi-CCD servers.
     *
     * <p>Preserves any explicit non-default {@code spigot.yml} {@code settings.netty-threads}
     * override ({@code != 4}) verbatim. When {@code threading.auto-tune-workstation} is enabled
     * and the Spigot default ({@code 4}) or unset ({@code <= 0}) value is active, scales to
     * {@code clamp(logicalCores / 2, 4, 16)} so dense broadcasts do not saturate 4 Netty threads
     * on 16–64 thread machines ({@code goldleaf-ADR-050}).</p>
     *
     * @param configuredThreads thread count from {@code io.netty.eventLoopThreads} ({@code <= 0} if unset)
     * @param config            loaded GoldLeaf config, or {@code null} for defaults
     * @param envelope          detected host hardware envelope
     * @return resolved positive Netty I/O thread count
     */
    public static int resolveNettyThreads(
        final int configuredThreads,
        final @Nullable GoldLeafConfig config,
        final HardwareEnvelope envelope
    ) {
        if (configuredThreads > 0 && configuredThreads != 4) {
            return configuredThreads;
        }
        final GoldLeafConfig effectiveConfig = config != null ? config : GoldLeafConfig.defaults();
        final GoldLeafConfig.Threading threading = effectiveConfig.threading != null
            ? effectiveConfig.threading
            : new GoldLeafConfig.Threading();
        if (!threading.autoTuneWorkstation) {
            return configuredThreads > 0 ? configuredThreads : 4;
        }
        final int totalCores = Math.max(1, envelope.logicalCores());
        return Math.min(16, Math.max(4, totalCores / 2));
    }
}
