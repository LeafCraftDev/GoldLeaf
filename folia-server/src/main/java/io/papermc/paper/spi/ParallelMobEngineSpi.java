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
         * @return number of mobs committed by C11 in this tick (each marked via
         *     {@code Mob#paper$setParallelC11Ticked(true)}); {@code 0} when inactive or failed closed
         */
        int runParallelMobPass(ServerLevel level, RegionizedWorldData worldData);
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
}
