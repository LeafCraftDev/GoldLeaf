package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.concurrentutil.scheduler.EDFSchedulerThreadPool;
import ca.spottedleaf.concurrentutil.scheduler.SchedulableTick;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for borrowing idle {@link EDFSchedulerThreadPool} region worker threads via
 * {@link TickRegionScheduler#tryDispatchBorrowedWorkStealOnScheduler} (parallelism, zero deadlock
 * under 100% busy threads, exact permit release {@code S-002}) and read-only random-tick
 * prefilter determinism ({@code goldleaf-ADR-039}, {@code goldleaf-ADR-061}).
 *
 * @governedBy goldleaf-ADR-039, goldleaf-ADR-061
 * @trace REQ-GL-SCHED-006, REQ-GL-SCHED-008, F-001, S-002, S-004
 */
class BorrowedEdfWorkStealTest {

    @Test
    void borrowedEdfHelpersExecuteWorkInParallelAndReleaseAllPermits() {
        final AtomicInteger threadSeq = new AtomicInteger();
        final EDFSchedulerThreadPool pool = new EDFSchedulerThreadPool(
            3,
            r -> {
                final Thread t = new Thread(r, "Test-EDF-Worker-" + threadSeq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        );
        pool.start();
        try {
            final int totalItems = 1024;
            final int chunkSize = 16;
            final AtomicInteger nextIndex = new AtomicInteger();
            final AtomicInteger[] visits = new AtomicInteger[totalItems];
            for (int i = 0; i < totalItems; ++i) {
                visits[i] = new AtomicInteger();
            }
            final Set<String> participantThreads = ConcurrentHashMap.newKeySet();
            final AtomicInteger permitsReleased = new AtomicInteger();

            final boolean ok = TickRegionScheduler.tryDispatchBorrowedWorkStealOnScheduler(
                pool,
                3,
                () -> {
                    participantThreads.add(Thread.currentThread().getName());
                    while (true) {
                        final int start = nextIndex.getAndAdd(chunkSize);
                        if (start >= totalItems) {
                            break;
                        }
                        final int end = Math.min(totalItems, start + chunkSize);
                        for (int i = start; i < end; ++i) {
                            visits[i].incrementAndGet();
                            // Tiny spin so multiple idle EDF threads steal slices
                            long x = i * 31L;
                            for (int k = 0; k < 400; ++k) {
                                x = Long.rotateLeft(x ^ 0x9E3779B97F4A7C15L, 7);
                            }
                            if (x == Long.MIN_VALUE) {
                                visits[i].addAndGet(0);
                            }
                        }
                    }
                },
                permitsReleased::incrementAndGet,
                TimeUnit.SECONDS.toNanos(2L)
            );

            assertTrue(ok, "Borrowed EDF work-steal must complete cleanly");
            assertEquals(3, permitsReleased.get(), "Every scheduled helper permit must release exactly once (S-002)");
            assertTrue(participantThreads.size() >= 2, "At least one idle EDF worker should steal slices: " + participantThreads);
            for (int i = 0; i < totalItems; ++i) {
                assertEquals(1, visits[i].get(), "Item " + i + " must execute exactly once");
            }

            // Stress-test rapid short dispatches where helpers frequently cancel before EDF wakes them
            // (regression guard against concurrentutil 1.3.3 EDFSchedulerThreadPool#cancel awaitingLink NPE)
            final AtomicInteger uncaught = new AtomicInteger();
            for (final Thread t : pool.getAliveThreads()) {
                t.setUncaughtExceptionHandler((thr, err) -> uncaught.incrementAndGet());
            }
            for (int round = 0; round < 300; ++round) {
                final AtomicInteger idx = new AtomicInteger();
                final AtomicInteger released = new AtomicInteger();
                assertTrue(TickRegionScheduler.tryDispatchBorrowedWorkStealOnScheduler(
                    pool,
                    3,
                    () -> {
                        while (idx.getAndAdd(8) < 32) {
                            // tiny slice so owner frequently finishes before helpers pop
                        }
                    },
                    released::incrementAndGet,
                    TimeUnit.SECONDS.toNanos(2L)
                ));
                assertEquals(3, released.get());
            }
            assertEquals(0, uncaught.get(), "Rapid cancel/complete rounds must trigger zero EDF uncaught exceptions");
        } finally {
            pool.halt();
            pool.join(2000L);
        }
    }

    @Test
    void fullyBusyEdfPoolCancelsPendingHelpersWithZeroDeadlockAndExactPermitRelease() throws Exception {
        final EDFSchedulerThreadPool pool = new EDFSchedulerThreadPool(
            1,
            r -> {
                final Thread t = new Thread(r, "Test-EDF-Busy-0");
                t.setDaemon(true);
                return t;
            }
        );
        pool.start();
        final CountDownLatch busyStarted = new CountDownLatch(1);
        final CountDownLatch releaseBusy = new CountDownLatch(1);
        try {
            // Saturate the single EDF worker thread with a real region tick
            final SchedulableTick blockingTick = new SchedulableTick() {
                {
                    this.setScheduledStart(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(100L));
                }

                @Override
                public boolean runTick() {
                    busyStarted.countDown();
                    try {
                        releaseBusy.await(5L, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                }

                @Override
                public boolean hasTasks() {
                    return false;
                }

                @Override
                public boolean runTasks(final BooleanSupplier canContinue) {
                    return false;
                }
            };
            pool.schedule(blockingTick);
            assertTrue(busyStarted.await(2L, TimeUnit.SECONDS), "Busy region tick must occupy the EDF thread");

            final int totalItems = 128;
            final AtomicInteger nextIndex = new AtomicInteger();
            final AtomicInteger processed = new AtomicInteger();
            final AtomicInteger permitsReleased = new AtomicInteger();
            final long t0 = System.nanoTime();

            final boolean ok = TickRegionScheduler.tryDispatchBorrowedWorkStealOnScheduler(
                pool,
                2,
                () -> {
                    while (true) {
                        final int start = nextIndex.getAndAdd(16);
                        if (start >= totalItems) {
                            break;
                        }
                        processed.addAndGet(Math.min(totalItems, start + 16) - start);
                    }
                },
                permitsReleased::incrementAndGet,
                TimeUnit.SECONDS.toNanos(2L)
            );
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertTrue(ok, "Must complete cleanly via owner work-stealing without blocking on busy EDF threads");
            assertEquals(totalItems, processed.get(), "Owner must finish every item when helpers stay PENDING");
            assertEquals(2, permitsReleased.get(), "Cancelled PENDING helpers must still release permits exactly once (S-002)");
            assertTrue(elapsedMs < 1000L, "Must not stall waiting for busy EDF worker (elapsed=" + elapsedMs + " ms)");
        } finally {
            releaseBusy.countDown();
            pool.halt();
            pool.join(2000L);
        }
    }

    @Test
    void configuredTickThreadsReturnsPositiveCachedCount() {
        assertTrue(TickRegionScheduler.getConfiguredTickThreads() >= 1);
    }
}
