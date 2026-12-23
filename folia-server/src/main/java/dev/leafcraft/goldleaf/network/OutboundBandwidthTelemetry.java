package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free global outbound wire-bandwidth telemetry aggregator and proxy uplink hint receiver
 * ({@code goldleaf-ADR-063}).
 *
 * <p>Strictly append-only on hot paths ({@link LongAdder#add(long)}): never acquires a lock or
 * serializes packet writes across Folia region threads ({@code F-001}, {@code S-005}). Refreshes
 * an immutable {@link UplinkSnapshot} at most once per {@value #REFRESH_INTERVAL_NANOS} ns using
 * a non-blocking {@link AtomicBoolean#compareAndSet(boolean, boolean)} try-lock so every region
 * thread reads a single volatile reference in {@code O(1)}.</p>
 *
 * @governedBy goldleaf-ADR-063, goldleaf-ADR-051, goldleaf-ADR-036
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class OutboundBandwidthTelemetry {

    public static final int TRAFFIC_CLASS_CONTROL = 0;
    public static final int TRAFFIC_CLASS_INTERACTIVE = 1;
    public static final int TRAFFIC_CLASS_COSMETIC = 2;
    public static final int TRAFFIC_CLASS_LAN_REPLICATION = 3;

    static final long REFRESH_INTERVAL_NANOS = 250_000_000L; // 250 ms
    static final long PROXY_HINT_TTL_NANOS = 2_000_000_000L; // 2.0 s fail-closed expiry (S-004)
    private static final double HEADROOM_RAMP_START = 0.65D;
    private static final double HEADROOM_RAMP_END = 0.98D;

    private static final OutboundBandwidthTelemetry GLOBAL = new OutboundBandwidthTelemetry();

    /**
     * Immutable proxy-negotiated external WAN / LAN uplink telemetry received via
     * {@code quicksilver:entity_fanout} {@code OP_UPLINK_HINT}.
     */
    public record ProxyUplinkHint(
        double wanTxMbps,
        double wanBudgetMbps,
        double lanTxMbps,
        double negotiatedClientFraction,
        long receivedNanos
    ) {
        public boolean isFresh(final long nowNanos) {
            return (nowNanos - this.receivedNanos) <= PROXY_HINT_TTL_NANOS;
        }
    }

    /**
     * Immutable lock-free snapshot consumed by per-region {@link RegionBandwidthLimiter},
     * {@link BroadcastLodController}, {@link dev.leafcraft.goldleaf.scheduler.RegionChunkPacer},
     * and {@link dev.leafcraft.goldleaf.scheduler.RegionGracefulDegradationController}.
     */
    public record UplinkSnapshot(
        double totalLocalMbps,
        double effectiveWanMbps,
        double effectiveLanMbps,
        double effectiveWanBudgetMbps,
        double effectiveLanBudgetMbps,
        double wanPressureRatio,
        double lanPressureRatio,
        double globalSendHeadroom,
        boolean proxyHintActive,
        double negotiatedClientFraction,
        long sampledNanos
    ) {
        public static final UplinkSnapshot UNCONSTRAINED = new UplinkSnapshot(
            0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 1.0D, false, 0.0D, 0L
        );

        public boolean isBudgetConstrained() {
            return this.effectiveWanBudgetMbps > 0.0D || this.effectiveLanBudgetMbps > 0.0D;
        }

        public double peakPressureRatio() {
            return Math.max(this.wanPressureRatio, this.lanPressureRatio);
        }
    }

    private final LongAdder controlBytes = new LongAdder();
    private final LongAdder interactiveBytes = new LongAdder();
    private final LongAdder cosmeticBytes = new LongAdder();
    private final LongAdder lanReplicationBytes = new LongAdder();

    private final AtomicBoolean refreshing = new AtomicBoolean();
    private final AtomicReference<UplinkSnapshot> snapshot = new AtomicReference<>(UplinkSnapshot.UNCONSTRAINED);
    private volatile @Nullable ProxyUplinkHint proxyHint;

    private long lastRefreshNanos;
    private long lastControlSum;
    private long lastInteractiveSum;
    private long lastCosmeticSum;
    private long lastLanSum;
    private double ewmaControlMbps;
    private double ewmaInteractiveMbps;
    private double ewmaCosmeticMbps;
    private double ewmaLanMbps;

    public OutboundBandwidthTelemetry() {
    }

    public static OutboundBandwidthTelemetry global() {
        return GLOBAL;
    }

    /**
     * Records outbound wire bytes into the lock-free traffic-class counter.
     *
     * @param trafficClass one of {@code TRAFFIC_CLASS_*}
     * @param bytes        positive framed wire byte count
     */
    public void recordOutboundBytes(final int trafficClass, final long bytes) {
        if (bytes <= 0L) {
            return;
        }
        switch (trafficClass) {
            case TRAFFIC_CLASS_CONTROL -> this.controlBytes.add(bytes);
            case TRAFFIC_CLASS_INTERACTIVE -> this.interactiveBytes.add(bytes);
            case TRAFFIC_CLASS_COSMETIC -> this.cosmeticBytes.add(bytes);
            case TRAFFIC_CLASS_LAN_REPLICATION -> this.lanReplicationBytes.add(bytes);
            default -> this.interactiveBytes.add(bytes);
        }
    }

    /**
     * Publishes a proxy-negotiated {@code OP_UPLINK_HINT} snapshot; invalid values are rejected
     * fail-closed ({@code S-004}).
     */
    public void publishProxyUplinkHint(
        final double wanTxMbps,
        final double wanBudgetMbps,
        final double lanTxMbps,
        final double negotiatedClientFraction,
        final long nowNanos
    ) {
        if (!Double.isFinite(wanTxMbps) || wanTxMbps < 0.0D
            || !Double.isFinite(wanBudgetMbps) || wanBudgetMbps < 0.0D
            || !Double.isFinite(lanTxMbps) || lanTxMbps < 0.0D
            || !Double.isFinite(negotiatedClientFraction)) {
            return;
        }
        final double clampedNeg = Math.max(0.0D, Math.min(1.0D, negotiatedClientFraction));
        this.proxyHint = new ProxyUplinkHint(wanTxMbps, wanBudgetMbps, lanTxMbps, clampedNeg, nowNanos);
    }

    /** Returns the latest {@link UplinkSnapshot}, refreshing opportunistically if stale. */
    public UplinkSnapshot snapshot() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int cfgWan = (cfg != null && cfg.network != null) ? cfg.network.uplinkBudgetMbps : 0;
        final int cfgLan = (cfg != null && cfg.network != null) ? cfg.network.lanBudgetMbps : 0;
        return this.snapshot(System.nanoTime(), cfgWan, cfgLan);
    }

    /** Deterministic snapshot refresh entry point for production and unit tests. */
    public UplinkSnapshot snapshot(final long nowNanos, final int configWanBudgetMbps, final int configLanBudgetMbps) {
        final UplinkSnapshot cur = this.snapshot.get();
        if (cur.sampledNanos() != 0L && (nowNanos - cur.sampledNanos()) < REFRESH_INTERVAL_NANOS) {
            return cur;
        }
        if (!this.refreshing.compareAndSet(false, true)) {
            return cur;
        }
        try {
            return this.refreshLocked(nowNanos, configWanBudgetMbps, configLanBudgetMbps);
        } finally {
            this.refreshing.set(false);
        }
    }

    private UplinkSnapshot refreshLocked(
        final long nowNanos,
        final int configWanBudgetMbps,
        final int configLanBudgetMbps
    ) {
        final long curCtrl = this.controlBytes.sum();
        final long curInter = this.interactiveBytes.sum();
        final long curCosm = this.cosmeticBytes.sum();
        final long curLan = this.lanReplicationBytes.sum();

        if (this.lastRefreshNanos == 0L) {
            this.lastRefreshNanos = nowNanos;
            this.lastControlSum = curCtrl;
            this.lastInteractiveSum = curInter;
            this.lastCosmeticSum = curCosm;
            this.lastLanSum = curLan;
        } else {
            final long deltaNanos = nowNanos - this.lastRefreshNanos;
            if (deltaNanos >= REFRESH_INTERVAL_NANOS) {
                final double scale = 8.0D / (deltaNanos * 1.0E-3D); // bytes -> Mbps
                this.ewmaControlMbps = smooth(this.ewmaControlMbps, Math.max(0L, curCtrl - this.lastControlSum) * scale);
                this.ewmaInteractiveMbps = smooth(this.ewmaInteractiveMbps, Math.max(0L, curInter - this.lastInteractiveSum) * scale);
                this.ewmaCosmeticMbps = smooth(this.ewmaCosmeticMbps, Math.max(0L, curCosm - this.lastCosmeticSum) * scale);
                this.ewmaLanMbps = smooth(this.ewmaLanMbps, Math.max(0L, curLan - this.lastLanSum) * scale);
                this.lastRefreshNanos = nowNanos;
                this.lastControlSum = curCtrl;
                this.lastInteractiveSum = curInter;
                this.lastCosmeticSum = curCosm;
                this.lastLanSum = curLan;
            }
        }

        final double localClientMbps = this.ewmaControlMbps + this.ewmaInteractiveMbps + this.ewmaCosmeticMbps;
        final double totalLocalMbps = localClientMbps + this.ewmaLanMbps;

        final ProxyUplinkHint hint = this.proxyHint;
        final boolean hintFresh = hint != null && hint.isFresh(nowNanos);
        final double effWanMbps = hintFresh ? hint.wanTxMbps() : localClientMbps;
        final double effLanMbps = hintFresh ? Math.max(this.ewmaLanMbps, hint.lanTxMbps()) : this.ewmaLanMbps;

        final double effWanBudget;
        if (hintFresh && hint.wanBudgetMbps() > 0.0D) {
            effWanBudget = configWanBudgetMbps > 0
                ? Math.min(configWanBudgetMbps, hint.wanBudgetMbps())
                : hint.wanBudgetMbps();
        } else {
            effWanBudget = Math.max(0, configWanBudgetMbps);
        }
        final double effLanBudget = Math.max(0, configLanBudgetMbps);

        final double wanPressure = effWanBudget > 0.0D ? (effWanMbps / effWanBudget) : 0.0D;
        final double lanPressure = effLanBudget > 0.0D ? (effLanMbps / effLanBudget) : 0.0D;
        final double headroom = computeHeadroom(Math.max(wanPressure, lanPressure));
        final double negFrac = hintFresh ? hint.negotiatedClientFraction() : 0.0D;

        final UplinkSnapshot next = new UplinkSnapshot(
            totalLocalMbps,
            effWanMbps,
            effLanMbps,
            effWanBudget,
            effLanBudget,
            wanPressure,
            lanPressure,
            headroom,
            hintFresh,
            negFrac,
            nowNanos
        );
        this.snapshot.set(next);
        return next;
    }

    static double computeHeadroom(final double pressureRatio) {
        if (!Double.isFinite(pressureRatio) || pressureRatio <= HEADROOM_RAMP_START) {
            return 1.0D;
        }
        if (pressureRatio >= HEADROOM_RAMP_END) {
            return 0.0D;
        }
        return (HEADROOM_RAMP_END - pressureRatio) / (HEADROOM_RAMP_END - HEADROOM_RAMP_START);
    }

    private static double smooth(final double prev, final double sample) {
        return prev <= 0.0D ? sample : (0.5D * prev + 0.5D * sample);
    }

    public long totalOutboundBytes() {
        return this.controlBytes.sum()
            + this.interactiveBytes.sum()
            + this.cosmeticBytes.sum()
            + this.lanReplicationBytes.sum();
    }

    /** Resets all counters and proxy hints for deterministic unit tests ({@code S-002}). */
    public void resetForTest() {
        this.controlBytes.reset();
        this.interactiveBytes.reset();
        this.cosmeticBytes.reset();
        this.lanReplicationBytes.reset();
        this.proxyHint = null;
        this.lastRefreshNanos = 0L;
        this.lastControlSum = 0L;
        this.lastInteractiveSum = 0L;
        this.lastCosmeticSum = 0L;
        this.lastLanSum = 0L;
        this.ewmaControlMbps = 0.0D;
        this.ewmaInteractiveMbps = 0.0D;
        this.ewmaCosmeticMbps = 0.0D;
        this.ewmaLanMbps = 0.0D;
        this.snapshot.set(UplinkSnapshot.UNCONSTRAINED);
    }
}
