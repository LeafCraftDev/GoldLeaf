package io.papermc.paper.threadedregions.spi;

import java.util.Objects;

/**
 * Layer 1 Thin-SPI for progressive, pressure-gated per-region graceful degradation
 * ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-038}, {@code REQ-GL-PARITY-001}).
 *
 * <p>Provides region-local power-of-two staggered tick strides with zero effect at Tier 0
 * (healthy {@code 20.0 TPS}) and fail-closed defaults ({@code stride = 1}) prior to bootstrap
 * ({@code S-004}, {@code S-006}, {@code GL-PATCH-001}).</p>
 *
 * @governedBy goldleaf-ADR-033, goldleaf-ADR-038, goldleaf-ADR-051
 * @trace REQ-GL-PARITY-001, S-001, S-004, S-006, F-001
 */
public final class RegionGracefulDegradationSpi {

    public static final int TIER_0_LOSSLESS = 0;
    public static final int TIER_1_BACKGROUND = 1;
    public static final int TIER_2_SMOOTHING = 2;
    public static final int TIER_3_SURVIVAL = 3;

    public interface Provider {
        int currentTier();

        int chunkLoaderStride();

        int playerPushStride();

        int playerBlockEffectsStride();

        int playerHousekeepingStride();

        int idleMobTargetStride();

        int playerCrowdVisibilityCap();

        int playerCrowdVisibilityKeepCap();
    }

    private static final Provider NO_OP = new Provider() {
        @Override
        public int currentTier() {
            return TIER_0_LOSSLESS;
        }

        @Override
        public int chunkLoaderStride() {
            return 1;
        }

        @Override
        public int playerPushStride() {
            return 1;
        }

        @Override
        public int playerBlockEffectsStride() {
            return 1;
        }

        @Override
        public int playerHousekeepingStride() {
            return 1;
        }

        @Override
        public int idleMobTargetStride() {
            return 1;
        }

        @Override
        public int playerCrowdVisibilityCap() {
            return Integer.MAX_VALUE;
        }

        @Override
        public int playerCrowdVisibilityKeepCap() {
            return Integer.MAX_VALUE;
        }
    };

    private static volatile Provider provider = NO_OP;

    private RegionGracefulDegradationSpi() {
    }

    public static void register(final Provider newProvider) {
        provider = Objects.requireNonNull(newProvider, "provider");
    }

    public static Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = NO_OP;
    }

    public static int currentTier() {
        return provider.currentTier();
    }

    public static int chunkLoaderStride() {
        return provider.chunkLoaderStride();
    }

    public static int playerPushStride() {
        return provider.playerPushStride();
    }

    public static int playerBlockEffectsStride() {
        return provider.playerBlockEffectsStride();
    }

    public static int playerHousekeepingStride() {
        return provider.playerHousekeepingStride();
    }

    public static int idleMobTargetStride() {
        return provider.idleMobTargetStride();
    }

    public static int playerCrowdVisibilityCap() {
        return provider.playerCrowdVisibilityCap();
    }

    public static int playerCrowdVisibilityKeepCap() {
        return provider.playerCrowdVisibilityKeepCap();
    }

    /**
     * Returns {@code true} when a finite crowd visibility cap is active and exceeded by
     * {@code playerCount}.
     *
     * @param cap         configured crowd visibility cap ({@link Integer#MAX_VALUE} disables)
     * @param playerCount candidate viewer count in the region or chunk
     * @return {@code true} if {@code cap} bounds {@code playerCount}
     */
    public static boolean isCrowdCapActive(final int cap, final int playerCount) {
        return cap > 0 && cap < Integer.MAX_VALUE && playerCount > cap;
    }

    /**
     * Power-of-two staggered tick-offset rotation ({@code stride <= 1} always runs).
     *
     * @param gameTime current tick counter or monotonic phase index
     * @param entityId stable entity or player identifier used to phase-offset execution
     * @param stride   positive power-of-two stride ({@code <= 1} runs every tick)
     * @return {@code true} if the caller should execute on this tick
     */
    public static boolean shouldRunStaggered(final long gameTime, final int entityId, final int stride) {
        return stride <= 1 || ((gameTime + (long) entityId) & (long) (stride - 1)) == 0L;
    }
}
