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
 * Layer 2 contextual region-splitting policy ({@code Empty-Halo Seam Split}, {@code goldleaf-ADR-041}).
 *
 * <p>Engages only when {@code enabled == true}, at least one idle Folia tick thread is available,
 * the target region's 5-second rolling MSPT meets or exceeds {@code enterMspt}, and the region is
 * outside its per-region split/merge hysteresis cooldown window. Cooldown entries are bounded and
 * deterministically evicted when regions die ({@code S-002}).</p>
 */
public final class GoldLeafContextualRegionSplitPolicy implements ContextualRegionSplitSpi.Provider {

    private static final int MAX_TRACKED_REGIONS = 4096;
    private static final long ATTEMPT_BACKOFF_MAX_NANOS = TimeUnit.SECONDS.toNanos(2L);

    private volatile boolean enabled;
    private volatile double enterMspt;
    private volatile long cooldownNanos;

    private final IntUnaryOperator idleTickThreadsSupplier;
    private final ConcurrentHashMap<Long, Long> regionCooldownUntilNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> regionAttemptBackoffUntilNanos = new ConcurrentHashMap<>();

    private final AtomicLong emptyHaloMergesSkipped = new AtomicLong();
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
        if (!this.enabled) {
            return false;
        }
        if (neighbourRollingMspt5s < this.enterMspt) {
            return false;
        }
        if (this.idleTickThreadsSupplier.applyAsInt(1) <= 0) {
            return false;
        }
        if (this.isInCooldown(this.regionCooldownUntilNanos, neighbourRegionId, nowNanos)) {
            return false;
        }
        this.emptyHaloMergesSkipped.incrementAndGet();
        return true;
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
        if (this.isInCooldown(this.regionCooldownUntilNanos, regionId, nowNanos)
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
