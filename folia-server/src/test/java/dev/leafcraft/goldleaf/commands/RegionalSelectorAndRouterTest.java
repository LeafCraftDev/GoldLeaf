package dev.leafcraft.goldleaf.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.commands.CrossRegionCommandRouter.SpreadProbeSession;
import dev.leafcraft.goldleaf.commands.RegionalSelectorCoordinator.MatchedEntityHandle;
import dev.leafcraft.goldleaf.commands.RegionalSelectorCoordinator.RegionProbeTask;
import dev.leafcraft.goldleaf.commands.RegionalSelectorCoordinator.SelectorOrder;
import io.papermc.paper.spi.PaperCommandContinuationSpi;
import io.papermc.paper.spi.PaperCommandContinuationSpi.RegionKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link RegionalSelectorCoordinator} and {@link CrossRegionCommandRouter}:
 * deterministic multi-region selector ordering, consecutive-run region grouping, 2-phase
 * Read-Then-Write cross-region routing, 3-stage {@code /clone} {@code NORMAL}/{@code MOVE}
 * pipelines, and bounded {@code /spreadplayers} probe concurrency/cap enforcement
 * ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-009}, {@code REQ-GL-COMPAT-011}).
 */
final class RegionalSelectorAndRouterTest {

    private final List<ExecutorService> pools = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (final ExecutorService p : this.pools) {
            p.shutdownNow();
        }
        this.pools.clear();
    }

    private Executor newThread(final String name) {
        final ExecutorService svc = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
        this.pools.add(svc);
        return svc;
    }

    @Test
    void multiRegionSelectorProducesDeterministicOrderAndConsecutiveRuns() throws Exception {
        final RegionKey r1 = new RegionKey("world", 0, 0);
        final RegionKey r2 = new RegionKey("world", 10, 0);
        final MatchedEntityHandle<String> nearR2 = new MatchedEntityHandle<>(
            new UUID(0, 1), 10, r2, 5.0, 64.0, 0.0, "near-r2"
        );
        final MatchedEntityHandle<String> midR1 = new MatchedEntityHandle<>(
            new UUID(0, 2), 11, r1, 10.0, 64.0, 0.0, "mid-r1"
        );
        final MatchedEntityHandle<String> farR2 = new MatchedEntityHandle<>(
            new UUID(0, 3), 12, r2, 30.0, 64.0, 0.0, "far-r2"
        );
        final MatchedEntityHandle<String> fartherR2 = new MatchedEntityHandle<>(
            new UUID(0, 4), 13, r2, 40.0, 64.0, 0.0, "farther-r2"
        );

        final List<RegionProbeTask<String>> probes = List.of(
            new RegionProbeTask<>(r1, newThread("probe-r1"), () -> List.of(midR1)),
            new RegionProbeTask<>(r2, newThread("probe-r2"), () -> List.of(fartherR2, nearR2, farR2))
        );

        final List<MatchedEntityHandle<String>> nearest = RegionalSelectorCoordinator
            .probeRegionsAsync(probes, SelectorOrder.NEAREST, 0.0, 64.0, 0.0, 10)
            .get(5, TimeUnit.SECONDS);

        assertEquals(
            List.of("near-r2", "mid-r1", "far-r2", "farther-r2"),
            nearest.stream().map(MatchedEntityHandle::handle).toList()
        );

        // Consecutive runs preserve strict NEAREST order while coalescing adjacent same-region hits
        final List<Map.Entry<RegionKey, List<MatchedEntityHandle<String>>>> runs =
            RegionalSelectorCoordinator.groupConsecutiveRuns(nearest, MatchedEntityHandle::regionKey);
        assertEquals(3, runs.size());
        assertEquals(r2, runs.get(0).getKey());
        assertEquals(1, runs.get(0).getValue().size());
        assertEquals(r1, runs.get(1).getKey());
        assertEquals(1, runs.get(1).getValue().size());
        assertEquals(r2, runs.get(2).getKey());
        assertEquals(2, runs.get(2).getValue().size());

        // ARBITRARY + groupByRegion caps hops to R (2)
        final List<MatchedEntityHandle<String>> arbitrary = RegionalSelectorCoordinator
            .probeRegionsAsync(probes, SelectorOrder.ARBITRARY, 0.0, 64.0, 0.0, 10)
            .get(5, TimeUnit.SECONDS);
        final List<Map.Entry<RegionKey, List<MatchedEntityHandle<String>>>> byRegion =
            RegionalSelectorCoordinator.groupByRegion(arbitrary, MatchedEntityHandle::regionKey);
        assertEquals(2, byRegion.size());
        assertEquals(r1, byRegion.get(0).getKey());
        assertEquals(r2, byRegion.get(1).getKey());

        // FURTHEST + maxResults limit
        final List<MatchedEntityHandle<String>> furthestTop2 = RegionalSelectorCoordinator
            .probeRegionsAsync(probes, SelectorOrder.FURTHEST, 0.0, 64.0, 0.0, 2)
            .get(5, TimeUnit.SECONDS);
        assertEquals(List.of("farther-r2", "far-r2"), furthestTop2.stream().map(MatchedEntityHandle::handle).toList());
    }

    @Test
    void readThenWriteExecutesStrictlyOnSourceThenTargetRegionThread() throws Exception {
        final Executor srcExec = newThread("src-region");
        final Executor dstExec = newThread("dst-region");

        final String outcome = CrossRegionCommandRouter.executeReadThenWrite(
            srcExec,
            () -> "snapshot@" + Thread.currentThread().getName(),
            dstExec,
            snap -> snap + "->applied@" + Thread.currentThread().getName()
        ).get(5, TimeUnit.SECONDS);

        assertEquals("snapshot@src-region->applied@dst-region", outcome);
    }

    @Test
    void cloneMovePipelineExecutesSnapshotThenClearThenApplyAcrossRegions() throws Exception {
        final RegionKey srcA = new RegionKey("world", 0, 0);
        final RegionKey srcB = new RegionKey("world", 1, 0);
        final RegionKey dstC = new RegionKey("world_nether", 5, 5);
        final List<String> stages = java.util.Collections.synchronizedList(new ArrayList<>());

        final int copied = CrossRegionCommandRouter.executeClonePipeline(
            Map.of(srcA, newThread("clone-srcA"), srcB, newThread("clone-srcB")),
            key -> {
                stages.add("snap:" + key.sectionX());
                return 16;
            },
            true,
            key -> {
                stages.add("clear:" + key.sectionX());
                return null;
            },
            Map.of(dstC, newThread("clone-dstC")),
            snaps -> {
                final int sum = snaps.values().stream().mapToInt(Integer::intValue).sum();
                return Map.of(dstC, sum);
            },
            key -> count -> {
                stages.add("apply:" + key.worldName() + ":" + count);
                return count;
            }
        ).get(5, TimeUnit.SECONDS);

        assertEquals(32, copied);
        assertEquals(5, stages.size());
        assertTrue(stages.get(0).startsWith("snap:") && stages.get(1).startsWith("snap:"));
        assertTrue(stages.get(2).startsWith("clear:") && stages.get(3).startsWith("clear:"));
        assertEquals("apply:world_nether:32", stages.get(4));
    }

    @Test
    void spreadProbeSessionEnforcesMaxConcurrencyAndTotalProbeCap() throws Exception {
        final ExecutorService workerPool = Executors.newFixedThreadPool(8);
        this.pools.add(workerPool);

        final SpreadProbeSession<Integer, Integer> bounded =
            new SpreadProbeSession<>(PaperCommandContinuationSpi.MAX_CONCURRENT_SPREAD_PROBES, PaperCommandContinuationSpi.MAX_SPREAD_PROBES);
        final List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            candidates.add(i);
        }

        final AtomicInteger retries = new AtomicInteger(0);
        final List<Integer> settled = bounded.probeAllAsync(
            candidates,
            c -> CompletableFuture.supplyAsync(() -> c, workerPool),
            c -> c >= 5, // First 5 candidates are unsafe and trigger retries
            () -> 100 + retries.incrementAndGet()
        ).get(5, TimeUnit.SECONDS);

        assertEquals(40, settled.size());
        assertTrue(bounded.peakConcurrentProbes() <= PaperCommandContinuationSpi.MAX_CONCURRENT_SPREAD_PROBES);
        assertEquals(45, bounded.totalProbesIssued());

        // Failing closed when total probe cap is exceeded
        final SpreadProbeSession<Integer, Integer> tight = new SpreadProbeSession<>(2, 5);
        final CompletableFuture<List<Integer>> exhausted = tight.probeAllAsync(
            List.of(1, 2, 3),
            CompletableFuture::completedFuture,
            c -> false,
            () -> 0
        );
        assertTrue(exhausted.isCompletedExceptionally());
        final CompletionException ex = assertThrows(CompletionException.class, exhausted::join);
        assertTrue(ex.getCause() instanceof IllegalStateException);
    }
}
