package io.papermc.paper.spi;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for the opt-in Hybrid C11 Slab Parallel Mob Engine ({@code goldleaf-ADR-041}).
 *
 * <p>Defaults to disabled ({@code provider == null}) so {@code ServerLevel#tick} incurs zero
 * overhead and runs exact vanilla {@code forEachTickingEntity} when disabled.</p>
 */
public final class ParallelMobEngineSpi {

    public interface Provider {
        /**
         * Runs one parallel C11 simulation pass for eligible {@code !isFarmExempt} ground mobs
         * in the current Folia region and commits {@code GL_MOB_OUT_COMMIT_OK} updates serially
         * on the owning {@code TickThread}.
         *
         * @param level     owning server level
         * @param worldData current Folia region world data
         * @return number of mobs committed by C11 in this tick (each marked via
         *     {@code Mob#paper$setParallelC11Ticked(true)}); {@code 0} when inactive or failed closed
         */
        int runParallelMobPass(ServerLevel level, RegionizedWorldData worldData);

        /**
         * Runs Phase-Split Read-Only parallel entity pre-passes (Brain sensors and C11 A*
         * pathfinding) for the current region tick, installing 1-tick-valid results on the
         * owning {@code TickThread}.
         *
         * @param level     owning server level
         * @param worldData current Folia region world data
         * @return total pre-solved sensor/pathfinding entries installed for this tick
         */
        default int runParallelEntityPrePasses(final ServerLevel level, final RegionizedWorldData worldData) {
            return 0;
        }

        /**
         * Unconditionally clears any unconsumed 1-tick pre-pass slots after
         * {@code forEachTickingEntity} completes ({@code S-002}).
         */
        default void clearParallelEntityPrePasses() {
        }
    }

    private static volatile @Nullable Provider provider;

    private ParallelMobEngineSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static int runParallelMobPass(final ServerLevel level, final RegionizedWorldData worldData) {
        final Provider p = provider;
        return p == null ? 0 : p.runParallelMobPass(level, worldData);
    }

    public static int runParallelEntityPrePasses(final ServerLevel level, final RegionizedWorldData worldData) {
        final Provider p = provider;
        return p == null ? 0 : p.runParallelEntityPrePasses(level, worldData);
    }

    public static void clearParallelEntityPrePasses() {
        final Provider p = provider;
        if (p != null) {
            p.clearParallelEntityPrePasses();
        }
    }
}
