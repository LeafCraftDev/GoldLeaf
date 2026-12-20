package dev.leafcraft.goldleaf.nativeaccel;

import io.papermc.paper.threadedregions.spi.TickThreadQuiescentSpi;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1A concurrency, liveness, re-entrancy, and zero-UAF verification for {@link QsbrReclaimer}
 * ({@code goldleaf-ADR-045}, {@code S-002}, {@code S-004}).
 */
class QsbrReclaimerTest {

    @AfterEach
    void drainAfterEach() {
        while (QsbrReclaimer.isCurrentThreadOnline()) {
            QsbrReclaimer.exitToQuiescent();
        }
        QsbrReclaimer.drainQuiescentForTests();
    }

    @Test
    void testReEntrantOnlineAndQuiescentDepthTracking() {
        assertFalse(QsbrReclaimer.isCurrentThreadOnline());
        QsbrReclaimer.enterOnline();
        assertTrue(QsbrReclaimer.isCurrentThreadOnline());
        QsbrReclaimer.enterOnline();
        assertTrue(QsbrReclaimer.isCurrentThreadOnline());

        final boolean adHoc = QsbrReclaimer.enterAdHocRead();
        assertFalse(adHoc, "already-online thread must take zero-fence ad-hoc fast path");
        QsbrReclaimer.exitAdHocRead(adHoc);
        assertTrue(QsbrReclaimer.isCurrentThreadOnline());

        QsbrReclaimer.exitToQuiescent();
        assertTrue(QsbrReclaimer.isCurrentThreadOnline(), "depth 2 -> 1 must remain online");
        QsbrReclaimer.exitToQuiescent();
        assertFalse(QsbrReclaimer.isCurrentThreadOnline(), "depth 1 -> 0 must go offline");
    }

    @Test
    void testAsyncLeasePinProtectsBlockAndCapsSafeEpoch() {
        QsbrReclaimer.drainQuiescentForTests();
        final NativeOffHeapAllocator.SegmentPool pool = new NativeOffHeapAllocator.SegmentPool(64L, 1024L, 8, 8192L, 64L);
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();

        final NativeOffHeapAllocator.NativeBlock block = pool.acquire(64L);
        block.segment().set(ValueLayout.JAVA_LONG_UNALIGNED, 0L, 0xCAFE_BABE_1234_5678L);

        final QsbrReclaimer.EpochPinCounter lease = QsbrReclaimer.pinAsyncLease();
        final long leaseEpoch = lease.epoch();
        QsbrReclaimer.retire(block, pool);

        // Even after advancing the epoch, the active lease must keep safeEpoch <= leaseEpoch
        // and block reclamation until releaseAsyncLease(lease).
        QsbrReclaimer.tryAdvanceEpoch();
        assertTrue(
            QsbrReclaimer.cachedSafeEpoch() <= leaseEpoch,
            "safeEpoch must remain <= active lease epoch (safe=" + QsbrReclaimer.cachedSafeEpoch() + ", lease=" + leaseEpoch + ")"
        );
        assertEquals(0, QsbrReclaimer.drainRetired(64));
        assertFalse(block.isFreed());
        assertEquals(0L, pool.pooledBytes(), "pinned block must not return to SegmentPool while async lease is active");

        QsbrReclaimer.releaseAsyncLease(lease);
        QsbrReclaimer.drainQuiescentForTests();
        assertTrue(
            leaseEpoch < QsbrReclaimer.cachedSafeEpoch(),
            "after lease release + advance, leaseEpoch must be strictly < cachedSafeEpoch"
        );
        assertEquals(64L, pool.pooledBytes(), "block must recycle into SegmentPool after async lease releases");

        pool.drainAll();
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "all off-heap bytes must return to baseline");
    }

    @Test
    void testOnlineReaderPreventsReclamationUntilQuiescentAndDeadThreadsDoNotStall() throws Exception {
        QsbrReclaimer.drainQuiescentForTests();
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();

        final CountDownLatch readerOnline = new CountDownLatch(1);
        final CountDownLatch allowExit = new CountDownLatch(1);
        final NativeOffHeapAllocator.NativeBlock block1 = NativeOffHeapAllocator.allocateZeroed(64L, 64L, false);

        final Thread onlineReader = new Thread(() -> {
            QsbrReclaimer.enterOnline();
            readerOnline.countDown();
            try {
                allowExit.await(5L, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                QsbrReclaimer.exitToQuiescent();
            }
        }, "qsbr-online-reader");
        onlineReader.start();
        assertTrue(readerOnline.await(5L, TimeUnit.SECONDS));

        QsbrReclaimer.retire(block1, null);
        QsbrReclaimer.tryAdvanceEpoch();
        QsbrReclaimer.drainRetired(64);
        assertFalse(block1.isFreed(), "online reader must prevent premature free");

        allowExit.countDown();
        onlineReader.join(5_000L);

        // Also spawn an ephemeral thread that retires a block and exits without exiting quiescent cleanly
        final NativeOffHeapAllocator.NativeBlock block2 = NativeOffHeapAllocator.allocateZeroed(64L, 64L, false);
        final Thread ephemeral = new Thread(() -> {
            QsbrReclaimer.enterOnline();
            QsbrReclaimer.retire(block2, null);
            // Intentionally exit without exitToQuiescent() to verify dead-thread pruning + queue migration
        }, "qsbr-ephemeral-exit");
        ephemeral.start();
        ephemeral.join(5_000L);

        QsbrReclaimer.drainQuiescentForTests();
        assertTrue(block1.isFreed(), "block1 must free after reader exits");
        assertTrue(block2.isFreed(), "block2 retired by exited thread must migrate and free");
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes());
    }

    @Test
    void testConcurrentWriterSwapMultiReadersAndAsyncLeasesZeroUaf() throws Exception {
        QsbrReclaimer.drainQuiescentForTests();
        final NativeOffHeapAllocator.SegmentPool pool = new NativeOffHeapAllocator.SegmentPool(64L, 256L, 64, 65536L, 64L);
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();

        record PublishedBlock(NativeOffHeapAllocator.NativeBlock block, long magic) {
        }

        final NativeOffHeapAllocator.NativeBlock init = pool.acquire(64L);
        init.segment().set(ValueLayout.JAVA_LONG_UNALIGNED, 0L, 1L);
        final AtomicReference<PublishedBlock> shared = new AtomicReference<>(new PublishedBlock(init, 1L));
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong readerChecks = new AtomicLong();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        final int readerThreads = 4;
        final ExecutorService exec = Executors.newFixedThreadPool(readerThreads + 2);
        try {
            final List<Future<?>> futures = new ArrayList<>();

            // Synchronous QSBR readers (alternating registered online frames and ad-hoc reads)
            for (int r = 0; r < readerThreads; r++) {
                final boolean useAdHoc = (r & 1) == 1;
                futures.add(exec.submit(() -> {
                    while (running.get() && failure.get() == null) {
                        final boolean entered = useAdHoc ? QsbrReclaimer.enterAdHocRead() : true;
                        if (!useAdHoc) {
                            QsbrReclaimer.enterOnline();
                        }
                        try {
                            final PublishedBlock pb = shared.get();
                            assertFalse(pb.block().isFreed(), "UAF: reader observed freed NativeBlock");
                            final long observed = pb.block().segment().get(ValueLayout.JAVA_LONG_UNALIGNED, 0L);
                            assertEquals(pb.magic(), observed, "ABA/UAF: block recycled while reader active");
                            readerChecks.incrementAndGet();
                        } catch (final Throwable t) {
                            failure.compareAndSet(null, t);
                        } finally {
                            if (useAdHoc) {
                                QsbrReclaimer.exitAdHocRead(entered);
                            } else {
                                QsbrReclaimer.exitToQuiescent();
                            }
                        }
                    }
                }));
            }

            // Cross-thread async lease consumer
            futures.add(exec.submit(() -> {
                while (running.get() && failure.get() == null) {
                    final QsbrReclaimer.EpochPinCounter pin = QsbrReclaimer.pinAsyncLease();
                    try {
                        final PublishedBlock pb = shared.get();
                        Thread.yield();
                        assertFalse(pb.block().isFreed(), "UAF: async lease observed freed NativeBlock");
                        final long observed = pb.block().segment().get(ValueLayout.JAVA_LONG_UNALIGNED, 0L);
                        assertEquals(pb.magic(), observed, "ABA/UAF: block recycled while async lease active");
                    } catch (final Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        QsbrReclaimer.releaseAsyncLease(pin);
                    }
                }
            }));

            // Single writer swapping blocks and exercising TickThreadQuiescentSpi exit-before-reclaim
            final TickThreadQuiescentSpi.Provider provider = QsbrReclaimer.tickThreadProvider();
            for (long step = 2L; step <= 2_500L && failure.get() == null; step++) {
                provider.enterOnline();
                try {
                    final NativeOffHeapAllocator.NativeBlock fresh = pool.acquire(64L);
                    fresh.segment().set(ValueLayout.JAVA_LONG_UNALIGNED, 0L, step);
                    final PublishedBlock prev = shared.getAndSet(new PublishedBlock(fresh, step));
                    QsbrReclaimer.retire(prev.block(), pool);
                } finally {
                    provider.exitToQuiescentAndReclaim();
                }
            }

            running.set(false);
            for (final Future<?> f : futures) {
                f.get(10L, TimeUnit.SECONDS);
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent QSBR verification failed", failure.get());
            }
            assertNotEquals(0L, readerChecks.get());

            final PublishedBlock last = shared.getAndSet(null);
            if (last != null) {
                QsbrReclaimer.retire(last.block(), pool);
            }
            QsbrReclaimer.drainQuiescentForTests();
            pool.drainAll();
            final long liveAfter = NativeOffHeapAllocator.liveAllocatedBytes();
            assertEquals(0L, pool.pooledBytes(), "pool must be empty after drainAll");
            assertTrue(
                liveAfter <= liveBefore,
                "zero off-heap bytes leaked (before=" + liveBefore + ", after=" + liveAfter + ")"
            );
        } finally {
            running.set(false);
            exec.shutdownNow();
            exec.awaitTermination(5L, TimeUnit.SECONDS);
        }
    }

    @Test
    void testHighVolumeBackgroundRetirementsStayBoundedWithoutTickThreadAndHonorAsyncLease() throws Exception {
        QsbrReclaimer.drainQuiescentForTests();
        final NativeOffHeapAllocator.SegmentPool pool =
            new NativeOffHeapAllocator.SegmentPool(64L, 1024L, 256, 256L * 1024L, 64L);
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();
        final long allocsBefore = NativeOffHeapAllocator.totalAllocations();

        final int workerCount = 4;
        final int retirementsPerWorker = 4_000;
        final ExecutorService workers = Executors.newFixedThreadPool(workerCount);
        final AtomicLong peakLiveDelta = new AtomicLong();
        try {
            final List<Future<?>> futures = new ArrayList<>(workerCount);
            for (int w = 0; w < workerCount; w++) {
                futures.add(workers.submit(() -> {
                    for (int i = 0; i < retirementsPerWorker; i++) {
                        final NativeOffHeapAllocator.NativeBlock blk = pool.acquire(256L);
                        QsbrReclaimer.retire(blk, pool);
                        if ((i & 255) == 0) {
                            // Brief yield to cross the 1 ms opportunistic epoch-advance interval
                            try {
                                Thread.sleep(1L);
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            final long delta = NativeOffHeapAllocator.liveAllocatedBytes() - liveBefore;
                            peakLiveDelta.accumulateAndGet(delta, Math::max);
                        }
                    }
                }));
            }
            for (final Future<?> f : futures) {
                f.get(15L, TimeUnit.SECONDS);
            }

            // Without a single TickThread tick, off-tick opportunistic draining must keep pending
            // retirements far below the 16,000 total retired blocks and recycle into SegmentPool.
            final long pendingAfterBurst = QsbrReclaimer.pendingRetiredCount();
            final long totalBurstAcquires = (long) workerCount * retirementsPerWorker;
            final long freshAllocs = NativeOffHeapAllocator.totalAllocations() - allocsBefore;
            assertTrue(
                pendingAfterBurst < 4_096L,
                "Background worker bursts must self-drain without TickThread ticks (pending=" + pendingAfterBurst + ")"
            );
            assertTrue(
                freshAllocs < totalBurstAcquires / 2L,
                "Opportunistic off-tick drain must recycle blocks through SegmentPool "
                    + "(freshAllocs=" + freshAllocs + ", totalAcquires=" + totalBurstAcquires
                    + ", pooledBytes=" + pool.pooledBytes() + ")"
            );

            // Verify an active async lease STILL blocks premature free even when pending >= high-water mark (S-002).
            final QsbrReclaimer.EpochPinCounter lease = QsbrReclaimer.pinAsyncLease();
            final NativeOffHeapAllocator.NativeBlock guarded = NativeOffHeapAllocator.allocateZeroed(64L, 64L, false);
            try {
                QsbrReclaimer.retire(guarded, null);
                for (int i = 0; i < 600; i++) {
                    QsbrReclaimer.retire(pool.acquire(64L), pool);
                }
                assertFalse(guarded.isFreed(), "Opportunistic drain must never reclaim a block protected by an active async lease");
            } finally {
                QsbrReclaimer.releaseAsyncLease(lease);
            }

            QsbrReclaimer.drainQuiescentForTests();
            assertTrue(guarded.isFreed(), "Guarded block must free once async lease releases");
            pool.drainAll();
            final long liveAfter = NativeOffHeapAllocator.liveAllocatedBytes();
            assertEquals(0L, pool.pooledBytes(), "pool must be empty after drainAll");
            assertTrue(
                liveAfter <= liveBefore,
                "All off-heap bytes must return to or below baseline (before=" + liveBefore + ", after=" + liveAfter + ")"
            );
        } finally {
            workers.shutdownNow();
            workers.awaitTermination(5L, TimeUnit.SECONDS);
        }
    }

    @Test
    void testIdleBucketFirstLeaseDoesNotTriggerFalsePositiveStalledWatchdog() throws Exception {
        QsbrReclaimer.drainQuiescentForTests();

        // Simulate a server sitting idle for 10s before first player login (currentBucket allocated 10s ago with 0 leases)
        final java.lang.reflect.Field currentBucketField = QsbrReclaimer.class.getDeclaredField("currentBucket");
        currentBucketField.setAccessible(true);
        final QsbrReclaimer.EpochPinCounter idleBucket = (QsbrReclaimer.EpochPinCounter) currentBucketField.get(null);
        final java.lang.reflect.Field createdNanosField = QsbrReclaimer.EpochPinCounter.class.getDeclaredField("createdNanos");
        createdNanosField.setAccessible(true);
        createdNanosField.setLong(idleBucket, System.nanoTime() - TimeUnit.SECONDS.toNanos(10L));

        // Reset watchdog rate limit so a false-positive warning is guaranteed to fire if the bug exists
        final java.lang.reflect.Field lastWarnField = QsbrReclaimer.class.getDeclaredField("LAST_WATCHDOG_WARN_NANOS");
        lastWarnField.setAccessible(true);
        ((AtomicLong) lastWarnField.get(null)).set(0L);

        final long warningsBefore = QsbrReclaimer.stalledLeaseWarningCount();
        final QsbrReclaimer.EpochPinCounter freshLease = QsbrReclaimer.pinAsyncLease();
        try {
            assertEquals(idleBucket, freshLease, "First lease after idle period pins the current idle bucket");
            QsbrReclaimer.tryAdvanceEpoch();
            assertEquals(
                warningsBefore,
                QsbrReclaimer.stalledLeaseWarningCount(),
                "Brand-new lease on an idle bucket must NOT trigger stalled async lease watchdog (GLF-3)"
            );

            // Positive verification: once a pinned lease genuinely stalls past 5s, the watchdog MUST still fire (S-004).
            final java.lang.reflect.Field firstPinField = QsbrReclaimer.EpochPinCounter.class.getDeclaredField("firstPinNanos");
            firstPinField.setAccessible(true);
            firstPinField.setLong(freshLease, System.nanoTime() - TimeUnit.SECONDS.toNanos(6L));
            ((AtomicLong) lastWarnField.get(null)).set(0L);
            QsbrReclaimer.tryAdvanceEpoch();
            assertEquals(
                warningsBefore + 1L,
                QsbrReclaimer.stalledLeaseWarningCount(),
                "Genuinely stalled async lease (>5s since pin) MUST trigger stalled-lease watchdog"
            );
        } finally {
            QsbrReclaimer.releaseAsyncLease(freshLease);
        }
        QsbrReclaimer.drainQuiescentForTests();
    }
}
