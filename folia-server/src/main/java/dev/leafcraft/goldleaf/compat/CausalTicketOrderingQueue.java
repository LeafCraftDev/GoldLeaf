package dev.leafcraft.goldleaf.compat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free, region-transfer-invariant causal task ordering queue ({@code goldleaf-ADR-044}
 * §6.1, {@code COMPAT-06}, {@code S-004}).
 *
 * <p>Orders dependent tasks strictly by {@code (chainId, chainSeq)} and explicit
 * {@code causalParentSeq} completion while allowing tasks with independent {@code affinityKey}s or
 * independent {@code chainId}s to execute in full parallelism. Enforces the fixed engine holdback
 * bound {@link #CAUSAL_REORDER_MAX_MS} ({@code 250 ms} = 5 ticks) so orphaned predecessors never
 * stall successors indefinitely, and supports immediate fail-closed cancellation on predecessor
 * retirement or failure ({@code S-004}).</p>
 */
public final class CausalTicketOrderingQueue<T> {

    /** Fixed internal holdback bound (5 ticks) preventing orphaned-predecessor starvation. */
    public static final long CAUSAL_REORDER_MAX_MS = 250L;

    public enum FailReason {
        PREDECESSOR_RETIRED,
        PREDECESSOR_FAILED,
        HOLDBACK_TIMEOUT,
        WOUNDED
    }

    public record QueuedItem<T>(
        CausalTicket ticket,
        T payload,
        long enqueuedAtMs,
        @Nullable Consumer<FailReason> onFailure
    ) {
        public QueuedItem {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(payload, "payload");
        }
    }

    private static final class ChainState<T> {
        final AtomicLong lastCompletedSeq = new AtomicLong(0L);
        final ConcurrentLinkedQueue<QueuedItem<T>> pending = new ConcurrentLinkedQueue<>();
        volatile @Nullable FailReason terminalFailure;
        final AtomicLong lastActivityMs = new AtomicLong(0L);
    }

    private final LongSupplier clockMs;
    private final long holdbackTimeoutMs;
    private final ConcurrentHashMap<Long, ChainState<T>> chains = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<QueuedItem<T>> readyQueue = new ConcurrentLinkedQueue<>();
    private final LongAdder enqueuedCount = new LongAdder();
    private final LongAdder executedCount = new LongAdder();
    private final LongAdder reorderedCount = new LongAdder();
    private final LongAdder failedClosedCount = new LongAdder();

    public CausalTicketOrderingQueue() {
        this(System::currentTimeMillis, CAUSAL_REORDER_MAX_MS);
    }

    public CausalTicketOrderingQueue(final LongSupplier clockMs, final long holdbackTimeoutMs) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        if (holdbackTimeoutMs <= 0L) {
            throw new IllegalArgumentException("holdbackTimeoutMs must be > 0");
        }
        this.holdbackTimeoutMs = holdbackTimeoutMs;
    }

    /**
     * Enqueues {@code payload} with its {@link CausalTicket}. Root tickets ({@code chainSeq == 1})
     * or tickets whose {@code causalParentSeq} has already completed become immediately ready;
     * out-of-order successors are held per {@code chainId} without stalling unrelated chains or
     * {@code affinityKey}s.
     */
    public boolean enqueue(
        final CausalTicket ticket,
        final T payload,
        final @Nullable Consumer<FailReason> onFailure
    ) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(payload, "payload");
        final long nowMs = this.clockMs.getAsLong();
        final ChainState<T> state = this.chains.computeIfAbsent(ticket.chainId(), ignored -> new ChainState<>());
        state.lastActivityMs.set(nowMs);

        final FailReason failed = state.terminalFailure;
        if (failed != null) {
            this.failedClosedCount.increment();
            if (onFailure != null) {
                onFailure.accept(failed);
            }
            return false;
        }

        final QueuedItem<T> item = new QueuedItem<>(ticket, payload, nowMs, onFailure);
        this.enqueuedCount.increment();
        if (ticket.causalParentSeq() == 0L || state.lastCompletedSeq.get() >= ticket.causalParentSeq()) {
            this.readyQueue.add(item);
        } else {
            this.reorderedCount.increment();
            state.pending.add(item);
            promoteReadyForChain(state);
        }
        return true;
    }

    /**
     * Signals that {@code ticket} has completed execution (locally or on another region/shard),
     * unlocking any waiting successor tickets in the same {@code chainId}.
     */
    public void markCompleted(final CausalTicket ticket) {
        Objects.requireNonNull(ticket, "ticket");
        markCompleted(ticket.chainId(), ticket.chainSeq());
    }

    public void markCompleted(final long chainId, final long chainSeq) {
        final ChainState<T> state = this.chains.computeIfAbsent(chainId, ignored -> new ChainState<>());
        state.lastCompletedSeq.accumulateAndGet(chainSeq, Math::max);
        state.lastActivityMs.set(this.clockMs.getAsLong());
        promoteReadyForChain(state);
    }

    /**
     * Immediately fails closed all pending dependent tickets in {@code chainId} when a predecessor
     * retires (e.g., entity despawned/disconnected) or fails ({@code S-004}).
     */
    public int failChain(final long chainId, final FailReason reason) {
        Objects.requireNonNull(reason, "reason");
        final ChainState<T> state = this.chains.computeIfAbsent(chainId, ignored -> new ChainState<>());
        state.terminalFailure = reason;
        int failed = 0;
        QueuedItem<T> pendingItem;
        while ((pendingItem = state.pending.poll()) != null) {
            failed++;
            this.failedClosedCount.increment();
            if (pendingItem.onFailure() != null) {
                pendingItem.onFailure().accept(reason);
            }
        }
        return failed;
    }

    /**
     * Polls all currently causally-ready items (up to {@code maxItems}), also evicting any
     * holdback-expired orphaned successors fail-closed ({@code S-004}).
     */
    public List<QueuedItem<T>> pollReady(final int maxItems) {
        if (maxItems <= 0) {
            return List.of();
        }
        sweepHoldbackTimeouts();
        final List<QueuedItem<T>> batch = new ArrayList<>(Math.min(maxItems, 64));
        while (batch.size() < maxItems) {
            final QueuedItem<T> item = this.readyQueue.poll();
            if (item == null) {
                break;
            }
            final ChainState<T> state = this.chains.get(item.ticket().chainId());
            if (state != null && state.terminalFailure != null) {
                this.failedClosedCount.increment();
                if (item.onFailure() != null) {
                    item.onFailure().accept(state.terminalFailure);
                }
                continue;
            }
            batch.add(item);
        }
        return batch;
    }

    /**
     * Drains causally ready items, invokes {@code executor}, and automatically advances each
     * chain's completed sequence upon normal return (or fails closed the chain on uncaught error).
     */
    public int drainAndExecute(final int maxItems, final Consumer<QueuedItem<T>> executor) {
        Objects.requireNonNull(executor, "executor");
        int executed = 0;
        while (executed < maxItems) {
            final List<QueuedItem<T>> ready = pollReady(maxItems - executed);
            if (ready.isEmpty()) {
                break;
            }
            for (final QueuedItem<T> item : ready) {
                try {
                    executor.accept(item);
                    executed++;
                    this.executedCount.increment();
                    markCompleted(item.ticket());
                } catch (final RuntimeException ex) {
                    failChain(item.ticket().chainId(), FailReason.PREDECESSOR_FAILED);
                    throw ex;
                }
            }
        }
        return executed;
    }

    private void promoteReadyForChain(final ChainState<T> state) {
        if (state.pending.isEmpty()) {
            return;
        }
        final List<QueuedItem<T>> deferred = new ArrayList<>();
        final PriorityQueue<QueuedItem<T>> candidates =
            new PriorityQueue<>(Comparator.comparingLong(i -> i.ticket().chainSeq()));
        QueuedItem<T> item;
        while ((item = state.pending.poll()) != null) {
            candidates.add(item);
        }
        final long completed = state.lastCompletedSeq.get();
        while ((item = candidates.poll()) != null) {
            if (state.terminalFailure != null) {
                this.failedClosedCount.increment();
                if (item.onFailure() != null) {
                    item.onFailure().accept(state.terminalFailure);
                }
                continue;
            }
            if (item.ticket().causalParentSeq() <= completed) {
                this.readyQueue.add(item);
            } else {
                deferred.add(item);
            }
        }
        for (final QueuedItem<T> stillWaiting : deferred) {
            state.pending.add(stillWaiting);
        }
    }

    public int sweepHoldbackTimeouts() {
        final long nowMs = this.clockMs.getAsLong();
        int expiredCount = 0;
        for (final Map.Entry<Long, ChainState<T>> entry : this.chains.entrySet()) {
            final ChainState<T> state = entry.getValue();
            if (state.pending.isEmpty()) {
                if (nowMs - state.lastActivityMs.get() > this.holdbackTimeoutMs * 8L) {
                    this.chains.remove(entry.getKey(), state);
                }
                continue;
            }
            final List<QueuedItem<T>> keep = new ArrayList<>();
            QueuedItem<T> item;
            while ((item = state.pending.poll()) != null) {
                if (nowMs - item.enqueuedAtMs() >= this.holdbackTimeoutMs) {
                    expiredCount++;
                    this.failedClosedCount.increment();
                    if (item.onFailure() != null) {
                        item.onFailure().accept(FailReason.HOLDBACK_TIMEOUT);
                    }
                } else {
                    keep.add(item);
                }
            }
            for (final QueuedItem<T> remaining : keep) {
                state.pending.add(remaining);
            }
            promoteReadyForChain(state);
        }
        return expiredCount;
    }

    public long enqueuedCount() {
        return this.enqueuedCount.sum();
    }

    public long executedCount() {
        return this.executedCount.sum();
    }

    public long reorderedCount() {
        return this.reorderedCount.sum();
    }

    public long failedClosedCount() {
        return this.failedClosedCount.sum();
    }

    public int readySize() {
        return this.readyQueue.size();
    }

    public int activeChainCount() {
        return this.chains.size();
    }
}
