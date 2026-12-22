package dev.leafcraft.goldleaf.threading;

import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntUnaryOperator;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 contextual region-splitting and load-gated causal merge policy ({@code Empty-Halo Seam Split},
 * {@code goldleaf-ADR-041}, {@code goldleaf-ADR-061}).
 *
 * <p>Engages only when {@code enabled == true} and at least one idle Folia tick thread is available.
 * Light-region pairs whose combined 5-second rolling MSPT sits below
 * {@value #COMBINED_MERGE_BUDGET_MSPT} ms merge freely for stock Folia simplicity. Heavy pairs
 * meeting or exceeding {@value #COMBINED_MERGE_BUDGET_MSPT} ms (or a single neighbor meeting
 * {@code enterMspt}) refuse empty-halo bridge merges unless causal seam flux meets
 * {@value #STRONG_MERGE_FLUX_THRESHOLD}. Under emergency sub-20 TPS overload
 * ({@code >=} {@value #EMERGENCY_SPLIT_MSPT} ms), split attempts bypass the post-merge cooldown
 * while preserving the bounded 2-second attempt backoff. Cooldown entries are bounded and
 * deterministically evicted when regions die ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-041, goldleaf-ADR-061
 * @trace REQ-GL-SCHED-006, REQ-GL-SCHED-008, F-001, S-002
 */
public final class GoldLeafContextualRegionSplitPolicy implements ContextualRegionSplitSpi.Provider {

    public static final double COMBINED_MERGE_BUDGET_MSPT = 16.0D;
    public static final int STRONG_MERGE_FLUX_THRESHOLD = 4;
    public static final double EMERGENCY_SPLIT_MSPT = 75.0D;

    private static final int MAX_TRACKED_REGIONS = 4096;
    private static final long ATTEMPT_BACKOFF_MAX_NANOS = TimeUnit.SECONDS.toNanos(2L);

    private volatile boolean enabled;
    private volatile double enterMspt;
    private volatile long cooldownNanos;

    private final IntUnaryOperator idleTickThreadsSupplier;
    private final ConcurrentHashMap<Long, Long> regionCooldownUntilNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> regionAttemptBackoffUntilNanos = new ConcurrentHashMap<>();

    private final AtomicLong emptyHaloMergesSkipped = new AtomicLong();
    private final AtomicLong bridgeWeldMergesSkipped = new AtomicLong();
    private final AtomicLong strongCausalMergesAllowed = new AtomicLong();
    private final AtomicLong contextualSplitAttempts = new AtomicLong();
    private final AtomicLong regionsSplitRecorded = new AtomicLong();

    public GoldLeafContextualRegionSplitPolicy(
        final boolean enabled,
        final double enterMspt,
        final int cooldownSeconds
    ) {
        this(enabled, enterMspt, cooldownSeconds, TickRegionScheduler::getAvailableIdleTickThreads);
    }

    public GoldLeafContextualRegionSplitPolicy(
        final boolean enabled,
        final double enterMspt,
        final int cooldownSeconds,
        final IntUnaryOperator idleTickThreadsSupplier
    ) {
        this.idleTickThreadsSupplier = idleTickThreadsSupplier;
        this.reconfigure(enabled, enterMspt, cooldownSeconds);
    }

    public void reconfigure(final boolean enabled, final double enterMspt, final int cooldownSeconds) {
        this.enabled = enabled;
        this.enterMspt = enterMspt;
        this.cooldownNanos = TimeUnit.SECONDS.toNanos(Math.max(1, cooldownSeconds));
        if (!enabled) {
            this.regionCooldownUntilNanos.clear();
            this.regionAttemptBackoffUntilNanos.clear();
        }
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public long emptyHaloMergesSkipped() {
        return this.emptyHaloMergesSkipped.get();
    }

    public long bridgeWeldMergesSkipped() {
        return this.bridgeWeldMergesSkipped.get();
    }

    public long strongCausalMergesAllowed() {
        return this.strongCausalMergesAllowed.get();
    }

    public long contextualSplitAttempts() {
        return this.contextualSplitAttempts.get();
    }

    public long regionsSplitRecorded() {
        return this.regionsSplitRecorded.get();
    }

    public int trackedCooldownCount() {
        return this.regionCooldownUntilNanos.size();
    }

    @Override
    public boolean shouldSkipEmptyHaloMerge(
        final @Nullable ServerLevel world,
        final long neighbourRegionId,
        final double neighbourRollingMspt5s,
        final long nowNanos
    ) {
        return this.shouldSkipEmptyHaloMerge(
            world,
            -1L,
            0.0D,
            neighbourRegionId,
            neighbourRollingMspt5s,
            0,
            nowNanos
        );
    }

    @Override
    public boolean shouldSkipEmptyHaloMerge(
        final @Nullable ServerLevel world,
        final long sourceRegionId,
        final double sourceRollingMspt5s,
        final long neighbourRegionId,
        final double neighbourRollingMspt5s,
        final int seamFluxScore,
        final long nowNanos
    ) {
        if (!this.enabled) {
            return false;
        }
        if (this.idleTickThreadsSupplier.applyAsInt(1) <= 0) {
            return false;
        }
        if (seamFluxScore >= STRONG_MERGE_FLUX_THRESHOLD) {
            this.strongCausalMergesAllowed.incrementAndGet();
            return false;
        }
        final boolean singleSideOverloaded = neighbourRollingMspt5s >= this.enterMspt;
        final double combinedMspt = Math.max(0.0D, sourceRollingMspt5s) + Math.max(0.0D, neighbourRollingMspt5s);
        final boolean combinedBridgeOverBudget = sourceRollingMspt5s > 0.0D
            && neighbourRollingMspt5s > 0.0D
            && combinedMspt >= COMBINED_MERGE_BUDGET_MSPT;
        if (!singleSideOverloaded && !combinedBridgeOverBudget) {
            return false;
        }
        final boolean emergencyCombined = combinedMspt >= EMERGENCY_SPLIT_MSPT
            || neighbourRollingMspt5s >= EMERGENCY_SPLIT_MSPT;
        if (!emergencyCombined && this.isInCooldown(this.regionCooldownUntilNanos, neighbourRegionId, nowNanos)) {
            return false;
        }
        this.emptyHaloMergesSkipped.incrementAndGet();
        if (combinedBridgeOverBudget && !singleSideOverloaded) {
            this.bridgeWeldMergesSkipped.incrementAndGet();
        }
        return true;
    }

    @Override
    public int querySeamFluxScore(
        final @Nullable ServerLevel world,
        final int sectionX,
        final int sectionZ,
        final int neighbourX,
        final int neighbourZ
    ) {
        if (!this.enabled || world == null) {
            return 0;
        }
        return RegionSeamFluxTracker.queryWorldEdgeFlux(world, sectionX, sectionZ, neighbourX, neighbourZ);
    }

    @Override
    public boolean shouldAttemptContextualSplit(
        final @Nullable ServerLevel world,
        final long regionId,
        final double regionRollingMspt5s,
        final long nowNanos
    ) {
        if (!this.enabled) {
            return false;
        }
        if (regionRollingMspt5s < this.enterMspt) {
            return false;
        }
        if (this.idleTickThreadsSupplier.applyAsInt(1) <= 0) {
            return false;
        }
        final boolean emergencyOverload = regionRollingMspt5s >= EMERGENCY_SPLIT_MSPT;
        if ((!emergencyOverload && this.isInCooldown(this.regionCooldownUntilNanos, regionId, nowNanos))
            || this.isInCooldown(this.regionAttemptBackoffUntilNanos, regionId, nowNanos)) {
            return false;
        }
        final long attemptBackoff = Math.min(this.cooldownNanos, ATTEMPT_BACKOFF_MAX_NANOS);
        this.putBoundedDeadline(this.regionAttemptBackoffUntilNanos, regionId, nowNanos + attemptBackoff, nowNanos);
        this.contextualSplitAttempts.incrementAndGet();
        return true;
    }

    @Override
    public void recordRegionSplit(final long regionId, final long nowNanos) {
        if (!this.enabled) {
            return;
        }
        this.regionAttemptBackoffUntilNanos.remove(regionId);
        this.putBoundedDeadline(this.regionCooldownUntilNanos, regionId, nowNanos + this.cooldownNanos, nowNanos);
        this.regionsSplitRecorded.incrementAndGet();
    }

    @Override
    public void recordRegionMerged(final long regionId, final long nowNanos) {
        if (!this.enabled) {
            return;
        }
        this.regionAttemptBackoffUntilNanos.remove(regionId);
        this.putBoundedDeadline(this.regionCooldownUntilNanos, regionId, nowNanos + this.cooldownNanos, nowNanos);
    }

    @Override
    public void recordRegionRemoved(final long regionId) {
        this.regionCooldownUntilNanos.remove(regionId);
        this.regionAttemptBackoffUntilNanos.remove(regionId);
    }

    private boolean isInCooldown(final ConcurrentHashMap<Long, Long> map, final long regionId, final long nowNanos) {
        final Long until = map.get(regionId);
        if (until == null) {
            return false;
        }
        if (nowNanos < until) {
            return true;
        }
        map.remove(regionId, until);
        return false;
    }

    private void putBoundedDeadline(
        final ConcurrentHashMap<Long, Long> map,
        final long regionId,
        final long untilNanos,
        final long nowNanos
    ) {
        if (!map.containsKey(regionId) && map.size() >= MAX_TRACKED_REGIONS) {
            map.entrySet().removeIf(entry -> entry.getValue() <= nowNanos);
            if (map.size() >= MAX_TRACKED_REGIONS) {
                Long oldestKey = null;
                Long oldestDeadline = null;
                for (final var entry : map.entrySet()) {
                    final Long val = entry.getValue();
                    if (oldestDeadline == null || val < oldestDeadline) {
                        oldestDeadline = val;
                        oldestKey = entry.getKey();
                    }
                }
                if (oldestKey != null) {
                    map.remove(oldestKey, oldestDeadline);
                }
            }
        }
        map.put(regionId, untilNanos);
    }
}
