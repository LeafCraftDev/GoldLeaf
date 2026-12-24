package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.netty.channel.Channel;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

/**
 * Region-owned per-player outbound send token bucket and predictive 4-tier QoS classifier
 * ({@code goldleaf-ADR-063}).
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} inside
 * {@link dev.leafcraft.goldleaf.scheduler.RegionChunkPacer} ({@code F-001}, {@code S-002}).
 * Enforces equal per-player byte budgets ({@code network.per-player-max-kbps} and/or fair-share
 * {@code network.uplink-budget-mbps}) across entity broadcasts and {@code CLASS_1_INTERACTIVE}
 * chunk streams without cross-region locks or ever blocking {@code CLASS_0_CONTROL}
 * keepalive/login/close-combat traffic ({@code S-001}).</p>
 *
 * @governedBy goldleaf-ADR-063, goldleaf-ADR-033, goldleaf-ADR-038
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class RegionBandwidthLimiter {

    public static final byte TIER_0_FULL = 0;
    public static final byte TIER_1_MODERATE = 1;
    public static final byte TIER_2_TIGHT = 2;
    public static final byte TIER_3_SEVERE = 3;

    private static final double BURST_SECONDS = 2.0D;
    private static final double MIN_BURST_BYTES = 65_536.0D; // 64 KiB floor so at least 1 chunk can flush
    private static final double MIN_CHUNK_FLOOR_BPS = 8_192.0D; // 8 KiB/s floor so inner chunks never deadlock
    private static final double ESTIMATED_VANILLA_CHUNK_BYTES = 16_384.0D;
    private static final long QOS_SAMPLE_INTERVAL_NANOS = 250_000_000L; // 250 ms hysteresis cadence
    // Calibrated from live 120k-packet MC 26.3 capture: ~38 B/rec vanilla vs ~5.5 B/rec GL_ENT_V4 at 20 Hz
    private static final double VANILLA_ENTITY_BYTES_PER_SEC = 760.0D;
    private static final double NEGOTIATED_ENTITY_BYTES_PER_SEC = 110.0D;
    private static final double WORK_CONSERVING_HEADROOM = 0.95D;

    private final Reference2DoubleOpenHashMap<ServerPlayer> creditBytes = new Reference2DoubleOpenHashMap<>();
    private final Reference2LongOpenHashMap<ServerPlayer> lastRefillNanos = new Reference2LongOpenHashMap<>();
    private final Reference2DoubleOpenHashMap<ServerPlayer> entityEwmaBps = new Reference2DoubleOpenHashMap<>();
    private final Reference2DoubleOpenHashMap<ServerPlayer> projectedEntityBps = new Reference2DoubleOpenHashMap<>();
    private final Reference2ByteOpenHashMap<ServerPlayer> playerQosTier = new Reference2ByteOpenHashMap<>();
    private final Reference2LongOpenHashMap<ServerPlayer> lastQosSampleNanos = new Reference2LongOpenHashMap<>();

    public RegionBandwidthLimiter() {
        this.creditBytes.defaultReturnValue(Double.NaN);
        this.lastRefillNanos.defaultReturnValue(0L);
        this.entityEwmaBps.defaultReturnValue(0.0D);
        this.projectedEntityBps.defaultReturnValue(0.0D);
        this.playerQosTier.defaultReturnValue(TIER_0_FULL);
        this.lastQosSampleNanos.defaultReturnValue(0L);
    }

    /**
     * Returns {@code true} if {@code player} has outbound send credit for another chunk packet
     * without saturating the server's WAN/LAN uplink or per-player fairness ceiling.
     *
     * @param player            region-owned player
     * @param channel           underlying Netty channel (checked via lock-free {@link Channel#isWritable()})
     * @param isNegotiatedCodec {@code true} if player negotiated {@code LCA_NET_V1}/{@code GL_ENT_V1}
     * @param totalServerPlayers active player count server-wide (used for fair-share division)
     * @return {@code true} when chunk encoding/sending may proceed
     */
    public boolean hasChunkSendCredit(
        final ServerPlayer player,
        final @Nullable Channel channel,
        final boolean isNegotiatedCodec,
        final int totalServerPlayers
    ) {
        if (channel != null && !channel.isWritable()) {
            return false;
        }
        final GoldLeafConfig.Network net = GoldLeafConfig.get().network;
        if (net == null || !net.sendDrivenComputeGating) {
            return true;
        }
        final OutboundBandwidthTelemetry.UplinkSnapshot snap = OutboundBandwidthTelemetry.global().snapshot();
        return this.hasChunkSendCreditWithConfig(
            player,
            isNegotiatedCodec,
            totalServerPlayers,
            snap,
            net.perPlayerMaxKbps,
            net.uplinkControlReservePct,
            net.negotiatedClientUplinkWeight,
            System.nanoTime()
        );
    }

    /** Deterministic credit evaluation entry point for production and unit tests. */
    public boolean hasChunkSendCreditWithConfig(
        final ServerPlayer player,
        final boolean isNegotiatedCodec,
        final int totalServerPlayers,
        final OutboundBandwidthTelemetry.UplinkSnapshot snap,
        final int perPlayerMaxKbps,
        final int controlReservePct,
        final double negotiatedWeight,
        final long nowNanos
    ) {
        double rateBytesPerSec = computePlayerChunkRateBytesPerSec(
            isNegotiatedCodec,
            totalServerPlayers,
            snap,
            perPlayerMaxKbps,
            controlReservePct,
            negotiatedWeight
        );
        if (rateBytesPerSec <= 0.0D) {
            return true; // Unlimited (neither uplink-budget-mbps nor per-player-max-kbps active)
        }
        // Deduct this player's observed EWMA entity/broadcast byte burn from their unified byte
        // ceiling (falling back to the analytical crowd predictor only before the first 250 ms
        // sample arrives) so compact goldleaf-net clients keep full chunk-streaming headroom inside
        // the exact same per-player byte budget without region-wide entity counts starving chunks.
        final double obsEwma = this.entityEwmaBps.getDouble(player);
        final double entBps = obsEwma > 0.0D ? obsEwma : this.projectedEntityBps.getDouble(player);
        if (entBps > 0.0D) {
            final double totalPlayerBudget = computePlayerTotalBudgetBytesPerSec(
                totalServerPlayers,
                snap,
                perPlayerMaxKbps,
                controlReservePct
            );
            if (totalPlayerBudget > 0.0D) {
                final double remainingForChunks = Math.max(MIN_CHUNK_FLOOR_BPS, totalPlayerBudget - entBps);
                rateBytesPerSec = Math.min(rateBytesPerSec, remainingForChunks);
            }
        }
        final double maxBurst = Math.max(MIN_BURST_BYTES, rateBytesPerSec * BURST_SECONDS);
        double cur = this.creditBytes.getDouble(player);
        final long prevNanos = this.lastRefillNanos.getLong(player);
        if (Double.isNaN(cur) || prevNanos == 0L) {
            cur = maxBurst;
        } else {
            final long deltaNanos = Math.max(0L, nowNanos - prevNanos);
            cur = Math.min(maxBurst, cur + (deltaNanos * 1.0E-9D) * rateBytesPerSec);
        }
        this.creditBytes.put(player, cur);
        this.lastRefillNanos.put(player, nowNanos);
        return cur >= 0.0D;
    }

    /** Debits outbound bytes consumed by a chunk send for {@code player}. */
    public void consumeChunkSendBytes(final ServerPlayer player, final long bytes) {
        if (bytes <= 0L || !this.creditBytes.containsKey(player)) {
            return;
        }
        final double cur = this.creditBytes.getDouble(player);
        if (!Double.isNaN(cur)) {
            this.creditBytes.put(player, cur - (double) bytes);
        }
    }

    /** Debits one estimated chunk packet when exact encoded byte length is deferred off-tick. */
    public void consumeEstimatedChunkSend(final ServerPlayer player, final boolean isNegotiatedCodec) {
        final long est = isNegotiatedCodec
            ? Math.round(ESTIMATED_VANILLA_CHUNK_BYTES * 0.25D)
            : (long) ESTIMATED_VANILLA_CHUNK_BYTES;
        this.consumeChunkSendBytes(player, est);
    }

    static double computePlayerChunkRateBytesPerSec(
        final boolean isNegotiatedCodec,
        final int totalServerPlayers,
        final OutboundBandwidthTelemetry.UplinkSnapshot snap,
        final int perPlayerMaxKbps,
        final int controlReservePct,
        final double negotiatedWeight
    ) {
        final double explicitBps = perPlayerMaxKbps > 0 ? (perPlayerMaxKbps * 125.0D) : Double.POSITIVE_INFINITY;
        double fairShareBps = Double.POSITIVE_INFINITY;
        if (snap.effectiveWanBudgetMbps() > 0.0D) {
            final double usableFraction = Math.max(0.10D, 1.0D - (Math.max(0, Math.min(50, controlReservePct)) / 100.0D));
            final double totalUsableBps = snap.effectiveWanBudgetMbps() * 125_000.0D * usableFraction;
            // Priority-proportional allocation: movement/control get first claim on the uplink;
            // distant outer chunks take only the remaining proportional slice (capped at 35% when
            // uplink pressure rises) so outer chunks never starve movement or pull unneeded RAM.
            final double headroom = Math.max(0.05D, snap.globalSendHeadroom());
            final double distantChunkShareFraction = headroom >= 0.85D
                ? 0.65D
                : (0.15D + 0.25D * headroom);
            final double chunkPoolBps = totalUsableBps * distantChunkShareFraction;
            final double players = Math.max(1.0D, totalServerPlayers);
            final double negFrac = Math.max(0.0D, Math.min(1.0D, snap.negotiatedClientFraction()));
            final double weight = Math.max(0.05D, Math.min(1.0D, negotiatedWeight));
            final double weightedPop = Math.max(1.0D, players * ((1.0D - negFrac) + negFrac * weight));
            final double perVanillaShare = chunkPoolBps / weightedPop;
            // Negotiated clients retain full byte share (so 4x-5x more chunks fit inside the same bytes);
            // vanilla outer-ring chunks scale smoothly down with globalSendHeadroom (8 KiB/s floor).
            fairShareBps = Math.max(MIN_CHUNK_FLOOR_BPS, perVanillaShare * (isNegotiatedCodec ? 1.0D : headroom));
        }
        final double bound = Math.min(explicitBps, fairShareBps);
        return Double.isFinite(bound) ? bound : 0.0D;
    }

    /**
     * Computes the equal per-player total outbound byte budget ({@code B_player}, bytes/sec)
     * shared identically across vanilla and negotiated clients ({@code goldleaf-ADR-063}).
     * Returns {@code 0.0} when neither {@code perPlayerMaxKbps} nor {@code uplinkBudgetMbps} is active.
     */
    public static double computePlayerTotalBudgetBytesPerSec(
        final int totalServerPlayers,
        final OutboundBandwidthTelemetry.UplinkSnapshot snap,
        final int perPlayerMaxKbps,
        final int controlReservePct
    ) {
        final double explicitBps = perPlayerMaxKbps > 0 ? (perPlayerMaxKbps * 125.0D) : Double.POSITIVE_INFINITY;
        double fairShareBps = Double.POSITIVE_INFINITY;
        if (snap != null && snap.effectiveWanBudgetMbps() > 0.0D) {
            final double usableFraction = Math.max(0.10D, 1.0D - (Math.max(0, Math.min(50, controlReservePct)) / 100.0D));
            final double totalUsableBps = snap.effectiveWanBudgetMbps() * 125_000.0D * usableFraction;
            fairShareBps = totalUsableBps / Math.max(1.0D, totalServerPlayers);
        }
        final double bound = Math.min(explicitBps, fairShareBps);
        return Double.isFinite(bound) ? bound : 0.0D;
    }

    /**
     * Analytical crowd-density entity wire predictor (bytes/sec) calibrated from live MC 26.3
     * packet captures so entering a dense town predicts tier immediately without TCP overshoot.
     */
    public static double predictEntityBroadcastBytesPerSec(
        final int nearbyActiveEntities,
        final boolean isNegotiatedCodec
    ) {
        if (nearbyActiveEntities <= 0) {
            return 0.0D;
        }
        final double perEntity = isNegotiatedCodec
            ? NEGOTIATED_ENTITY_BYTES_PER_SEC
            : VANILLA_ENTITY_BYTES_PER_SEC;
        return nearbyActiveEntities * perEntity;
    }

    /**
     * Evaluates and updates the region-owned predictive QoS tier ({@code TIER_0..TIER_3}) for
     * {@code player} on the owning Folia {@code TickThread} ({@code F-001}, {@code goldleaf-ADR-063}).
     *
     * <p>Work-conserving: returns {@link #TIER_0_FULL} whenever no per-player cap is set and the
     * global uplink has ample spare headroom ({@code >= 0.95}). When constrained, combines observed
     * EWMA broadcast bytes with the analytical crowd predictor against equal {@code B_player} with
     * {@code 250 ms} hysteresis.</p>
     */
    public byte evaluatePlayerQosTierWithConfig(
        final ServerPlayer player,
        final boolean isNegotiatedCodec,
        final long deliveredBroadcastBytesSinceLastSample,
        final int nearbyActiveEntities,
        final int totalServerPlayers,
        final OutboundBandwidthTelemetry.UplinkSnapshot snap,
        final int perPlayerMaxKbps,
        final int controlReservePct,
        final boolean predictiveQosEnabled,
        final long nowNanos
    ) {
        if (player == null || !predictiveQosEnabled) {
            return TIER_0_FULL;
        }
        final double totalBudgetBps = computePlayerTotalBudgetBytesPerSec(
            totalServerPlayers,
            snap,
            perPlayerMaxKbps,
            controlReservePct
        );
        if (totalBudgetBps <= 0.0D) {
            this.playerQosTier.put(player, TIER_0_FULL);
            return TIER_0_FULL;
        }
        final boolean explicitCapActive = perPlayerMaxKbps > 0;
        final double headroom = snap != null ? snap.globalSendHeadroom() : 1.0D;
        if (!explicitCapActive && headroom >= WORK_CONSERVING_HEADROOM) {
            this.playerQosTier.put(player, TIER_0_FULL);
            this.lastQosSampleNanos.put(player, nowNanos);
            return TIER_0_FULL;
        }

        final long prevNanos = this.lastQosSampleNanos.getLong(player);
        final byte prevTier = this.playerQosTier.getByte(player);
        if (prevNanos != 0L && (nowNanos - prevNanos) < QOS_SAMPLE_INTERVAL_NANOS) {
            return prevTier;
        }

        final double prevEwma = this.entityEwmaBps.getDouble(player);
        final double observedBps;
        if (prevNanos == 0L || nowNanos <= prevNanos) {
            observedBps = prevEwma;
        } else {
            final double elapsedSec = Math.max(0.05D, (nowNanos - prevNanos) * 1.0E-9D);
            final double instantBps = Math.max(0L, deliveredBroadcastBytesSinceLastSample) / elapsedSec;
            observedBps = prevEwma <= 0.0D ? instantBps : (0.5D * prevEwma + 0.5D * instantBps);
        }
        this.entityEwmaBps.put(player, observedBps);
        this.lastQosSampleNanos.put(player, nowNanos);

        final double predictedBps = predictEntityBroadcastBytesPerSec(nearbyActiveEntities, isNegotiatedCodec);
        // Once a real 250 ms per-player broadcast byte sample exists, govern on observed wire burn
        // rather than letting a coarse crowd count permanently override lower actual traffic.
        final double effectiveProjectedBps = observedBps > 0.0D ? observedBps : predictedBps;
        this.projectedEntityBps.put(player, effectiveProjectedBps);
        final double utilization = effectiveProjectedBps / totalBudgetBps;
        final byte nextTier = transitionTierWithHysteresis(prevTier, utilization);
        this.playerQosTier.put(player, nextTier);
        return nextTier;
    }

    /** Returns {@code true} when the 250 ms QoS sampling interval has elapsed for {@code player}. */
    public boolean isQosSampleDue(final ServerPlayer player, final long nowNanos) {
        if (player == null) {
            return false;
        }
        final long prevNanos = this.lastQosSampleNanos.getLong(player);
        return prevNanos == 0L || (nowNanos - prevNanos) >= QOS_SAMPLE_INTERVAL_NANOS;
    }

    /** Returns the cached QoS tier ({@code 0..3}) for {@code player} on the owning region thread. */
    public byte cachedPlayerQosTier(final ServerPlayer player) {
        return player != null ? this.playerQosTier.getByte(player) : TIER_0_FULL;
    }

    /** Returns the observed EWMA entity/broadcast byte rate (bytes/sec) for {@code player}. */
    public double cachedPlayerEntityEwmaBps(final ServerPlayer player) {
        return player != null ? this.entityEwmaBps.getDouble(player) : 0.0D;
    }

    static byte transitionTierWithHysteresis(final byte prevTier, final double utilization) {
        if (!Double.isFinite(utilization) || utilization < 0.0D) {
            return TIER_0_FULL;
        }
        // Step up (worsen) immediately when utilization crosses threshold
        if (utilization >= 1.35D) {
            return TIER_3_SEVERE;
        }
        if (utilization >= 1.00D) {
            return prevTier >= TIER_3_SEVERE && utilization >= 1.20D ? TIER_3_SEVERE : TIER_2_TIGHT;
        }
        if (utilization >= 0.75D) {
            if (prevTier >= TIER_2_TIGHT && utilization >= 0.85D) {
                return TIER_2_TIGHT;
            }
            return TIER_1_MODERATE;
        }
        // Step down (recover) with hysteresis band to prevent tick-to-tick tier oscillation
        if (prevTier >= TIER_1_MODERATE && utilization >= 0.60D) {
            return TIER_1_MODERATE;
        }
        return TIER_0_FULL;
    }

    /** Removes per-player token and predictive QoS state on disconnect or region transfer ({@code S-002}). */
    public void removePlayer(final ServerPlayer player) {
        this.creditBytes.removeDouble(player);
        this.lastRefillNanos.removeLong(player);
        this.entityEwmaBps.removeDouble(player);
        this.projectedEntityBps.removeDouble(player);
        this.playerQosTier.removeByte(player);
        this.lastQosSampleNanos.removeLong(player);
    }

    /** Clears all player references on region merge/split/shutdown ({@code S-002}). */
    public void clear() {
        this.creditBytes.clear();
        this.lastRefillNanos.clear();
        this.entityEwmaBps.clear();
        this.projectedEntityBps.clear();
        this.playerQosTier.clear();
        this.lastQosSampleNanos.clear();
    }
}
