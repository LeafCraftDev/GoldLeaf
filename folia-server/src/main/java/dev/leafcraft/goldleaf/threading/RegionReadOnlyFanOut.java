package dev.leafcraft.goldleaf.threading;

import com.mojang.logging.LogUtils;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Layer 2 Phase-Split Read-Only dynamic intra-region fan-out coordinator ({@code goldleaf-ADR-039}).
 *
 * <p>Borrows idle tick-thread capacity when a single region is overloaded
 * ({@code idleTickThreads >= 1} and region rolling 5s MSPT crosses the hysteresis thresholds)
 * to run strictly read-only, zero-event, zero-mutation compute slices in parallel while the
 * owning {@code TickThread} participates and commits results serially. Scales cleanly to
 * {@code 0} workers when multiple regions saturate CPU cores, fails closed to serial execution
 * on any worker exception ({@code S-004}), and terminates daemon workers deterministically on
 * server shutdown ({@code S-002}).</p>
 */
public final class RegionReadOnlyFanOut implements RegionReadFanOutSpi.Provider {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MAX_HYSTERESIS_REGIONS = 4096;
    private static final int AUTO_SCALE_MAX_WORKERS_CAP = 16;

    private volatile boolean enabled;
    private volatile double enterMspt;
    private volatile double exitMspt;
    private volatile int maxWorkers;

    /**
     * Resolves configured {@code maxWorkers} ({@code 0} = auto-scale to configured tick threads
     * minus 1, capped at {@value #AUTO_SCALE_MAX_WORKERS_CAP}; explicit {@code 1..32} honored).
     */
    public static int resolveEffectiveMaxWorkers(final int configuredMaxWorkers) {
        if (configuredMaxWorkers <= 0) {
            return Math.min(
                AUTO_SCALE_MAX_WORKERS_CAP,
                Math.max(1, TickRegionScheduler.getConfiguredTickThreads() - 1)
            );
        }
        return Math.min(32, configuredMaxWorkers);
    }

    private final IntUnaryOperator idleWorkersSupplier;
    private final DoubleSupplier regionMsptSupplier;
    private final LongSupplier regionIdSupplier;

    private final ConcurrentHashMap<Long, Boolean> regionActiveState = new ConcurrentHashMap<>();
    private final Object poolLock = new Object();
    private volatile @Nullable ExecutorService workerPool;
    private volatile int poolSize;

    private final AtomicLong parallelDispatches = new AtomicLong();
    private final AtomicLong workerExceptionFallbacks = new AtomicLong();

    public RegionReadOnlyFanOut(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int maxWorkers
    ) {
        this(
            enabled,
            enterMspt,
            exitMspt,
            maxWorkers,
            TickRegionScheduler::getAvailableIdleTickThreads,
            TickRegionScheduler::getCurrentRegionRollingMspt5s,
            RegionReadOnlyFanOut::currentRegionId
        );
    }

    public RegionReadOnlyFanOut(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int maxWorkers,
        final IntUnaryOperator idleWorkersSupplier,
        final DoubleSupplier regionMsptSupplier,
        final LongSupplier regionIdSupplier
    ) {
        this.idleWorkersSupplier = idleWorkersSupplier;
        this.regionMsptSupplier = regionMsptSupplier;
        this.regionIdSupplier = regionIdSupplier;
        this.reconfigure(enabled, enterMspt, exitMspt, maxWorkers);
    }

    public void reconfigure(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int maxWorkers
    ) {
        this.enabled = enabled;
        this.enterMspt = enterMspt;
        this.exitMspt = exitMspt;
        this.maxWorkers = Math.max(0, Math.min(32, maxWorkers));
        if (!enabled) {
            this.regionActiveState.clear();
            this.shutdownPool();
        }
    }

    private static long currentRegionId() {
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region =
            TickRegionScheduler.getCurrentRegion();
        return region != null ? region.id : -1L; // NOSONAR java:S2583 getCurrentRegion() returns null off-tick despite @NullMarked
    }

    @Override
    public int availableIdleWorkers() {
        if (!this.enabled) {
            return 0;
        }
        final int effectiveMax = resolveEffectiveMaxWorkers(this.maxWorkers);
        return Math.max(0, Math.min(effectiveMax, this.idleWorkersSupplier.applyAsInt(effectiveMax)));
    }

    @Override
    public boolean isFanOutActive(final @Nullable ServerLevel level, final int workloadSize) {
        if (!this.enabled || workloadSize <= 1) {
            return false;
        }
        final int idle = this.availableIdleWorkers();
        if (idle < 1) {
            return false;
        }
        final long regionId = this.regionIdSupplier.getAsLong();
        final double mspt = this.regionMsptSupplier.getAsDouble();
        if (!Double.isFinite(mspt)) {
            return false;
        }
        if (this.regionActiveState.size() > MAX_HYSTERESIS_REGIONS) {
            this.regionActiveState.clear();
        }
        final boolean wasActive = Boolean.TRUE.equals(this.regionActiveState.get(regionId));
        final boolean nowActive;
        if (wasActive) {
            nowActive = mspt > this.exitMspt;
        } else {
            nowActive = mspt >= this.enterMspt;
        }
        if (nowActive != wasActive) {
            if (nowActive) {
                this.regionActiveState.put(regionId, Boolean.TRUE);
            } else {
                this.regionActiveState.remove(regionId);
            }
        }
        return nowActive;
    }

    @Override
    public boolean dispatchRange(
        final int totalItems,
        final int minChunkPerWorker,
        final RegionReadFanOutSpi.RangeTask rangeAction
    ) {
        if (!this.enabled || totalItems <= 1 || rangeAction == null) {
            return false;
        }
        final int idle = this.availableIdleWorkers();
        if (idle < 1) {
            return false;
        }
        final int effectiveMin = Math.max(1, minChunkPerWorker);
        final int maxSlicesByWork = totalItems / effectiveMin;
        final int totalSlices = Math.min(1 + idle, maxSlicesByWork);
        if (totalSlices <= 1) {
            return false;
        }

        final ExecutorService pool = this.ensurePool(resolveEffectiveMaxWorkers(this.maxWorkers));
        if (pool == null || pool.isShutdown()) {
            return false;
        }

        final int workerSlices = totalSlices - 1;
        final int baseSlice = totalItems / totalSlices;
        final int remainder = totalItems % totalSlices;

        final CountDownLatch latch = new CountDownLatch(workerSlices);
        final AtomicReference<Throwable> firstFailure = new AtomicReference<>();

        int offset = baseSlice + (0 < remainder ? 1 : 0);
        final int ownerEnd = offset;

        int submitted = 0;
        for (int s = 1; s < totalSlices; s++) {
            final int sliceStart = offset;
            final int sliceLen = baseSlice + (s < remainder ? 1 : 0);
            final int sliceEnd = sliceStart + sliceLen;
            offset = sliceEnd;
            try {
                pool.execute(() -> {
                    QsbrReclaimer.enterOnline();
                    try {
                        if (firstFailure.get() == null) {
                            rangeAction.accept(sliceStart, sliceEnd);
                        }
                    } catch (final Throwable t) {
                        firstFailure.compareAndSet(null, t);
                    } finally {
                        QsbrReclaimer.exitToQuiescent();
                        latch.countDown();
                    }
                });
                submitted++;
            } catch (final RejectedExecutionException ex) {
                firstFailure.compareAndSet(null, ex);
                // Count down remaining unsubmitted slices
                for (int rem = s; rem < totalSlices; rem++) {
                    latch.countDown();
                }
                break;
            }
        }

        // Owning TickThread executes slice 0 immediately so it never idles while workers run
        if (firstFailure.get() == null) {
            QsbrReclaimer.enterOnline();
            try {
                rangeAction.accept(0, ownerEnd);
            } catch (final Throwable t) {
                firstFailure.compareAndSet(null, t);
            } finally {
                QsbrReclaimer.exitToQuiescent();
            }
        }

        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (final InterruptedException e) { // NOSONAR java:S2142 interrupt status restored immediately after latch drains
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            this.workerExceptionFallbacks.incrementAndGet();
            LOGGER.warn("[GoldLeaf-ReadFanOut S-004] Interrupted awaiting read-only fan-out workers; falling back to serial execution");
            return false;
        }

        final Throwable failure = firstFailure.get();
        if (failure != null) {
            this.workerExceptionFallbacks.incrementAndGet();
            LOGGER.warn("[GoldLeaf-ReadFanOut S-004] Read-only fan-out worker failed (submitted={}); falling back to serial execution",
                submitted, failure);
            return false;
        }

        this.parallelDispatches.incrementAndGet();
        return true;
    }

    private @Nullable ExecutorService ensurePool(final int desiredWorkers) {
        final ExecutorService existing = this.workerPool;
        if (existing != null && !existing.isShutdown() && this.poolSize == desiredWorkers) {
            return existing;
        }
        synchronized (this.poolLock) {
            final ExecutorService recheck = this.workerPool;
            if (recheck != null && !recheck.isShutdown() && this.poolSize == desiredWorkers) {
                return recheck;
            }
            if (recheck != null) {
                recheck.shutdown();
            }
            final AtomicInteger threadId = new AtomicInteger();
            final ExecutorService created = Executors.newFixedThreadPool(desiredWorkers, runnable -> {
                final Thread t = new Thread(runnable, "GoldLeaf-ReadFanOut-" + threadId.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
            this.workerPool = created;
            this.poolSize = desiredWorkers;
            return created;
        }
    }

    private void shutdownPool() {
        final ExecutorService pool;
        synchronized (this.poolLock) {
            pool = this.workerPool;
            this.workerPool = null;
            this.poolSize = 0;
        }
        if (pool != null) {
            pool.shutdownNow();
            try {
                pool.awaitTermination(2L, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void shutdown() {
        this.enabled = false;
        this.regionActiveState.clear();
        this.shutdownPool();
    }

    public long parallelDispatches() {
        return this.parallelDispatches.get();
    }

    public long workerExceptionFallbacks() {
        return this.workerExceptionFallbacks.get();
    }
}
