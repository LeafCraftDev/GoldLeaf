package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.netty.channel.Channel;
import it.unimi.dsi.fastutil.objects.Reference2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

/**
 * Region-owned per-player outbound send token bucket ({@code goldleaf-ADR-063}).
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} inside
 * {@link dev.leafcraft.goldleaf.scheduler.RegionChunkPacer} ({@code F-001}, {@code S-002}).
 * Enforces per-player fair-share and explicit {@code network.per-player-max-kbps} budgets for
 * {@code CLASS_1_INTERACTIVE} chunk streams without cross-region locks or ever blocking
 * {@code CLASS_0_CONTROL} keepalive/login/combat traffic.</p>
 *
 * @governedBy goldleaf-ADR-063, goldleaf-ADR-033, goldleaf-ADR-038
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class RegionBandwidthLimiter {

    private static final double BURST_SECONDS = 2.0D;
    private static final double MIN_BURST_BYTES = 65_536.0D; // 64 KiB floor so at least 1 chunk can flush
    private static final double ESTIMATED_VANILLA_CHUNK_BYTES = 16_384.0D;

    private final Reference2DoubleOpenHashMap<ServerPlayer> creditBytes = new Reference2DoubleOpenHashMap<>();
    private final Reference2LongOpenHashMap<ServerPlayer> lastRefillNanos = new Reference2LongOpenHashMap<>();

    public RegionBandwidthLimiter() {
        this.creditBytes.defaultReturnValue(Double.NaN);
        this.lastRefillNanos.defaultReturnValue(0L);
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
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final GoldLeafConfig.Network net = cfg != null ? cfg.network : null;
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
        final double rateBytesPerSec = computePlayerChunkRateBytesPerSec(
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
            fairShareBps = Math.max(8_192.0D, perVanillaShare * (isNegotiatedCodec ? 1.0D : headroom));
        }
        final double bound = Math.min(explicitBps, fairShareBps);
        return Double.isFinite(bound) ? bound : 0.0D;
    }

    /** Removes per-player token state on disconnect or region transfer ({@code S-002}). */
    public void removePlayer(final ServerPlayer player) {
        this.creditBytes.removeDouble(player);
        this.lastRefillNanos.removeLong(player);
    }

    /** Clears all player references on region merge/split/shutdown ({@code S-002}). */
    public void clear() {
        this.creditBytes.clear();
        this.lastRefillNanos.clear();
    }
}
