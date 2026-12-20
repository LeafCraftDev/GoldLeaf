package dev.leafcraft.goldleaf.commands;

import dev.leafcraft.goldleaf.compat.CausalTicket;
import dev.leafcraft.goldleaf.compat.CausalTicketOrderingQueue;
import io.papermc.paper.spi.PaperCommandContinuationSpi;
import io.papermc.paper.spi.PaperCommandContinuationSpi.RegionKey;
import io.papermc.paper.spi.PaperCommandContinuationSpi.TickRateSnapshot;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lock-free Layer 2 command continuation coordinator implementing
 * {@link PaperCommandContinuationSpi.Provider} ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-011},
 * {@code REQ-GL-COMPAT-012}, {@code COMPAT-06}, {@code S-002}, {@code S-004}, {@code S-005},
 * {@code F-001..F-003}).
 *
 * <p>Coordinates cross-region function continuations, sequential causal chains, parallel fork-join
 * fan-outs, per-root {@code #minecraft:tick} in-flight coalescing, bounded per-tick drains,
 * multi-region {@code /tick} snapshots, and off-tick {@code /debug function} trace flushing.</p>
 *
 * @governedBy goldleaf-ADR-060, goldleaf-ADR-044, goldleaf-ADR-002
 * @trace REQ-GL-COMPAT-009, REQ-GL-COMPAT-010, REQ-GL-COMPAT-011, REQ-GL-COMPAT-012
 */
public final class RegionSafeExecutionCoordinator implements PaperCommandContinuationSpi.Provider {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionSafeExecutionCoordinator.class);
    private static final int LOCAL_NODE_ID = 0;

    private static final RegionSafeExecutionCoordinator GLOBAL = new RegionSafeExecutionCoordinator();

    private final AtomicLong chainIdGenerator = new AtomicLong(0L);
    private final AtomicLong lamportClock = new AtomicLong(0L);
    private final CausalTicketOrderingQueue<Runnable> causalQueue;
    private final ConcurrentHashMap<Long, AtomicInteger> chainHops = new ConcurrentHashMap<>();
    private final Set<String> inFlightTickRoots = ConcurrentHashMap.newKeySet();
    private final RegionSafeTickRateController tickRateController = new RegionSafeTickRateController();
    private final LongAdder hopOverflowCount = new LongAdder();
    private final LongAdder coalescedTickRootCount = new LongAdder();
    private final LongAdder drainedContinuationCount = new LongAdder();
    private final LongAdder failClosedCount = new LongAdder();
    private final AtomicReferenceExecutor traceIoExecutor = new AtomicReferenceExecutor();

    private static final class AtomicReferenceExecutor {
        private volatile @Nullable ExecutorService service;

        synchronized ExecutorService getOrCreate() {
            ExecutorService current = this.service;
            if (current == null || current.isShutdown()) {
                current = Executors.newSingleThreadExecutor(r -> {
                    final Thread t = new Thread(r, "goldleaf-cmd-trace-io");
                    t.setDaemon(true);
                    return t;
                });
                this.service = current;
            }
            return current;
        }

        synchronized void shutdown() {
            final ExecutorService current = this.service;
            if (current != null) {
                current.shutdownNow();
                this.service = null;
            }
        }
    }

    public RegionSafeExecutionCoordinator() {
        this(System::currentTimeMillis, PaperCommandContinuationSpi.CONTINUATION_HOLDBACK_MS);
    }

    public RegionSafeExecutionCoordinator(final LongSupplier clockMs, final long holdbackTimeoutMs) {
        this.causalQueue = new CausalTicketOrderingQueue<>(clockMs, holdbackTimeoutMs);
    }

    public static RegionSafeExecutionCoordinator global() {
        return GLOBAL;
    }

    public RegionSafeTickRateController tickRateController() {
        return this.tickRateController;
    }

    @Override
    public long nextChainId() {
        return this.chainIdGenerator.incrementAndGet();
    }

    @Override
    public boolean tryAcquireTickFunctionRoot(final String functionId) {
        Objects.requireNonNull(functionId, "functionId");
        final boolean acquired = this.inFlightTickRoots.add(functionId);
        if (!acquired) {
            this.coalescedTickRootCount.increment();
        }
        return acquired;
    }

    @Override
    public void releaseTickFunctionRoot(final String functionId) {
        if (functionId != null) {
            this.inFlightTickRoots.remove(functionId);
        }
    }

    @Override
    public boolean recordCrossRegionHop(final long chainId, final int hopNumber) {
        final AtomicInteger counter = this.chainHops.computeIfAbsent(chainId, ignored -> new AtomicInteger(0));
        final int observed = Math.max(hopNumber, counter.incrementAndGet());
        if (observed > PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS) {
            this.hopOverflowCount.increment();
            LOGGER.warn(
                "Cross-region command continuation chain {} exceeded MAX_CROSS_REGION_HOPS ({}); failing closed (S-004).",
                chainId,
                PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS
            );
            return false;
        }
        return true;
    }

    @Override
    public void clearChainHopCounter(final long chainId) {
        this.chainHops.remove(chainId);
    }

    @Override
    public void enqueueCausalContinuation(
        final long chainId,
        final long chainSeq,
        final long causalParentSeq,
        final String affinityKey,
        final Runnable resumeAction,
        final @Nullable Runnable onFailClosed
    ) {
        Objects.requireNonNull(affinityKey, "affinityKey");
        Objects.requireNonNull(resumeAction, "resumeAction");
        final CausalTicket ticket = new CausalTicket(
            chainId,
            chainSeq,
            causalParentSeq,
            this.lamportClock.incrementAndGet(),
            LOCAL_NODE_ID,
            affinityKey
        );
        this.causalQueue.enqueue(ticket, resumeAction, reason -> {
            this.failClosedCount.increment();
            if (onFailClosed != null) {
                onFailClosed.run();
            }
        });
    }

    @Override
    public void markCausalContinuationCompleted(final long chainId, final long chainSeq) {
        this.causalQueue.markCompleted(chainId, chainSeq);
    }

    @Override
    public void failCausalChain(final long chainId) {
        this.causalQueue.failChain(chainId, CausalTicketOrderingQueue.FailReason.PREDECESSOR_FAILED);
        this.chainHops.remove(chainId);
    }

    @Override
    public int drainContinuations(final long budgetNanos) {
        final long effectiveBudget = budgetNanos > 0L
            ? budgetNanos
            : PaperCommandContinuationSpi.CONTINUATION_DRAIN_BUDGET_NANOS;
        final long deadline = System.nanoTime() + effectiveBudget;
        int drained = 0;
        while (System.nanoTime() < deadline) {
            final List<CausalTicketOrderingQueue.QueuedItem<Runnable>> ready = this.causalQueue.pollReady(1);
            if (ready.isEmpty()) {
                break;
            }
            final CausalTicketOrderingQueue.QueuedItem<Runnable> item = ready.getFirst();
            try {
                item.payload().run();
                this.causalQueue.markCompleted(item.ticket());
                drained++;
                this.drainedContinuationCount.increment();
            } catch (final RuntimeException ex) {
                this.causalQueue.failChain(item.ticket().chainId(), CausalTicketOrderingQueue.FailReason.PREDECESSOR_FAILED);
                this.failClosedCount.increment();
                LOGGER.warn("Command continuation chain {} threw exception; failing closed.", item.ticket().chainId(), ex);
            }
        }
        return drained;
    }

    @Override
    public int sweepExpiredContinuations() {
        return this.causalQueue.sweepHoldbackTimeouts();
    }

    @Override
    public TickRateSnapshot currentTickRateSnapshot() {
        return this.tickRateController.snapshot();
    }

    @Override
    public void publishTickRateSnapshot(final TickRateSnapshot snapshot) {
        this.tickRateController.publish(snapshot);
    }

    @Override
    public boolean shouldRegionRunSimulationTick(final long regionId, final TickRateSnapshot snapshot) {
        return this.tickRateController.shouldRegionRunSimulationTick(regionId, snapshot);
    }

    @Override
    public boolean shouldRegionSprint(final long regionId, final TickRateSnapshot snapshot) {
        return this.tickRateController.shouldRegionSprint(regionId, snapshot);
    }

    @Override
    public void clearRegionTickRateState(final long regionId) {
        this.tickRateController.clearRegionState(regionId);
    }

    @Override
    public void flushDebugTraceAsync(
        final Path outputFile,
        final List<String> lines,
        final Runnable onComplete,
        final Consumer<Throwable> onError
    ) {
        Objects.requireNonNull(outputFile, "outputFile");
        Objects.requireNonNull(lines, "lines");
        Objects.requireNonNull(onComplete, "onComplete");
        Objects.requireNonNull(onError, "onError");
        final List<String> snapshot = List.copyOf(lines);
        this.traceIoExecutor.getOrCreate().execute(() -> {
            try {
                final Path parent = outputFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (BufferedWriter writer = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
                    for (final String line : snapshot) {
                        writer.write(line);
                        writer.newLine();
                    }
                }
                onComplete.run();
            } catch (final IOException ex) {
                LOGGER.warn("Failed to flush /debug function trace to {}", outputFile, ex);
                onError.accept(ex);
            } catch (final Throwable t) {
                LOGGER.warn("Unexpected error flushing /debug function trace to {}", outputFile, t);
                onError.accept(t);
            }
        });
    }

    /**
     * Executes ordered per-region batches sequentially across distinct Folia regions without
     * holding locks or blocking any tick thread ({@code S-005}, {@code COMPAT-06}).
     *
     * <p>Side effects of region batch {@code i} (e.g. {@code ServerScoreboard} or
     * {@code CommandStorage} mutations) are guaranteed visible before batch {@code i + 1} begins,
     * and {@code onAllCompleted} executes strictly after the final batch settles on
     * {@code originResumeExecutor}.</p>
     */
    public <T> CompletableFuture<Integer> runSequentialRegionChain(
        final long chainId,
        final List<Map.Entry<RegionKey, List<T>>> regionBatches,
        final Function<RegionKey, Executor> regionExecutorLookup,
        final Function<List<T>, Integer> batchExecutor,
        final Executor originResumeExecutor,
        final @Nullable Consumer<Integer> onAllCompleted
    ) {
        Objects.requireNonNull(regionBatches, "regionBatches");
        Objects.requireNonNull(regionExecutorLookup, "regionExecutorLookup");
        Objects.requireNonNull(batchExecutor, "batchExecutor");
        Objects.requireNonNull(originResumeExecutor, "originResumeExecutor");

        final CompletableFuture<Integer> completion = new CompletableFuture<>();
        if (regionBatches.isEmpty()) {
            originResumeExecutor.execute(() -> {
                clearChainHopCounter(chainId);
                if (onAllCompleted != null) {
                    onAllCompleted.accept(0);
                }
                completion.complete(0);
            });
            return completion;
        }

        dispatchSequentialStep(
            chainId,
            0,
            new AtomicInteger(0),
            regionBatches,
            regionExecutorLookup,
            batchExecutor,
            originResumeExecutor,
            onAllCompleted,
            completion
        );
        return completion;
    }

    private <T> void dispatchSequentialStep(
        final long chainId,
        final int index,
        final AtomicInteger runningTotal,
        final List<Map.Entry<RegionKey, List<T>>> regionBatches,
        final Function<RegionKey, Executor> regionExecutorLookup,
        final Function<List<T>, Integer> batchExecutor,
        final Executor originResumeExecutor,
        final @Nullable Consumer<Integer> onAllCompleted,
        final CompletableFuture<Integer> completion
    ) {
        if (index >= regionBatches.size()) {
            originResumeExecutor.execute(() -> {
                clearChainHopCounter(chainId);
                final int total = runningTotal.get();
                if (onAllCompleted != null) {
                    onAllCompleted.accept(total);
                }
                completion.complete(total);
            });
            return;
        }

        if (!recordCrossRegionHop(chainId, index + 1)) {
            clearChainHopCounter(chainId);
            completion.completeExceptionally(
                new IllegalStateException("Cross-region command chain exceeded MAX_CROSS_REGION_HOPS (" + PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS + ")")
            );
            return;
        }

        final Map.Entry<RegionKey, List<T>> step = regionBatches.get(index);
        final Executor targetExec = regionExecutorLookup.apply(step.getKey());
        if (targetExec == null) {
            clearChainHopCounter(chainId);
            this.failClosedCount.increment();
            completion.completeExceptionally(new IllegalStateException("No executor available for region " + step.getKey()));
            return;
        }

        targetExec.execute(() -> {
            try {
                final Integer delta = batchExecutor.apply(step.getValue());
                if (delta != null) {
                    runningTotal.addAndGet(delta);
                }
                dispatchSequentialStep(
                    chainId,
                    index + 1,
                    runningTotal,
                    regionBatches,
                    regionExecutorLookup,
                    batchExecutor,
                    originResumeExecutor,
                    onAllCompleted,
                    completion
                );
            } catch (final Throwable t) {
                clearChainHopCounter(chainId);
                this.failClosedCount.increment();
                completion.completeExceptionally(t);
            }
        });
    }

    /**
     * Executes commutative/disjoint per-region batches concurrently across owning regions and
     * joins strictly via lock-free atomic barrier before resuming {@code onAllCompleted} on
     * {@code originResumeExecutor} (zero tick-thread blocking, {@code S-005}).
     */
    public <T> CompletableFuture<Integer> runParallelRegionForkJoin(
        final long chainId,
        final List<Map.Entry<RegionKey, List<T>>> regionBatches,
        final Function<RegionKey, Executor> regionExecutorLookup,
        final Function<List<T>, Integer> batchExecutor,
        final Executor originResumeExecutor,
        final @Nullable Consumer<Integer> onAllCompleted
    ) {
        Objects.requireNonNull(regionBatches, "regionBatches");
        Objects.requireNonNull(regionExecutorLookup, "regionExecutorLookup");
        Objects.requireNonNull(batchExecutor, "batchExecutor");
        Objects.requireNonNull(originResumeExecutor, "originResumeExecutor");

        final CompletableFuture<Integer> completion = new CompletableFuture<>();
        if (regionBatches.isEmpty()) {
            originResumeExecutor.execute(() -> {
                clearChainHopCounter(chainId);
                if (onAllCompleted != null) {
                    onAllCompleted.accept(0);
                }
                completion.complete(0);
            });
            return completion;
        }

        if (regionBatches.size() > PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS) {
            this.hopOverflowCount.increment();
            completion.completeExceptionally(
                new IllegalStateException("Parallel fork-join region count exceeded MAX_CROSS_REGION_HOPS (" + PaperCommandContinuationSpi.MAX_CROSS_REGION_HOPS + ")")
            );
            return completion;
        }

        final AtomicInteger remaining = new AtomicInteger(regionBatches.size());
        final AtomicInteger runningTotal = new AtomicInteger(0);
        final AtomicBoolean failed = new AtomicBoolean(false);

        for (final Map.Entry<RegionKey, List<T>> batch : regionBatches) {
            final Executor targetExec = regionExecutorLookup.apply(batch.getKey());
            if (targetExec == null) {
                this.failClosedCount.increment();
                if (remaining.decrementAndGet() == 0 && !failed.get()) {
                    finishParallelJoin(chainId, runningTotal.get(), originResumeExecutor, onAllCompleted, completion);
                }
                continue;
            }
            targetExec.execute(() -> {
                try {
                    final Integer delta = batchExecutor.apply(batch.getValue());
                    if (delta != null) {
                        runningTotal.addAndGet(delta);
                    }
                    if (remaining.decrementAndGet() == 0 && !failed.get()) {
                        finishParallelJoin(chainId, runningTotal.get(), originResumeExecutor, onAllCompleted, completion);
                    }
                } catch (final Throwable t) {
                    this.failClosedCount.increment();
                    if (failed.compareAndSet(false, true)) {
                        clearChainHopCounter(chainId);
                        completion.completeExceptionally(t);
                    }
                }
            });
        }
        return completion;
    }

    private void finishParallelJoin(
        final long chainId,
        final int total,
        final Executor originResumeExecutor,
        final @Nullable Consumer<Integer> onAllCompleted,
        final CompletableFuture<Integer> completion
    ) {
        originResumeExecutor.execute(() -> {
            clearChainHopCounter(chainId);
            if (onAllCompleted != null) {
                onAllCompleted.accept(total);
            }
            completion.complete(total);
        });
    }

    public long hopOverflowCount() {
        return this.hopOverflowCount.sum();
    }

    public long coalescedTickRootCount() {
        return this.coalescedTickRootCount.sum();
    }

    public long drainedContinuationCount() {
        return this.drainedContinuationCount.sum();
    }

    public long failClosedCount() {
        return this.failClosedCount.sum();
    }

    public void shutdown() {
        this.traceIoExecutor.shutdown();
        this.inFlightTickRoots.clear();
        this.chainHops.clear();
    }

    public void resetForTest() {
        this.inFlightTickRoots.clear();
        this.chainHops.clear();
        this.tickRateController.resetForTest();
    }
}
