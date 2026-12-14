package io.papermc.paper.threadedregions.spi;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 listener invoked at one of the six deterministic per-region tick phase boundaries
 * managed by {@link RegionTickPhaseSpi} ({@code goldleaf-ADR-046}, {@code REGION-03}).
 *
 * <p>Executes strictly on the owning Folia region {@code TickThread} ({@code F-001}) with zero
 * per-tick wrapper allocation.</p>
 *
 * @governedBy goldleaf-ADR-046, ADR-115
 * @trace REGION-03, REGION-07, F-001, S-002, S-004
 */
@FunctionalInterface
public interface RegionTickPhaseListener {

    /**
     * Invoked when the owning region reaches the subscribed {@link RegionTickPhaseSpi.Phase}.
     *
     * @param level          ticking server level
     * @param region         owning Folia region metadata (may be {@code null} in synthetic tests)
     * @param worldData      owning region's {@link RegionizedWorldData}
     * @param tickStartNanos monotonic {@link System#nanoTime()} timestamp captured at {@code ON_TICK_START}
     */
    void onPhase(
        ServerLevel level,
        TickRegions.@Nullable TickRegionData region,
        RegionizedWorldData worldData,
        long tickStartNanos
    );
}
