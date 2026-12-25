package io.papermc.paper.spark;

import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Supplier;
import me.lucko.spark.paper.common.sampler.ThreadDumper;
import me.lucko.spark.paper.proto.SparkSamplerProtos;
import org.jspecify.annotations.Nullable;

/**
 * Region-aware {@link ThreadDumper} for Folia's multithreaded tick scheduler.
 *
 * <p>Dynamically resolves all alive {@link TickRegionScheduler} worker threads rather than
 * pinning Spark to the parked bootstrap {@code Server thread}. Layer 1 upstream-candidate
 * class with zero {@code dev.leafcraft.goldleaf} imports.</p>
 *
 * @governedBy goldleaf-ADR-011
 * @governedBy goldleaf-ADR-001
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class RegionThreadDumper implements ThreadDumper {

    public static final String REGION_THREAD_PREFIX = "Folia Region Scheduler Thread #";
    private static final String REGION_THREAD_REGEX = "^Folia Region Scheduler Thread #\\d+$";

    private final Supplier<Thread[]> aliveThreadsSupplier;

    public RegionThreadDumper() {
        this(RegionThreadDumper::defaultAliveThreads);
    }

    public RegionThreadDumper(final Supplier<Thread[]> aliveThreadsSupplier) {
        this.aliveThreadsSupplier = Objects.requireNonNull(aliveThreadsSupplier, "aliveThreadsSupplier");
    }

    @SuppressWarnings("java:S2583") // TickRegions.getScheduler()/getAliveThreads() can be null before scheduler init
    private static Thread[] defaultAliveThreads() {
        final TickRegionScheduler scheduler = TickRegions.getScheduler();
        if (scheduler == null) {
            return new Thread[0];
        }
        final Thread[] threads = scheduler.getAliveThreads();
        return threads != null ? threads : new Thread[0];
    }

    @Override
    public ThreadInfo[] dumpThreads(final ThreadMXBean threadBean) {
        final Thread[] alive = this.aliveThreadsSupplier.get();
        if (alive == null || alive.length == 0) {
            return new ThreadInfo[0];
        }
        long[] ids = new long[alive.length];
        int count = 0;
        for (final Thread thread : alive) {
            if (thread != null && thread.isAlive()) {
                ids[count++] = thread.threadId();
            }
        }
        if (count == 0) {
            return new ThreadInfo[0];
        }
        if (count != ids.length) {
            ids = Arrays.copyOf(ids, count);
        }
        final ThreadInfo[] raw = threadBean.getThreadInfo(ids, Integer.MAX_VALUE);
        if (raw == null || raw.length == 0) {
            return new ThreadInfo[0];
        }
        int nonNull = 0;
        for (final ThreadInfo info : raw) {
            if (info != null) {
                nonNull++;
            }
        }
        if (nonNull == raw.length) {
            return raw;
        }
        final ThreadInfo[] compact = new ThreadInfo[nonNull];
        int idx = 0;
        for (final ThreadInfo info : raw) {
            if (info != null) {
                compact[idx++] = info;
            }
        }
        return compact;
    }

    @Override
    public boolean isThreadIncluded(final long threadId, final @Nullable String threadName) {
        if (threadName != null && threadName.startsWith(REGION_THREAD_PREFIX)) {
            return true;
        }
        final Thread[] alive = this.aliveThreadsSupplier.get();
        if (alive != null) {
            for (final Thread thread : alive) {
                if (thread != null && thread.threadId() == threadId) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public SparkSamplerProtos.SamplerMetadata.ThreadDumper getMetadata() {
        return SparkSamplerProtos.SamplerMetadata.ThreadDumper.newBuilder()
            .setType(SparkSamplerProtos.SamplerMetadata.ThreadDumper.Type.REGEX)
            .addPatterns(REGION_THREAD_REGEX)
            .build();
    }
}
