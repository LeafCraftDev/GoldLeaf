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
import java.util.concurrent.TimeoutException;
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
    public static final long DEFAULT_DISPATCH_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(500L);

    private volatile boolean enabled;
    private volatile double enterMspt;
    private volatile double exitMspt;
    private volatile int maxWorkers;
    private final long dispatchTimeoutNanos;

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
    private final AtomicInteger activeFanOutWorkers = new AtomicInteger();

    private final AtomicLong parallelDispatches = new AtomicLong();
    private final AtomicLong borrowedEdfDispatches = new AtomicLong();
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
            RegionReadOnlyFanOut::currentRegionId,
            DEFAULT_DISPATCH_TIMEOUT_NANOS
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
        this(
            enabled,
            enterMspt,
            exitMspt,
            maxWorkers,
            idleWorkersSupplier,
            regionMsptSupplier,
            regionIdSupplier,
            DEFAULT_DISPATCH_TIMEOUT_NANOS
        );
    }

    RegionReadOnlyFanOut(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int maxWorkers,
        final IntUnaryOperator idleWorkersSupplier,
        final DoubleSupplier regionMsptSupplier,
        final LongSupplier regionIdSupplier,
        final long dispatchTimeoutNanos
    ) {
        this.idleWorkersSupplier = idleWorkersSupplier;
        this.regionMsptSupplier = regionMsptSupplier;
        this.regionIdSupplier = regionIdSupplier;
        this.dispatchTimeoutNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1L), dispatchTimeoutNanos);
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
        final int effectiveMax = resolveEffectiveMaxWorkers(this.maxWorkers);
        final int effectiveMin = Math.max(1, minChunkPerWorker);
        final int maxSlicesByWork = totalItems / effectiveMin;
        final int totalSlices = Math.min(1 + idle, maxSlicesByWork);
        if (totalSlices <= 1) {
            return false;
        }

        final int workerSlices = this.tryAcquireWorkerPermits(totalSlices - 1, effectiveMax);
        if (workerSlices <= 0) {
            return false;
        }

        final int activeParticipants = workerSlices + 1;
        final int chunkSize = Math.max(effectiveMin, Math.max(1, totalItems / Math.max(1, activeParticipants * 4)));
        final AtomicInteger nextIndex = new AtomicInteger(0);
        final AtomicReference<Throwable> firstFailure = new AtomicReference<>();

        // Prefer borrowing idle threads from Folia's existing EDFSchedulerThreadPool (zero extra daemon pool)
        if (TickRegionScheduler.canBorrowIdleRegionWorkers()) {
            final Runnable stealLoop = () -> {
                QsbrReclaimer.enterOnline();
                try {
                    while (firstFailure.get() == null) {
                        final int start = nextIndex.getAndAdd(chunkSize);
                        if (start >= totalItems) {
                            break;
                        }
                        final int end = Math.min(totalItems, start + chunkSize);
                        rangeAction.accept(start, end);
                    }
                } catch (final Throwable t) {
                    firstFailure.compareAndSet(null, t);
                } finally {
                    QsbrReclaimer.exitToQuiescent();
                }
            };
            final boolean completed = TickRegionScheduler.tryDispatchBorrowedWorkSteal(
                workerSlices,
                stealLoop,
                this.activeFanOutWorkers::decrementAndGet,
                this.dispatchTimeoutNanos
            );
            if (!completed) {
                this.workerExceptionFallbacks.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-ReadFanOut S-004] Borrowed EDF work-steal timed out or was interrupted after {} ms (helpers={}); falling back to serial execution",
                    TimeUnit.NANOSECONDS.toMillis(this.dispatchTimeoutNanos),
                    workerSlices
                );
                return false;
            }
            final Throwable failure = firstFailure.get();
            if (failure != null) {
                this.workerExceptionFallbacks.incrementAndGet();
                LOGGER.warn(
                    "[GoldLeaf-ReadFanOut S-004] Borrowed EDF work-steal worker failed (helpers={}); falling back to serial execution",
                    workerSlices,
                    failure
                );
                return false;
            }
            this.borrowedEdfDispatches.incrementAndGet();
            this.parallelDispatches.incrementAndGet();
            return true;
        }

        final ExecutorService pool = this.ensurePool(effectiveMax);
        if (pool == null || pool.isShutdown()) {
            this.activeFanOutWorkers.addAndGet(-workerSlices);
            return false;
        }

        final CountDownLatch latch = new CountDownLatch(workerSlices);

        int submitted = 0;
        for (int s = 0; s < workerSlices; s++) {
            try {
                pool.execute(() -> {
                    QsbrReclaimer.enterOnline();
                    try {
                        while (firstFailure.get() == null) {
                            final int start = nextIndex.getAndAdd(chunkSize);
                            if (start >= totalItems) {
                                break;
                            }
                            final int end = Math.min(totalItems, start + chunkSize);
                            rangeAction.accept(start, end);
                        }
                    } catch (final Throwable t) {
                        firstFailure.compareAndSet(null, t);
                    } finally {
                        QsbrReclaimer.exitToQuiescent();
                        this.activeFanOutWorkers.decrementAndGet();
                        latch.countDown();
                    }
                });
                submitted++;
            } catch (final RejectedExecutionException ex) {
                firstFailure.compareAndSet(null, ex);
                final int unsubmitted = workerSlices - s;
                this.activeFanOutWorkers.addAndGet(-unsubmitted);
                for (int rem = s; rem < workerSlices; rem++) {
                    latch.countDown();
                }
                break;
            }
        }

        // Owning TickThread participates in dynamic work-stealing so it never idles while workers run
        if (firstFailure.get() == null) {
            QsbrReclaimer.enterOnline();
            try {
                while (firstFailure.get() == null) {
                    final int start = nextIndex.getAndAdd(chunkSize);
                    if (start >= totalItems) {
                        break;
                    }
                    final int end = Math.min(totalItems, start + chunkSize);
                    rangeAction.accept(start, end);
                }
            } catch (final Throwable t) {
                firstFailure.compareAndSet(null, t);
            } finally {
                QsbrReclaimer.exitToQuiescent();
            }
        }

        final long deadlineNanos = System.nanoTime() + this.dispatchTimeoutNanos;
        boolean interrupted = false;
        boolean completed = false;
        while (true) {
            final long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                completed = latch.getCount() == 0L;
                break;
            }
            try {
                if (latch.await(remaining, TimeUnit.NANOSECONDS)) {
                    completed = true;
                    break;
                }
            } catch (final InterruptedException e) { // NOSONAR java:S2142 interrupt status restored after bounded await
                interrupted = true;
            }
        }
        if (!completed) {
            firstFailure.compareAndSet(null, new TimeoutException(
                "Read-only fan-out timed out after " + TimeUnit.NANOSECONDS.toMillis(this.dispatchTimeoutNanos) + " ms"
            ));
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            this.workerExceptionFallbacks.incrementAndGet();
            LOGGER.warn(
                "[GoldLeaf-ReadFanOut S-004] Timed out awaiting read-only fan-out workers after {} ms (submitted={}); falling back to serial execution",
                TimeUnit.NANOSECONDS.toMillis(this.dispatchTimeoutNanos),
                submitted
            );
            return false;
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

    private int tryAcquireWorkerPermits(final int requested, final int maxPermits) {
        if (requested <= 0 || maxPermits <= 0) {
            return 0;
        }
        while (true) {
            final int current = this.activeFanOutWorkers.get();
            final int available = maxPermits - current;
            if (available <= 0) {
                return 0;
            }
            final int grant = Math.min(requested, available);
            if (this.activeFanOutWorkers.compareAndSet(current, current + grant)) {
                return grant;
            }
        }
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

    public long borrowedEdfDispatches() {
        return this.borrowedEdfDispatches.get();
    }

    public long workerExceptionFallbacks() {
        return this.workerExceptionFallbacks.get();
    }
}
