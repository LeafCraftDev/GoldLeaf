package dev.leafcraft.goldleaf.scheduler;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.leaf.predict.AimdLimiter;
import net.leaf.predict.TickTokenBucket;

/**
 * Layer 2 mechanics-neutral closed-loop work pacer backed by {@code api/predict-api}
 * ({@code goldleaf-ADR-001} Stage 5, {@code goldleaf-ADR-027} §2).
 *
 * <p>Strictly governs mechanics-neutral background work (chunk-generation dispatch, off-tick
 * {@code .lca} I/O, packet flushes, and shard-migration triggers) using lag-aware AIMD control
 * ({@link AimdLimiter}) and ceiling-adaptive per-tick nanosecond token budgets
 * ({@link TickTokenBucket}). Never throttles vanilla redstone, hoppers, pistons, or mob AI.</p>
 *
 * <p>When {@link WorkLane#CHUNK_GEN_DISPATCH} is quiescent over the configured
 * {@code worldgen-quiet-window-ms}, unused chunk-gen headroom is elastically lent to
 * {@link WorkLane#OFF_TICK_LCA_IO} and {@link WorkLane#PACKET_FLUSH} up to
 * {@code pacer-max-lend-pct} with immediate zero-debt reclamation when chunk generation resumes
 * and borrowing-lane-only AIMD breach attribution.</p>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-027
 * @trace S-004, S-005
 */
public final class GoldLeafPredictPacer {

    public enum WorkLane {
        CHUNK_GEN_DISPATCH,
        OFF_TICK_LCA_IO,
        PACKET_FLUSH,
        SHARD_MIGRATION
    }

    /**
     * Policy controlling idle {@link WorkLane#CHUNK_GEN_DISPATCH} headroom lending.
     */
    public record LendingPolicy(
        boolean enabled,
        long worldgenQuietWindowNanos,
        int maxLendPct
    ) {
        public LendingPolicy {
            if (worldgenQuietWindowNanos < 0L) {
                throw new IllegalArgumentException("worldgenQuietWindowNanos must be >= 0");
            }
            if (maxLendPct < 0 || maxLendPct > 80) {
                throw new IllegalArgumentException("maxLendPct must be in [0, 80]");
            }
        }

        public static LendingPolicy fromConfig() {
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            if (cfg == null || cfg.compute == null || cfg.compute.arbiter == null) {
                return new LendingPolicy(true, TimeUnit.MILLISECONDS.toNanos(250L), 50);
            }
            final GoldLeafConfig.Compute.Arbiter arb = cfg.compute.arbiter;
            return new LendingPolicy(
                arb.enabled && arb.pacerMaxLendPct > 0,
                TimeUnit.MILLISECONDS.toNanos(Math.max(50, arb.worldgenQuietWindowMs)),
                Math.max(0, Math.min(80, arb.pacerMaxLendPct))
            );
        }
    }

    private static final long MS_TO_NS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final GoldLeafPredictPacer GLOBAL = new GoldLeafPredictPacer(LendingPolicy::fromConfig);

    private final Supplier<LendingPolicy> lendingPolicySupplier;
    private final AimdLimiter chunkGenLimiter;
    private final AimdLimiter lcaIoLimiter;
    private final AimdLimiter packetFlushLimiter;
    private final AimdLimiter shardMigrationLimiter;
    private final TickTokenBucket chunkGenBucket;
    private final TickTokenBucket lcaIoBucket;
    private final TickTokenBucket packetFlushBucket;
    private final TickTokenBucket shardMigrationBucket;

    private long lastChunkGenActiveNanos = Long.MIN_VALUE;
    private long lentToLcaIoNanos = 0L;
    private long lentToPacketFlushNanos = 0L;

    public GoldLeafPredictPacer() {
        this(LendingPolicy::fromConfig);
    }

    public GoldLeafPredictPacer(final LendingPolicy lendingPolicy) {
        this(() -> Objects.requireNonNull(lendingPolicy, "lendingPolicy"));
    }

    public GoldLeafPredictPacer(final Supplier<LendingPolicy> lendingPolicySupplier) {
        this.lendingPolicySupplier = Objects.requireNonNull(lendingPolicySupplier, "lendingPolicySupplier");
        this.chunkGenLimiter = new AimdLimiter(1.0, 12.0);
        this.lcaIoLimiter = new AimdLimiter(1.0, 16.0);
        this.packetFlushLimiter = new AimdLimiter(2.0, 20.0);
        this.shardMigrationLimiter = new AimdLimiter(1.0, 8.0);

        this.chunkGenBucket = new TickTokenBucket();
        this.lcaIoBucket = new TickTokenBucket();
        this.packetFlushBucket = new TickTokenBucket();
        this.shardMigrationBucket = new TickTokenBucket();
    }

    public static GoldLeafPredictPacer global() {
        return GLOBAL;
    }

    /**
     * Resets all region-local AIMD limiters, token buckets, and chunk-gen lending state
     * ({@code goldleaf-ADR-046} pool/split/merge hygiene).
     */
    public synchronized void reset() {
        this.chunkGenLimiter.reset();
        this.lcaIoLimiter.reset();
        this.packetFlushLimiter.reset();
        this.shardMigrationLimiter.reset();
        this.chunkGenBucket.reset();
        this.lcaIoBucket.reset();
        this.packetFlushBucket.reset();
        this.shardMigrationBucket.reset();
        this.lastChunkGenActiveNanos = Long.MIN_VALUE;
        this.lentToLcaIoNanos = 0L;
        this.lentToPacketFlushNanos = 0L;
    }

    /**
     * Records active work on {@code lane} at {@code nowNanos}. Activity on
     * {@link WorkLane#CHUNK_GEN_DISPATCH} immediately reclaims all lent headroom with zero debt
     * carryover ({@code goldleaf-ADR-027} §2.1).
     */
    public synchronized void recordLaneActivity(final WorkLane lane, final long nowNanos) {
        Objects.requireNonNull(lane, "lane");
        if (lane == WorkLane.CHUNK_GEN_DISPATCH) {
            if (this.lastChunkGenActiveNanos == Long.MIN_VALUE || nowNanos > this.lastChunkGenActiveNanos) {
                this.lastChunkGenActiveNanos = nowNanos;
            }
            this.lentToLcaIoNanos = 0L;
            this.lentToPacketFlushNanos = 0L;
        }
    }

    /**
     * Returns {@code true} when {@link WorkLane#CHUNK_GEN_DISPATCH} has been idle for at least
     * the configured {@code worldgen-quiet-window-ms}.
     */
    public synchronized boolean isChunkGenQuiescent(final long nowNanos) {
        if (this.lastChunkGenActiveNanos == Long.MIN_VALUE) {
            return true;
        }
        final LendingPolicy policy = this.lendingPolicySupplier.get();
        return (nowNanos - this.lastChunkGenActiveNanos) >= policy.worldgenQuietWindowNanos();
    }

    /**
     * Returns the nanosecond headroom currently lent from {@link WorkLane#CHUNK_GEN_DISPATCH}
     * to {@code lane} (always {@code 0} for non-borrowing lanes or when chunk gen is active).
     */
    public synchronized long currentLentBudgetNanos(final WorkLane lane) {
        Objects.requireNonNull(lane, "lane");
        return switch (lane) {
            case OFF_TICK_LCA_IO -> this.lentToLcaIoNanos;
            case PACKET_FLUSH -> this.lentToPacketFlushNanos;
            case CHUNK_GEN_DISPATCH, SHARD_MIGRATION -> 0L;
        };
    }

    /**
     * Evaluates one control step for {@code lane} given observed region tick duration ({@code msptMs})
     * against {@code targetMsptMs}, refills the lane's nanosecond token bucket (including any
     * eligible idle {@link WorkLane#CHUNK_GEN_DISPATCH} lending), and returns the updated per-tick
     * budget in nanoseconds.
     */
    public synchronized long evaluateLaneBudgetNanos(
        final WorkLane lane,
        final double msptMs,
        final double targetMsptMs,
        final long signalLagNanos,
        final boolean stale,
        final long nowNanos
    ) {
        Objects.requireNonNull(lane, "lane");
        final AimdLimiter limiter = limiterFor(lane);
        final TickTokenBucket bucket = bucketFor(lane);
        final boolean breached = Double.isFinite(msptMs) && Double.isFinite(targetMsptMs) && msptMs > targetMsptMs;
        final double breachSeverity = !breached
            ? 0.0D
            : Math.min(2.0D, (msptMs - targetMsptMs) / Math.max(1.0D, 50.0D - targetMsptMs));
        // AIMD breach feedback applies strictly to the evaluated lane (never penalizes CHUNK_GEN_DISPATCH for a borrower's breach).
        final double publishedMs = limiter.evaluateGraded(
            limiter.ceiling(),
            breachSeverity,
            Math.max(0L, signalLagNanos),
            stale,
            false,
            nowNanos
        );
        final long baseCeilingNanos = Math.max(MS_TO_NS, Math.round(publishedMs * MS_TO_NS));
        final long lentNanos = computeLentNanosFor(lane, breached, nowNanos);
        final long effectiveCeilingNanos = baseCeilingNanos + lentNanos;
        bucket.refill(effectiveCeilingNanos, nowNanos);
        return effectiveCeilingNanos;
    }

    /**
     * Charges {@code debitNanos} of mechanics-neutral work against {@code lane} and returns
     * {@code true} if the lane still has non-negative token headroom remaining.
     */
    public synchronized boolean chargeWork(final WorkLane lane, final long debitNanos, final long nowNanos) {
        Objects.requireNonNull(lane, "lane");
        if (lane == WorkLane.CHUNK_GEN_DISPATCH && debitNanos > 0L) {
            recordLaneActivity(WorkLane.CHUNK_GEN_DISPATCH, nowNanos);
        }
        final AimdLimiter limiter = limiterFor(lane);
        final long baseCeilingNanos = Math.max(MS_TO_NS, Math.round(limiter.publishedValue() * MS_TO_NS));
        final long lentNanos = isChunkGenQuiescent(nowNanos) ? currentLentBudgetNanos(lane) : 0L;
        return bucketFor(lane).charge(debitNanos, baseCeilingNanos + lentNanos, nowNanos) >= 0L;
    }

    public synchronized double currentPublishedMs(final WorkLane lane) {
        return limiterFor(Objects.requireNonNull(lane, "lane")).publishedValue();
    }

    private long computeLentNanosFor(final WorkLane lane, final boolean breached, final long nowNanos) {
        if (lane != WorkLane.OFF_TICK_LCA_IO && lane != WorkLane.PACKET_FLUSH) {
            return 0L;
        }
        final LendingPolicy policy = this.lendingPolicySupplier.get();
        if (!policy.enabled() || policy.maxLendPct() <= 0 || breached || !isChunkGenQuiescent(nowNanos)) {
            setLentNanos(lane, 0L);
            return 0L;
        }
        final long chunkGenBudgetNanos = Math.max(MS_TO_NS, Math.round(this.chunkGenLimiter.publishedValue() * MS_TO_NS));
        final long maxTotalLentNanos = (chunkGenBudgetNanos * policy.maxLendPct()) / 100L;
        // Split cap evenly across the two borrowing lanes so combined lending never exceeds maxLendPct.
        final long perBorrowerNanos = maxTotalLentNanos / 2L;
        setLentNanos(lane, perBorrowerNanos);
        return perBorrowerNanos;
    }

    private void setLentNanos(final WorkLane lane, final long nanos) {
        if (lane == WorkLane.OFF_TICK_LCA_IO) {
            this.lentToLcaIoNanos = nanos;
        } else if (lane == WorkLane.PACKET_FLUSH) {
            this.lentToPacketFlushNanos = nanos;
        }
    }

    private AimdLimiter limiterFor(final WorkLane lane) {
        return switch (lane) {
            case CHUNK_GEN_DISPATCH -> this.chunkGenLimiter;
            case OFF_TICK_LCA_IO -> this.lcaIoLimiter;
            case PACKET_FLUSH -> this.packetFlushLimiter;
            case SHARD_MIGRATION -> this.shardMigrationLimiter;
        };
    }

    private TickTokenBucket bucketFor(final WorkLane lane) {
        return switch (lane) {
            case CHUNK_GEN_DISPATCH -> this.chunkGenBucket;
            case OFF_TICK_LCA_IO -> this.lcaIoBucket;
            case PACKET_FLUSH -> this.packetFlushBucket;
            case SHARD_MIGRATION -> this.shardMigrationBucket;
        };
    }
}
