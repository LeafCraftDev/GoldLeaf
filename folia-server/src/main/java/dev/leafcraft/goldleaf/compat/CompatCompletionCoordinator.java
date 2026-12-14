package dev.leafcraft.goldleaf.compat;

import dev.leafcraft.goldleaf.compat.CompatOperationConfig.CompletionOutcome;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Non-blocking Configuration-Then-Completion coordinator ({@code goldleaf-ADR-044} §5, §6,
 * {@code COMPAT-05}, {@code COMPAT-06}, {@code COMPAT-07}).
 *
 * <p>Guarantees that all Completion writes execute strictly on inter-tick / tick-boundary inboxes
 * ({@code EntityScheduler#executeImmediate}, {@code RegionScheduler}, {@code GlobalRegionScheduler})
 * and NEVER on read-only {@code MidTickReadDrain} ({@code goldleaf-ADR-002}).</p>
 */
public final class CompatCompletionCoordinator {

    public enum InboxLane {
        INTER_TICK_ENTITY,
        INTER_TICK_REGION,
        INTER_TICK_GLOBAL,
        MID_TICK_READ_DRAIN
    }

    private static final CompatCompletionCoordinator GLOBAL = new CompatCompletionCoordinator();

    private final CausalTicketOrderingQueue<CompatOperationConfig> orderingQueue;
    private final CompatEscrowSpi escrowSpi;
    private final CompatWaitForGraph waitForGraph;
    private final ConcurrentHashMap<String, AtomicLong> targetEpochs = new ConcurrentHashMap<>();
    private final LongAdder committedOps = new LongAdder();
    private final LongAdder rejectedOps = new LongAdder();

    public CompatCompletionCoordinator() {
        this(new CausalTicketOrderingQueue<>(), new CompatEscrowSpi(), new CompatWaitForGraph());
    }

    public CompatCompletionCoordinator(
        final CausalTicketOrderingQueue<CompatOperationConfig> orderingQueue,
        final CompatEscrowSpi escrowSpi,
        final CompatWaitForGraph waitForGraph
    ) {
        this.orderingQueue = Objects.requireNonNull(orderingQueue, "orderingQueue");
        this.escrowSpi = Objects.requireNonNull(escrowSpi, "escrowSpi");
        this.waitForGraph = Objects.requireNonNull(waitForGraph, "waitForGraph");
    }

    public static CompatCompletionCoordinator global() {
        return GLOBAL;
    }

    public CausalTicketOrderingQueue<CompatOperationConfig> orderingQueue() {
        return this.orderingQueue;
    }

    public CompatEscrowSpi escrowSpi() {
        return this.escrowSpi;
    }

    public CompatWaitForGraph waitForGraph() {
        return this.waitForGraph;
    }

    public long currentEpoch(final String targetKey) {
        final AtomicLong counter = this.targetEpochs.get(targetKey);
        return counter != null ? counter.get() : 0L;
    }

    public long advanceEpoch(final String targetKey) {
        return this.targetEpochs.computeIfAbsent(targetKey, ignored -> new AtomicLong(0L)).incrementAndGet();
    }

    /**
     * Stage 1 (Configure): enqueues an immutable {@link CompatOperationConfig} onto the causal
     * inbox without blocking the caller or acquiring locks ({@code S-005}).
     */
    public boolean configure(final CompatOperationConfig config) {
        Objects.requireNonNull(config, "config");
        return this.orderingQueue.enqueue(config.ticket(), config, reason -> {
            if (config.rollbackAction() != null) {
                config.rollbackAction().run();
            }
            if (config.completionCallback() != null) {
                config.completionCallback().accept(CompletionOutcome.ABORTED_ROLLBACK);
            }
            this.rejectedOps.increment();
        });
    }

    /**
     * Stage 2 (Complete): drains causally ready operations strictly on an inter-tick / tick-boundary
     * inbox. Fails closed ({@link IllegalStateException}) if ever invoked from read-only
     * {@link InboxLane#MID_TICK_READ_DRAIN} ({@code goldleaf-ADR-002}, {@code COMPAT-05}).
     */
    public int drainCompletions(final InboxLane lane, final int maxOps) {
        Objects.requireNonNull(lane, "lane");
        if (lane == InboxLane.MID_TICK_READ_DRAIN) {
            throw new IllegalStateException(
                "CompatCompletionCoordinator mutations are forbidden on strictly read-only MidTickReadDrain (COMPAT-05)"
            );
        }
        return this.orderingQueue.drainAndExecute(maxOps, item -> executeConfiguredOperation(item.payload()));
    }

    private void executeConfiguredOperation(final CompatOperationConfig cfg) {
        if (cfg.expectedEpoch() >= 0L && currentEpoch(cfg.targetKey()) != cfg.expectedEpoch()) {
            this.rejectedOps.increment();
            if (cfg.rollbackAction() != null) {
                cfg.rollbackAction().run();
            }
            if (cfg.completionCallback() != null) {
                cfg.completionCallback().accept(CompletionOutcome.EPOCH_MISMATCH);
            }
            return;
        }
        if (!cfg.precondition().getAsBoolean()) {
            this.rejectedOps.increment();
            if (cfg.rollbackAction() != null) {
                cfg.rollbackAction().run();
            }
            if (cfg.completionCallback() != null) {
                cfg.completionCallback().accept(CompletionOutcome.PRECONDITION_FAILED);
            }
            return;
        }
        cfg.completionAction().run();
        advanceEpoch(cfg.targetKey());
        this.committedOps.increment();
        if (cfg.completionCallback() != null) {
            cfg.completionCallback().accept(CompletionOutcome.COMMITTED);
        }
    }

    public long committedOps() {
        return this.committedOps.sum();
    }

    public long rejectedOps() {
        return this.rejectedOps.sum();
    }
}
