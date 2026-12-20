package dev.leafcraft.goldleaf.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PaperCommandContinuationSpi;
import io.papermc.paper.spi.PaperCommandContinuationSpi.RegionKey;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 multi-region tests for {@link RegionSafeExecutionCoordinator}: sequential causal side-effect
 * ordering across 4 simulated regions, parallel fork-join barrier (Multiplayer Sleep pattern),
 * {@code MAX_CROSS_REGION_HOPS = 64} fail-closed overflow, {@code 250 ms} holdback timeout eviction,
 * {@code #minecraft:tick} root coalescing, bounded continuation drain, and async {@code /debug function}
 * trace flushing ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-011}, {@code REQ-GL-COMPAT-012}).
 */
final class RegionSafeExecutionCoordinatorTest {

    private final List<ExecutorService> executorsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (final ExecutorService exec : this.executorsToClose) {
            exec.shutdownNow();
        }
        this.executorsToClose.clear();
    }

    private Executor newRegionThread(final String name) {
        final ExecutorService svc = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
        this.executorsToClose.add(svc);
        return svc;
    }

    @Test
    void sequentialRegionChainPreservesCausalSideEffectVisibilityAcrossFourRegions() throws Exception {
        final RegionSafeExecutionCoordinator coordinator = new RegionSafeExecutionCoordinator();
        final List<RegionKey> regions = List.of(
            new RegionKey("world", 0, 0),
            new RegionKey("world", 10, 0),
            new RegionKey("world", 0, 10),
            new RegionKey("world", 10, 10)
        );
        final Map<RegionKey, Executor> regionExecutors = Map.of(
            regions.get(0), newRegionThread("region-0"),
            regions.get(1), newRegionThread("region-1"),
            regions.get(2), newRegionThread("region-2"),
            regions.get(3), newRegionThread("region-3")
        );
        final Executor originThread = newRegionThread("global-origin");

        final List<String> observedTrace = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger sharedScoreboardCounter = new AtomicInteger(0);
        final AtomicReference<String> resumeThreadName = new AtomicReference<>();

        final List<Map.Entry<RegionKey, List<String>>> batches = List.of(
            Map.entry(regions.get(0), List.of("alice", "bob")),
            Map.entry(regions.get(1), List.of("carol")),
            Map.entry(regions.get(2), List.of("dave", "erin")),
            Map.entry(regions.get(3), List.of("frank"))
        );

        final CompletableFuture<Integer> future = coordinator.runSequentialRegionChain(
            coordinator.nextChainId(),
            batches,
            regionExecutors::get,
            names -> {
                for (final String name : names) {
                    final int nextScore = sharedScoreboardCounter.incrementAndGet();
                    observedTrace.add(Thread.currentThread().getName() + ":" + name + "=" + nextScore);
                }
                return names.size();
            },
            originThread,
            total -> resumeThreadName.set(Thread.currentThread().getName() + ":" + total)
        );

        final int totalProcessed = future.get(5, TimeUnit.SECONDS);
        assertEquals(6, totalProcessed);
        assertEquals("global-origin:6", resumeThreadName.get());
        assertEquals(
            List.of(
                "region-0:alice=1",
                "region-0:bob=2",
                "region-1:carol=3",
                "region-2:dave=4",
                "region-2:erin=5",
                "region-3:frank=6"
            ),
            observedTrace,
            "Sequential cross-region execution must preserve exact side-effect order on owning threads"
        );
    }

    @Test
    void parallelForkJoinAggregatesMultiplayerSleepCountsAcrossIndependentRegions() throws Exception {
        final RegionSafeExecutionCoordinator coordinator = new RegionSafeExecutionCoordinator();
        final RegionKey rA = new RegionKey("world", -5, -5);
        final RegionKey rB = new RegionKey("world", 5, 5);
        final RegionKey rC = new RegionKey("world", 20, -10);
        final Map<RegionKey, Executor> execs = Map.of(
            rA, newRegionThread("sleep-A"),
            rB, newRegionThread("sleep-B"),
            rC, newRegionThread("sleep-C")
        );
        final Executor globalExec = newRegionThread("global-sleep");
        final AtomicReference<String> joinedOn = new AtomicReference<>();

        final List<Map.Entry<RegionKey, List<Boolean>>> sleepingPerRegion = List.of(
            Map.entry(rA, List.of(true, false, true)),
            Map.entry(rB, List.of(true)),
            Map.entry(rC, List.of(false, true, true))
        );

        final CompletableFuture<Integer> future = coordinator.runParallelRegionForkJoin(
            coordinator.nextChainId(),
            sleepingPerRegion,
            execs::get,
            flags -> (int) flags.stream().filter(Boolean::booleanValue).count(),
            globalExec,
            total -> joinedOn.set(Thread.currentThread().getName() + ":" + total)
        );

        assertEquals(5, future.get(5, TimeUnit.SECONDS));
        assertEquals("global-sleep:5", joinedOn.get());
    }

    @Test
    void crossRegionHopCapFailsClosedAtMaxCrossRegionHops() {
        final RegionSafeExecutionCoordinator coordinator = new RegionSafeExecutionCoordinator();
        final long chainId = coordinator.nextChainId();
        for (int i = 1; i <= PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS; i++) {
            assertTrue(coordinator.recordCrossRegionHop(chainId, i));
        }
        assertFalse(
            coordinator.recordCrossRegionHop(chainId, PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS + 1),
            "Hop 65 must fail closed"
        );
        assertEquals(1L, coordinator.hopOverflowCount());

        // Sequential chain with 65 region hops must complete exceptionally
        final List<Map.Entry<RegionKey, List<Integer>>> excessive = new ArrayList<>();
        for (int i = 0; i <= PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS; i++) {
            excessive.add(Map.entry(new RegionKey("world", i, 0), List.of(i)));
        }
        final CompletableFuture<Integer> failed = coordinator.runSequentialRegionChain(
            coordinator.nextChainId(),
            excessive,
            key -> Runnable::run,
            List::size,
            Runnable::run,
            null
        );
        assertTrue(failed.isCompletedExceptionally());
        final CompletionException ex = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class, failed::join);
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    @Test
    void tickFunctionRootCoalescingPreventsOverlappingMultiTickRuns() {
        final RegionSafeExecutionCoordinator coordinator = new RegionSafeExecutionCoordinator();
        assertTrue(coordinator.tryAcquireTickFunctionRoot("vt:multiplayer_sleep/tick"));
        assertFalse(coordinator.tryAcquireTickFunctionRoot("vt:multiplayer_sleep/tick"));
        assertEquals(1L, coordinator.coalescedTickRootCount());

        // Different root function still runs concurrently
        assertTrue(coordinator.tryAcquireTickFunctionRoot("vt:coordinates_hud/tick"));

        coordinator.releaseTickFunctionRoot("vt:multiplayer_sleep/tick");
        assertTrue(coordinator.tryAcquireTickFunctionRoot("vt:multiplayer_sleep/tick"));
    }

    @Test
    void causalHoldbackTimeoutEvictsOrphanedContinuationsFailClosed() {
        final AtomicLong fakeClockMs = new AtomicLong(10_000L);
        final RegionSafeExecutionCoordinator coordinator =
            new RegionSafeExecutionCoordinator(fakeClockMs::get, PaperCommandContinuationSpi.CONTINUATION_HOLDBACK_MS);
        final long chainId = coordinator.nextChainId();
        final AtomicInteger failedClosed = new AtomicInteger(0);
        final AtomicInteger ran = new AtomicInteger(0);

        // Enqueue seq=2 waiting on missing predecessor seq=1
        coordinator.enqueueCausalContinuation(
            chainId,
            2L,
            1L,
            "world:1,1",
            ran::incrementAndGet,
            failedClosed::incrementAndGet
        );

        assertEquals(0, coordinator.drainContinuations(PaperCommandContinuationSpi.CONTINUATION_DRAIN_BUDGET_NANOS));
        assertEquals(0, ran.get());

        // Advance past 250 ms holdback ceiling
        fakeClockMs.addAndGet(PaperCommandContinuationSpi.CONTINUATION_HOLDBACK_MS + 1L);
        assertEquals(1, coordinator.sweepExpiredContinuations());
        assertEquals(1, failedClosed.get());
        assertEquals(0, ran.get());
    }

    @Test
    void debugTraceFlushesOffTickToFileWithoutBlockingCaller(@TempDir final Path tempDir) throws Exception {
        final RegionSafeExecutionCoordinator coordinator = new RegionSafeExecutionCoordinator();
        try {
            final Path out = tempDir.resolve("debug/trace-test.txt");
            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<Throwable> error = new AtomicReference<>();
            final AtomicReference<String> writerThread = new AtomicReference<>();

            coordinator.flushDebugTraceAsync(
                out,
                List.of("[C] function vt:tick", "   [C] scoreboard players get @s sleep"),
                () -> {
                    writerThread.set(Thread.currentThread().getName());
                    done.countDown();
                },
                t -> {
                    error.set(t);
                    done.countDown();
                }
            );

            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(null, error.get());
            assertEquals("goldleaf-cmd-trace-io", writerThread.get());
            final List<String> written = Files.readAllLines(out, StandardCharsets.UTF_8);
            assertEquals(List.of("[C] function vt:tick", "   [C] scoreboard players get @s sleep"), written);
        } finally {
            coordinator.shutdown();
        }
    }
}
