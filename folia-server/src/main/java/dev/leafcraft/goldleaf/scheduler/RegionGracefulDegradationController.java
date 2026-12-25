package dev.leafcraft.goldleaf.scheduler;

import io.papermc.paper.threadedregions.spi.RegionGracefulDegradationSpi;

/**
 * Per-region closed-loop 4-tier graceful degradation controller owned by {@link RegionChunkPacer}
 * ({@code goldleaf-ADR-033}, {@code goldleaf-ADR-038}, {@code REQ-GL-PARITY-001}).
 *
 * <p>Uses per-region EWMA MSPT with asymmetric exit hysteresis and a 10-tick enter debounce so
 * healthy {@code 20.0 TPS} regions remain strictly at Tier 0 ({@code stride = 1}, zero effect)
 * while overloaded regions progressively shed invisible background work before TPS drops.</p>
 *
 * <p>Region-thread confined ({@code F-001}): mutated only on the owning Folia region's
 * {@code TickThread} inside {@link RegionChunkPacer#onTickEnd(long, long)}.</p>
 *
 * @governedBy goldleaf-ADR-033, goldleaf-ADR-038, goldleaf-ADR-051
 * @trace REQ-GL-PARITY-001, S-001, S-002, S-004, F-001
 */
public final class RegionGracefulDegradationController {

    public static final double TIER_1_ENTER_MSPT = 32.0D;
    public static final double TIER_1_EXIT_MSPT = 26.0D;
    public static final double TIER_2_ENTER_MSPT = 38.0D;
    public static final double TIER_2_EXIT_MSPT = 32.0D;
    public static final double TIER_3_ENTER_MSPT = 44.0D;
    public static final double TIER_3_EXIT_MSPT = 38.0D;
    public static final int ENTER_DEBOUNCE_TICKS = 10;
    public static final int TIER_2_CROWD_VISIBILITY_CAP = 160;
    public static final int TIER_2_CROWD_VISIBILITY_KEEP_CAP = 200;
    public static final int TIER_3_CROWD_VISIBILITY_CAP = 96;
    public static final int TIER_3_CROWD_VISIBILITY_KEEP_CAP = 120;
    public static final double NET_DELIVERY_EWMA_ALPHA = 0.20D;
    public static final double NET_TIER_1_ENTER_DELIVERIES = 420_000.0D;
    public static final double NET_TIER_1_EXIT_DELIVERIES = 300_000.0D;
    public static final double NET_TIER_2_ENTER_DELIVERIES = 900_000.0D;
    public static final double NET_TIER_2_EXIT_DELIVERIES = 650_000.0D;
    public static final double NET_TIER_1_ENTER_BYTES = 7_500_000.0D;
    public static final double NET_TIER_1_EXIT_BYTES = 5_500_000.0D;
    public static final double NET_TIER_2_ENTER_BYTES = 16_000_000.0D;
    public static final double NET_TIER_2_EXIT_BYTES = 12_000_000.0D;

    private int tier = RegionGracefulDegradationSpi.TIER_0_LOSSLESS;
    private int enterDebounceCount;
    private int pendingTargetTier;
    private int netTier;
    private int netEnterDebounceCount;
    private int netPendingTargetTier;
    private int uplinkGatingTier;
    private int uplinkEnterDebounceCount;
    private int uplinkPendingTargetTier;
    private double ewmaBroadcastDeliveries = Double.NaN;
    private double ewmaBroadcastBytes = Double.NaN;
    private long tier0Ticks;
    private long tier1Ticks;
    private long tier2Ticks;
    private long tier3Ticks;

    public void observeRegionMspt(final double ewmaMsptMs) {
        if (!Double.isFinite(ewmaMsptMs) || ewmaMsptMs < 0.0D) {
            this.tier = RegionGracefulDegradationSpi.TIER_0_LOSSLESS;
            this.enterDebounceCount = 0;
            this.pendingTargetTier = 0;
            this.tier0Ticks++;
            return;
        }

        final int desiredUp = desiredTierUp(ewmaMsptMs);
        if (desiredUp > this.tier) {
            if (this.enterDebounceCount == 0) {
                this.pendingTargetTier = desiredUp;
                this.enterDebounceCount = 1;
            } else {
                this.pendingTargetTier = Math.min(this.pendingTargetTier, desiredUp);
                this.enterDebounceCount++;
            }
            if (this.enterDebounceCount >= ENTER_DEBOUNCE_TICKS) {
                this.tier = this.pendingTargetTier;
                this.enterDebounceCount = 0;
                this.pendingTargetTier = 0;
            }
        } else {
            this.enterDebounceCount = 0;
            this.pendingTargetTier = 0;
            if (this.tier == RegionGracefulDegradationSpi.TIER_3_SURVIVAL && ewmaMsptMs < TIER_3_EXIT_MSPT) {
                this.tier = RegionGracefulDegradationSpi.TIER_2_SMOOTHING;
            }
            if (this.tier == RegionGracefulDegradationSpi.TIER_2_SMOOTHING && ewmaMsptMs < TIER_2_EXIT_MSPT) {
                this.tier = RegionGracefulDegradationSpi.TIER_1_BACKGROUND;
            }
            if (this.tier == RegionGracefulDegradationSpi.TIER_1_BACKGROUND && ewmaMsptMs < TIER_1_EXIT_MSPT) {
                this.tier = RegionGracefulDegradationSpi.TIER_0_LOSSLESS;
            }
        }

        switch (this.tier) {
            case RegionGracefulDegradationSpi.TIER_0_LOSSLESS -> this.tier0Ticks++;
            case RegionGracefulDegradationSpi.TIER_1_BACKGROUND -> this.tier1Ticks++;
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> this.tier2Ticks++;
            default -> this.tier3Ticks++;
        }
    }

    private static int desiredTierUp(final double mspt) {
        if (mspt >= TIER_3_ENTER_MSPT) {
            return RegionGracefulDegradationSpi.TIER_3_SURVIVAL;
        }
        if (mspt >= TIER_2_ENTER_MSPT) {
            return RegionGracefulDegradationSpi.TIER_2_SMOOTHING;
        }
        if (mspt >= TIER_1_ENTER_MSPT) {
            return RegionGracefulDegradationSpi.TIER_1_BACKGROUND;
        }
        return RegionGracefulDegradationSpi.TIER_0_LOSSLESS;
    }

    public int currentTier() {
        return this.tier;
    }

    public int currentNetTier() {
        return this.netTier;
    }

    public int currentUplinkGatingTier() {
        return this.uplinkGatingTier;
    }

    public double ewmaBroadcastDeliveries() {
        return Double.isFinite(this.ewmaBroadcastDeliveries) ? this.ewmaBroadcastDeliveries : 0.0D;
    }

    public double ewmaBroadcastBytes() {
        return Double.isFinite(this.ewmaBroadcastBytes) ? this.ewmaBroadcastBytes : 0.0D;
    }

    /**
     * Observes the owning region's per-tick tracker broadcast deliveries as an independent second
     * adjustment axis protecting NIC/Netty bandwidth even when CPU MSPT remains healthy
     * ({@code F-001}, {@code S-004}).
     *
     * @param tickDeliveries    total viewer packet deliveries emitted this tracker tick
     * @param regionPlayerCount active local player count in the owning region
     */
    public void observeBroadcastDeliveries(final long tickDeliveries, final int regionPlayerCount) {
        this.observeBroadcastDeliveries(tickDeliveries, 0L, regionPlayerCount);
    }

    /**
     * Observes both the owning region's per-tick tracker broadcast deliveries and wire bytes as an
     * independent second adjustment axis protecting NIC/Netty bandwidth even when CPU MSPT remains
     * healthy ({@code F-001}, {@code S-004}).
     *
     * <p>Projects uncapped demand using {@code sample * max(1, regionPlayerCount / activeCap)}
     * before EWMA smoothing so engaging a visibility cap does not self-cancel or transiently spike
     * on the following tick.</p>
     *
     * @param tickDeliveries    total viewer packet deliveries emitted this tracker tick
     * @param tickBytes         total framed wire bytes delivered across viewers this tracker tick
     * @param regionPlayerCount active local player count in the owning region
     */
    public void observeBroadcastDeliveries(
        final long tickDeliveries,
        final long tickBytes,
        final int regionPlayerCount
    ) {
        if (tickDeliveries < 0L || tickBytes < 0L || regionPlayerCount <= 0) {
            this.netTier = 0;
            this.netEnterDebounceCount = 0;
            this.netPendingTargetTier = 0;
            this.uplinkGatingTier = 0;
            this.uplinkEnterDebounceCount = 0;
            this.uplinkPendingTargetTier = 0;
            return;
        }
        final int activeCap = this.playerCrowdVisibilityCap();
        final double scale = (activeCap > 0 && activeCap < Integer.MAX_VALUE && regionPlayerCount > activeCap)
            ? ((double) regionPlayerCount / (double) activeCap)
            : 1.0D;
        final double projectedDeliveriesSample = (double) tickDeliveries * scale;
        if (!Double.isFinite(this.ewmaBroadcastDeliveries)) {
            this.ewmaBroadcastDeliveries = projectedDeliveriesSample;
        } else {
            this.ewmaBroadcastDeliveries += NET_DELIVERY_EWMA_ALPHA
                * (projectedDeliveriesSample - this.ewmaBroadcastDeliveries);
        }
        final double projectedBytesSample = (double) tickBytes * scale;
        if (!Double.isFinite(this.ewmaBroadcastBytes)) {
            this.ewmaBroadcastBytes = projectedBytesSample;
        } else {
            this.ewmaBroadcastBytes += NET_DELIVERY_EWMA_ALPHA
                * (projectedBytesSample - this.ewmaBroadcastBytes);
        }
        final double projectedDeliveries = this.ewmaBroadcastDeliveries;
        final double projectedBytes = this.ewmaBroadcastBytes;

        final dev.leafcraft.goldleaf.network.OutboundBandwidthTelemetry.UplinkSnapshot uplinkSnap =
            dev.leafcraft.goldleaf.network.OutboundBandwidthTelemetry.global().snapshot();
        final boolean sendGatingEnabled =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.get().network.sendDrivenComputeGating;
        final int uplinkDesiredUp;
        final boolean uplinkClearTier2;
        final boolean uplinkClearTier1;
        if (uplinkSnap.isBudgetConstrained()) {
            final double p = uplinkSnap.peakPressureRatio();
            uplinkDesiredUp = p >= 0.90D ? 2 : (p >= 0.75D ? 1 : 0);
            uplinkClearTier2 = p < 0.75D;
            uplinkClearTier1 = p < 0.60D;
        } else {
            uplinkDesiredUp = 0;
            uplinkClearTier2 = true;
            uplinkClearTier1 = true;
        }

        if (sendGatingEnabled && uplinkSnap.isBudgetConstrained()) {
            if (uplinkDesiredUp > this.uplinkGatingTier) {
                if (this.uplinkEnterDebounceCount == 0) {
                    this.uplinkPendingTargetTier = uplinkDesiredUp;
                    this.uplinkEnterDebounceCount = 1;
                } else {
                    this.uplinkPendingTargetTier = Math.min(this.uplinkPendingTargetTier, uplinkDesiredUp);
                    this.uplinkEnterDebounceCount++;
                }
                if (this.uplinkEnterDebounceCount >= ENTER_DEBOUNCE_TICKS) {
                    this.uplinkGatingTier = this.uplinkPendingTargetTier;
                    this.uplinkEnterDebounceCount = 0;
                    this.uplinkPendingTargetTier = 0;
                }
            } else {
                this.uplinkEnterDebounceCount = 0;
                this.uplinkPendingTargetTier = 0;
                if (this.uplinkGatingTier == 2 && uplinkClearTier2) {
                    this.uplinkGatingTier = 1;
                }
                if (this.uplinkGatingTier == 1 && uplinkClearTier1) {
                    this.uplinkGatingTier = 0;
                }
            }
        } else {
            this.uplinkGatingTier = 0;
            this.uplinkEnterDebounceCount = 0;
            this.uplinkPendingTargetTier = 0;
        }

        final int desiredUp = Math.max(
            uplinkDesiredUp,
            Math.max(desiredNetTierUp(projectedDeliveries), desiredNetBytesTierUp(projectedBytes))
        );
        if (desiredUp > this.netTier) {
            if (this.netEnterDebounceCount == 0) {
                this.netPendingTargetTier = desiredUp;
                this.netEnterDebounceCount = 1;
            } else {
                this.netPendingTargetTier = Math.min(this.netPendingTargetTier, desiredUp);
                this.netEnterDebounceCount++;
            }
            if (this.netEnterDebounceCount >= ENTER_DEBOUNCE_TICKS) {
                this.netTier = this.netPendingTargetTier;
                this.netEnterDebounceCount = 0;
                this.netPendingTargetTier = 0;
            }
        } else {
            this.netEnterDebounceCount = 0;
            this.netPendingTargetTier = 0;
            if (this.netTier == 2
                && uplinkClearTier2
                && projectedDeliveries < NET_TIER_2_EXIT_DELIVERIES
                && projectedBytes < NET_TIER_2_EXIT_BYTES) {
                this.netTier = 1;
            }
            if (this.netTier == 1
                && uplinkClearTier1
                && projectedDeliveries < NET_TIER_1_EXIT_DELIVERIES
                && projectedBytes < NET_TIER_1_EXIT_BYTES) {
                this.netTier = 0;
            }
        }
    }

    private static int desiredNetTierUp(final double projectedDeliveries) {
        if (projectedDeliveries >= NET_TIER_2_ENTER_DELIVERIES) {
            return 2;
        }
        if (projectedDeliveries >= NET_TIER_1_ENTER_DELIVERIES) {
            return 1;
        }
        return 0;
    }

    private static int desiredNetBytesTierUp(final double projectedBytes) {
        if (projectedBytes >= NET_TIER_2_ENTER_BYTES) {
            return 2;
        }
        if (projectedBytes >= NET_TIER_1_ENTER_BYTES) {
            return 1;
        }
        return 0;
    }

    public int chunkLoaderStride() {
        final int effective = Math.max(this.tier, this.uplinkGatingTier);
        return switch (effective) {
            case RegionGracefulDegradationSpi.TIER_1_BACKGROUND -> 2;
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING,
                 RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> 4;
            default -> 1;
        };
    }

    public int playerPushStride() {
        return switch (this.tier) {
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> 2;
            case RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> 4;
            default -> 1;
        };
    }

    public int playerBlockEffectsStride() {
        return switch (this.tier) {
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> 2;
            case RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> 4;
            default -> 1;
        };
    }

    public int playerHousekeepingStride() {
        return this.tier >= RegionGracefulDegradationSpi.TIER_3_SURVIVAL ? 4 : 1;
    }

    public int idleMobTargetStride() {
        final int effective = Math.max(this.tier, this.uplinkGatingTier);
        return switch (effective) {
            case RegionGracefulDegradationSpi.TIER_1_BACKGROUND -> 2;
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> 4;
            case RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> 8;
            default -> 1;
        };
    }

    public int playerCrowdVisibilityCap() {
        final int cpuCap = switch (this.tier) {
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> TIER_2_CROWD_VISIBILITY_CAP;
            case RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> TIER_3_CROWD_VISIBILITY_CAP;
            default -> Integer.MAX_VALUE;
        };
        final int netCap = switch (this.netTier) {
            case 1 -> TIER_2_CROWD_VISIBILITY_CAP;
            case 2 -> TIER_3_CROWD_VISIBILITY_CAP;
            default -> Integer.MAX_VALUE;
        };
        return Math.min(cpuCap, netCap);
    }

    public int playerCrowdVisibilityKeepCap() {
        final int cpuKeep = switch (this.tier) {
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> TIER_2_CROWD_VISIBILITY_KEEP_CAP;
            case RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> TIER_3_CROWD_VISIBILITY_KEEP_CAP;
            default -> Integer.MAX_VALUE;
        };
        final int netKeep = switch (this.netTier) {
            case 1 -> TIER_2_CROWD_VISIBILITY_KEEP_CAP;
            case 2 -> TIER_3_CROWD_VISIBILITY_KEEP_CAP;
            default -> Integer.MAX_VALUE;
        };
        return Math.min(cpuKeep, netKeep);
    }

    public long tierTicks(final int targetTier) {
        return switch (targetTier) {
            case RegionGracefulDegradationSpi.TIER_0_LOSSLESS -> this.tier0Ticks;
            case RegionGracefulDegradationSpi.TIER_1_BACKGROUND -> this.tier1Ticks;
            case RegionGracefulDegradationSpi.TIER_2_SMOOTHING -> this.tier2Ticks;
            case RegionGracefulDegradationSpi.TIER_3_SURVIVAL -> this.tier3Ticks;
            default -> 0L;
        };
    }

    public void reset() {
        this.tier = RegionGracefulDegradationSpi.TIER_0_LOSSLESS;
        this.enterDebounceCount = 0;
        this.pendingTargetTier = 0;
        this.netTier = 0;
        this.netEnterDebounceCount = 0;
        this.netPendingTargetTier = 0;
        this.ewmaBroadcastDeliveries = Double.NaN;
        this.ewmaBroadcastBytes = Double.NaN;
    }
}
