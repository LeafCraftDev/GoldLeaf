package dev.leafcraft.goldleaf.commands;

import io.papermc.paper.spi.PaperCommandContinuationSpi;
import io.papermc.paper.spi.PaperCommandContinuationSpi.RegionKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Lock-free cross-region routing primitives for GLF-11 Tier 2 builder and technical commands
 * ({@code /data}, {@code /item}, {@code /loot}, {@code /compute}, {@code /clone},
 * {@code /spreadplayers}) ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-009}, {@code S-005},
 * {@code F-001}).
 *
 * @governedBy goldleaf-ADR-060, goldleaf-ADR-044
 * @trace REQ-GL-COMPAT-009
 */
public final class CrossRegionCommandRouter {

    private CrossRegionCommandRouter() {
    }

    /**
     * Generic 2-phase Read-Then-Write cross-region command router ({@code /data modify ... from},
     * {@code /item replace ... from}, {@code /loot ... mine|kill}).
     *
     * <p>Phase 1 extracts an immutable snapshot strictly on the source's owning region thread;
     * Phase 2 applies the mutation strictly on the target's owning region thread. Zero cross-region
     * locks are ever held ({@code S-005}, {@code F-001}).</p>
     */
    public static <S, R> CompletableFuture<R> executeReadThenWrite(
        final Executor sourceRegionExecutor,
        final Supplier<S> sourceSnapshotReader,
        final Executor targetRegionExecutor,
        final Function<S, R> targetMutator
    ) {
        Objects.requireNonNull(sourceRegionExecutor, "sourceRegionExecutor");
        Objects.requireNonNull(sourceSnapshotReader, "sourceSnapshotReader");
        Objects.requireNonNull(targetRegionExecutor, "targetRegionExecutor");
        Objects.requireNonNull(targetMutator, "targetMutator");

        final CompletableFuture<R> result = new CompletableFuture<>();
        sourceRegionExecutor.execute(() -> {
            final S snapshot;
            try {
                snapshot = sourceSnapshotReader.get();
            } catch (final Throwable t) {
                result.completeExceptionally(t);
                return;
            }
            targetRegionExecutor.execute(() -> {
                try {
                    result.complete(targetMutator.apply(snapshot));
                } catch (final Throwable t) {
                    result.completeExceptionally(t);
                }
            });
        });
        return result;
    }

    /**
     * 3-stage region-partitioned {@code /clone} pipeline (Snapshot -> optional {@code MOVE} clear ->
     * Destination apply) with zero cross-region locks and zero synchronous chunk loads ({@code S-005}).
     */
    public static <S> CompletableFuture<Integer> executeClonePipeline(
        final Map<RegionKey, Executor> sourceExecutors,
        final Function<RegionKey, S> sourceSnapshotFn,
        final boolean clearSourceAfterSnapshot,
        final Function<RegionKey, Void> sourceClearFn,
        final Map<RegionKey, Executor> destinationExecutors,
        final Function<Map<RegionKey, S>, Map<RegionKey, Integer>> applyPlanner,
        final Function<RegionKey, Function<Integer, Integer>> destinationApplyFn
    ) {
        Objects.requireNonNull(sourceExecutors, "sourceExecutors");
        Objects.requireNonNull(sourceSnapshotFn, "sourceSnapshotFn");
        Objects.requireNonNull(destinationExecutors, "destinationExecutors");
        Objects.requireNonNull(applyPlanner, "applyPlanner");
        Objects.requireNonNull(destinationApplyFn, "destinationApplyFn");

        if (sourceExecutors.isEmpty() || destinationExecutors.isEmpty()) {
            return CompletableFuture.completedFuture(0);
        }

        final CompletableFuture<Integer> result = new CompletableFuture<>();
        final ConcurrentHashMap<RegionKey, S> snapshots = new ConcurrentHashMap<>();
        final AtomicInteger remainingSources = new AtomicInteger(sourceExecutors.size());
        final AtomicBoolean failed = new AtomicBoolean(false);

        for (final Map.Entry<RegionKey, Executor> src : sourceExecutors.entrySet()) {
            src.getValue().execute(() -> {
                try {
                    final S snap = sourceSnapshotFn.apply(src.getKey());
                    if (snap != null) {
                        snapshots.put(src.getKey(), snap);
                    }
                    if (remainingSources.decrementAndGet() == 0 && !failed.get()) {
                        runCloneStage2And3(
                            snapshots,
                            sourceExecutors,
                            clearSourceAfterSnapshot,
                            sourceClearFn,
                            destinationExecutors,
                            applyPlanner,
                            destinationApplyFn,
                            failed,
                            result
                        );
                    }
                } catch (final Throwable t) {
                    if (failed.compareAndSet(false, true)) {
                        result.completeExceptionally(t);
                    }
                }
            });
        }
        return result;
    }

    private static <S> void runCloneStage2And3(
        final Map<RegionKey, S> snapshots,
        final Map<RegionKey, Executor> sourceExecutors,
        final boolean clearSourceAfterSnapshot,
        final Function<RegionKey, Void> sourceClearFn,
        final Map<RegionKey, Executor> destinationExecutors,
        final Function<Map<RegionKey, S>, Map<RegionKey, Integer>> applyPlanner,
        final Function<RegionKey, Function<Integer, Integer>> destinationApplyFn,
        final AtomicBoolean failed,
        final CompletableFuture<Integer> result
    ) {
        final Runnable stage3 = () -> {
            final Map<RegionKey, Integer> planned;
            try {
                planned = applyPlanner.apply(snapshots);
            } catch (final Throwable t) {
                if (failed.compareAndSet(false, true)) {
                    result.completeExceptionally(t);
                }
                return;
            }
            if (planned.isEmpty()) {
                result.complete(0);
                return;
            }
            final AtomicInteger remainingDest = new AtomicInteger(planned.size());
            final AtomicInteger appliedTotal = new AtomicInteger(0);
            for (final Map.Entry<RegionKey, Integer> entry : planned.entrySet()) {
                final Executor destExec = destinationExecutors.get(entry.getKey());
                if (destExec == null) {
                    if (remainingDest.decrementAndGet() == 0 && !failed.get()) {
                        result.complete(appliedTotal.get());
                    }
                    continue;
                }
                destExec.execute(() -> {
                    try {
                        final Integer count = destinationApplyFn.apply(entry.getKey()).apply(entry.getValue());
                        if (count != null) {
                            appliedTotal.addAndGet(count);
                        }
                        if (remainingDest.decrementAndGet() == 0 && !failed.get()) {
                            result.complete(appliedTotal.get());
                        }
                    } catch (final Throwable t) {
                        if (failed.compareAndSet(false, true)) {
                            result.completeExceptionally(t);
                        }
                    }
                });
            }
        };

        if (!clearSourceAfterSnapshot || sourceClearFn == null) {
            stage3.run();
            return;
        }

        final AtomicInteger remainingClears = new AtomicInteger(sourceExecutors.size());
        for (final Map.Entry<RegionKey, Executor> src : sourceExecutors.entrySet()) {
            src.getValue().execute(() -> {
                try {
                    sourceClearFn.apply(src.getKey());
                    if (remainingClears.decrementAndGet() == 0 && !failed.get()) {
                        stage3.run();
                    }
                } catch (final Throwable t) {
                    if (failed.compareAndSet(false, true)) {
                        result.completeExceptionally(t);
                    }
                }
            });
        }
    }

    /**
     * Bounded async probe session for {@code /spreadplayers} enforcing both
     * {@link PaperCommandContinuationSpi#MAX_CONCURRENT_SPREAD_PROBES} and
     * {@link PaperCommandContinuationSpi#MAX_SPREAD_PROBES} with zero tick-thread blocking
     * ({@code S-005}).
     */
    public static final class SpreadProbeSession<P, R> {

        private final int maxConcurrent;
        private final int maxTotalProbes;
        private final AtomicInteger inFlight = new AtomicInteger(0);
        private final AtomicInteger totalProbes = new AtomicInteger(0);
        private final AtomicInteger peakConcurrent = new AtomicInteger(0);

        public SpreadProbeSession() {
            this(PaperCommandContinuationSpi.MAX_CONCURRENT_SPREAD_PROBES, PaperCommandContinuationSpi.MAX_SPREAD_PROBES);
        }

        public SpreadProbeSession(final int maxConcurrent, final int maxTotalProbes) {
            if (maxConcurrent <= 0 || maxTotalProbes <= 0) {
                throw new IllegalArgumentException("Probe bounds must be > 0");
            }
            this.maxConcurrent = maxConcurrent;
            this.maxTotalProbes = maxTotalProbes;
        }

        public int totalProbesIssued() {
            return this.totalProbes.get();
        }

        public int peakConcurrentProbes() {
            return this.peakConcurrent.get();
        }

        /**
         * Probes each candidate in {@code candidates} asynchronously with bounded concurrency,
         * invoking {@code fallbackGenerator} on unsafe candidates up to {@code maxTotalProbes}.
         */
        public CompletableFuture<List<R>> probeAllAsync(
            final List<P> candidates,
            final Function<P, CompletableFuture<R>> asyncSafetyProbe,
            final Function<R, Boolean> isSafe,
            final Supplier<P> retryCandidateSupplier
        ) {
            Objects.requireNonNull(candidates, "candidates");
            Objects.requireNonNull(asyncSafetyProbe, "asyncSafetyProbe");
            Objects.requireNonNull(isSafe, "isSafe");
            Objects.requireNonNull(retryCandidateSupplier, "retryCandidateSupplier");

            if (candidates.isEmpty()) {
                return CompletableFuture.completedFuture(List.of());
            }

            final CompletableFuture<List<R>> done = new CompletableFuture<>();
            final int count = candidates.size();
            @SuppressWarnings("unchecked")
            final R[] settled = (R[]) new Object[count];
            final AtomicInteger remaining = new AtomicInteger(count);
            final AtomicBoolean failed = new AtomicBoolean(false);
            final List<Integer> pendingIndices = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                pendingIndices.add(i);
            }
            @SuppressWarnings("unchecked")
            final P[] activeCandidates = (P[]) candidates.toArray(new Object[0]);

            final Object queueLock = new Object();
            final Runnable[] pumpRef = new Runnable[1];
            pumpRef[0] = () -> {
                while (true) {
                    final int idx;
                    final P candidate;
                    synchronized (queueLock) {
                        if (failed.get() || pendingIndices.isEmpty() || this.inFlight.get() >= this.maxConcurrent) {
                            return;
                        }
                        if (this.totalProbes.get() >= this.maxTotalProbes) {
                            if (failed.compareAndSet(false, true)) {
                                done.completeExceptionally(
                                    new IllegalStateException("Exceeded MAX_SPREAD_PROBES (" + this.maxTotalProbes + ")")
                                );
                            }
                            return;
                        }
                        idx = pendingIndices.removeLast();
                        candidate = activeCandidates[idx];
                        final int nowInFlight = this.inFlight.incrementAndGet();
                        this.peakConcurrent.accumulateAndGet(nowInFlight, Math::max);
                        this.totalProbes.incrementAndGet();
                    }

                    final CompletableFuture<R> probeFuture;
                    try {
                        probeFuture = asyncSafetyProbe.apply(candidate);
                    } catch (final Throwable t) {
                        this.inFlight.decrementAndGet();
                        if (failed.compareAndSet(false, true)) {
                            done.completeExceptionally(t);
                        }
                        return;
                    }

                    probeFuture.whenComplete((probeResult, err) -> {
                        this.inFlight.decrementAndGet();
                        if (err != null) {
                            if (failed.compareAndSet(false, true)) {
                                done.completeExceptionally(err);
                            }
                            return;
                        }
                        if (Boolean.TRUE.equals(isSafe.apply(probeResult))) {
                            settled[idx] = probeResult;
                            if (remaining.decrementAndGet() == 0 && !failed.get()) {
                                done.complete(List.of(settled));
                                return;
                            }
                        } else {
                            synchronized (queueLock) {
                                activeCandidates[idx] = retryCandidateSupplier.get();
                                pendingIndices.add(idx);
                            }
                        }
                        pumpRef[0].run();
                    });
                }
            };

            pumpRef[0].run();
            return done;
        }
    }
}
