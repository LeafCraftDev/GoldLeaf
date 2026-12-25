package io.papermc.paper.spark;

import ca.spottedleaf.common.time.TickData;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import me.lucko.spark.api.statistic.misc.DoubleAverageInfo;
import me.lucko.spark.paper.common.monitor.tick.TickStatistics;
import me.lucko.spark.paper.common.util.ImmutableDoubleAverageInfo;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.jspecify.annotations.Nullable;

/**
 * Region-aware {@link TickStatistics} backed by Folia's lock-free {@link TickData} reports.
 *
 * <p>Reports worst-case (minimum) TPS and worst-case (highest mean) MSPT across the global
 * tick handle and all active region handles so {@code /spark tps} and profiler metadata
 * accurately reflect hotspot region load without cross-region locking ({@code S-005},
 * {@code F-001}). Layer 1 upstream-candidate class with zero {@code dev.leafcraft.goldleaf}
 * imports.</p>
 *
 * @governedBy goldleaf-ADR-011
 * @governedBy goldleaf-ADR-001
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class RegionTickStatistics implements TickStatistics {

    private static final double NANOS_TO_MILLIS = 1.0e-6d;
    private static final double DEFAULT_TPS = TickRegionScheduler.TICK_RATE;
    private static final ImmutableDoubleAverageInfo ZERO_DURATION = new ImmutableDoubleAverageInfo(0.0d, 0.0d, 0.0d, 0.0d, 0.0d);

    private final Supplier<List<TickRegionScheduler.RegionScheduleHandle>> handleSupplier;

    public RegionTickStatistics(final Server server) {
        this(() -> collectHandles(Objects.requireNonNull(server, "server")));
    }

    public RegionTickStatistics(final Supplier<List<TickRegionScheduler.RegionScheduleHandle>> handleSupplier) {
        this.handleSupplier = Objects.requireNonNull(handleSupplier, "handleSupplier");
    }

    private static List<TickRegionScheduler.RegionScheduleHandle> collectHandles(final Server server) {
        final List<TickRegionScheduler.RegionScheduleHandle> handles = new ArrayList<>();
        final TickRegionScheduler.RegionScheduleHandle global = RegionizedServer.getGlobalTickData();
        if (global != null) {
            handles.add(global);
        }
        for (final World world : server.getWorlds()) {
            if (world instanceof CraftWorld craftWorld) {
                final ServerLevel level = craftWorld.getHandle();
                level.regioniser.computeForAllRegions(region -> {
                    final TickRegionScheduler.RegionScheduleHandle handle = region.getData().getRegionSchedulingHandle();
                    if (handle != null) {
                        handles.add(handle);
                    }
                });
            }
        }
        return handles;
    }

    @Override
    public int gameTargetTps() {
        return TickRegionScheduler.TICK_RATE;
    }

    @Override
    public double tps5Sec() {
        return this.worstTps(TickRegionScheduler.RegionScheduleHandle::getTickReport5s);
    }

    @Override
    public double tps10Sec() {
        // Folia exposes a 15s rolling window as the nearest match for Spark's 10s slot
        return this.worstTps(TickRegionScheduler.RegionScheduleHandle::getTickReport15s);
    }

    @Override
    public double tps1Min() {
        return this.worstTps(TickRegionScheduler.RegionScheduleHandle::getTickReport1m);
    }

    @Override
    public double tps5Min() {
        return this.worstTps(TickRegionScheduler.RegionScheduleHandle::getTickReport5m);
    }

    @Override
    public double tps15Min() {
        return this.worstTps(TickRegionScheduler.RegionScheduleHandle::getTickReport15m);
    }

    @Override
    public boolean isDurationSupported() {
        return true;
    }

    @Override
    public DoubleAverageInfo duration10Sec() {
        return this.worstDuration(TickRegionScheduler.RegionScheduleHandle::getTickReport15s);
    }

    @Override
    public DoubleAverageInfo duration1Min() {
        return this.worstDuration(TickRegionScheduler.RegionScheduleHandle::getTickReport1m);
    }

    @Override
    public DoubleAverageInfo duration5Min() {
        return this.worstDuration(TickRegionScheduler.RegionScheduleHandle::getTickReport5m);
    }

    private double worstTps(
        final BiFunction<TickRegionScheduler.RegionScheduleHandle, Long, TickData.TickReportData> reportFn
    ) {
        final List<TickRegionScheduler.RegionScheduleHandle> handles = this.handleSupplier.get();
        if (handles == null || handles.isEmpty()) {
            return DEFAULT_TPS;
        }
        final long now = System.nanoTime();
        double minTps = DEFAULT_TPS;
        boolean found = false;
        for (final TickRegionScheduler.RegionScheduleHandle handle : handles) {
            if (handle == null) {
                continue;
            }
            final TickData.TickReportData report = reportFn.apply(handle, now);
            if (report == null) {
                continue;
            }
            final double avg = report.tpsData().segmentAll().average();
            if (!Double.isNaN(avg) && !Double.isInfinite(avg)) {
                if (!found || avg < minTps) {
                    minTps = avg;
                    found = true;
                }
            }
        }
        return found ? Math.max(0.0d, Math.min(DEFAULT_TPS, minTps)) : DEFAULT_TPS;
    }

    private DoubleAverageInfo worstDuration(
        final BiFunction<TickRegionScheduler.RegionScheduleHandle, Long, TickData.TickReportData> reportFn
    ) {
        final List<TickRegionScheduler.RegionScheduleHandle> handles = this.handleSupplier.get();
        if (handles == null || handles.isEmpty()) {
            return ZERO_DURATION;
        }
        final long now = System.nanoTime();
        TickData.TickReportData worstReport = null;
        double worstMeanNs = -1.0d;
        for (final TickRegionScheduler.RegionScheduleHandle handle : handles) {
            if (handle == null) {
                continue;
            }
            final TickData.TickReportData report = reportFn.apply(handle, now);
            if (report == null) {
                continue;
            }
            final double meanNs = report.timePerTickData().segmentAll().average();
            if (!Double.isNaN(meanNs) && !Double.isInfinite(meanNs) && meanNs > worstMeanNs) {
                worstMeanNs = meanNs;
                worstReport = report;
            }
        }
        return toDurationInfo(worstReport);
    }

    static DoubleAverageInfo toDurationInfo(final TickData.@Nullable TickReportData report) {
        if (report == null) {
            return ZERO_DURATION;
        }
        final TickData.SegmentedAverage tickTime = report.timePerTickData();
        final TickData.SegmentData all = tickTime.segmentAll();
        final double meanMs = Math.max(0.0d, all.average() * NANOS_TO_MILLIS);
        final double maxMs = Math.max(0.0d, all.greatest() * NANOS_TO_MILLIS);
        final double minMs = Math.max(0.0d, all.least() * NANOS_TO_MILLIS);
        final double medianMs = Math.max(0.0d, all.median() * NANOS_TO_MILLIS);
        final double p95Ns = tickTime.segment95PercentBest().count() > 0
            ? tickTime.segment95PercentBest().greatest()
            : all.greatest();
        final double p95Ms = Math.max(0.0d, p95Ns * NANOS_TO_MILLIS);
        return new ImmutableDoubleAverageInfo(meanMs, maxMs, minMs, medianMs, p95Ms);
    }
}
