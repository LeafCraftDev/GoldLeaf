package dev.leafcraft.goldleaf.compat;

import dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Single-writer MPSC off-tick Wait-For Graph deadlock detector with deterministic total-order
 * wound-wait resolution ({@code goldleaf-ADR-044} §6.2, {@code COMPAT-07}, {@code S-004},
 * {@code S-005}).
 *
 * <p>Tick threads submit wait-edge updates via a lock-free MPSC queue without ever blocking or
 * taking locks on the graph. The single-writer coordinator evaluates every insertion in bounded
 * {@code O(V + E)} under {@link #MAX_WFG_NODES} ({@code 64}; cap overflow fails closed by wounding
 * the incoming younger chain). Cycles are broken tie-free using {@link CausalTicket#compareTotalOrder}
 * on {@code (lamportTs, originNodeId, chainId)} (older wounds younger), recording
 * {@code COMPAT_DEADLOCK_WOUND} via {@link TickHazardMonitor}.</p>
 */
public final class CompatWaitForGraph {

    /** Fixed engine node-visit bound preventing unbounded traversal; overflow wounds strictly youngest chain. */
    public static final int MAX_WFG_NODES = 64;

    /** Fixed engine retry cap after wound-wait rollback. */
    public static final int MAX_WOUND_RETRIES = 2;

    /** Hard cap bounding abandoned chain ticket and retry metadata ({@code S-002}). */
    public static final int MAX_TRACKED_CHAINS = 4_096;

    public record WoundDecision(
        long winnerChainId,
        long woundedChainId,
        String resourceKey,
        boolean capOverflow
    ) {
    }

    private sealed interface GraphCommand permits AddEdgeCommand, ClearChainCommand {
    }

    private record AddEdgeCommand(CausalTicket waiterTicket, long holderChainId, String resourceKey)
        implements GraphCommand {
    }

    private record ClearChainCommand(long chainId) implements GraphCommand {
    }

    private final ConcurrentLinkedQueue<GraphCommand> mpscInbox = new ConcurrentLinkedQueue<>();
    private final Map<Long, CausalTicket> ticketsByChain = new LinkedHashMap<>();
    private final Map<Long, Set<Long>> outgoingWaitEdges = new HashMap<>();
    private final Map<Long, Integer> retryCounts = new LinkedHashMap<>();
    private final LongAdder woundsIssued = new LongAdder();
    private final LongAdder capOverflows = new LongAdder();
    private final Object singleWriterGuard = new Object();

    private volatile @Nullable Consumer<WoundDecision> woundListener;

    public CompatWaitForGraph() {
    }

    public void setWoundListener(final @Nullable Consumer<WoundDecision> listener) {
        this.woundListener = listener;
    }

    /**
     * Lock-free MPSC submission callable from any tick thread with zero blocking ({@code S-005}).
     */
    public void submitWaitEdgeAsync(
        final CausalTicket waiterTicket,
        final long holderChainId,
        final String resourceKey
    ) {
        Objects.requireNonNull(waiterTicket, "waiterTicket");
        Objects.requireNonNull(resourceKey, "resourceKey");
        this.mpscInbox.add(new AddEdgeCommand(waiterTicket, holderChainId, resourceKey));
    }

    public void registerChainTicket(final CausalTicket ticket) {
        Objects.requireNonNull(ticket, "ticket");
        synchronized (this.singleWriterGuard) {
            this.ticketsByChain.put(ticket.chainId(), ticket);
            boundTrackedChainsLocked(ticket.chainId());
        }
    }

    public void submitClearChainAsync(final long chainId) {
        this.mpscInbox.add(new ClearChainCommand(chainId));
    }

    /**
     * Drains all pending MPSC commands on the single-writer off-tick coordinator and returns all
     * wound decisions emitted during this pass.
     */
    public List<WoundDecision> drainCoordinatorInbox() {
        final List<WoundDecision> decisions = new ArrayList<>();
        synchronized (this.singleWriterGuard) {
            GraphCommand cmd;
            while ((cmd = this.mpscInbox.poll()) != null) {
                switch (cmd) {
                    case AddEdgeCommand add -> {
                        final WoundDecision d = evaluateAddEdgeLocked(add.waiterTicket(), add.holderChainId(), add.resourceKey());
                        if (d != null) {
                            decisions.add(d);
                        }
                    }
                    case ClearChainCommand clear -> clearChainLocked(clear.chainId(), true);
                }
            }
        }
        return decisions;
    }

    /**
     * Synchronous coordinator-owned edge insertion for deterministic testing and immediate
     * off-tick escrow coordination.
     */
    public @Nullable WoundDecision registerWaitEdgeSync(
        final CausalTicket waiterTicket,
        final long holderChainId,
        final String resourceKey
    ) {
        Objects.requireNonNull(waiterTicket, "waiterTicket");
        Objects.requireNonNull(resourceKey, "resourceKey");
        synchronized (this.singleWriterGuard) {
            return evaluateAddEdgeLocked(waiterTicket, holderChainId, resourceKey);
        }
    }

    public void clearChainSync(final long chainId) {
        synchronized (this.singleWriterGuard) {
            clearChainLocked(chainId, true);
        }
    }

    public boolean canRetryAfterWound(final long chainId) {
        synchronized (this.singleWriterGuard) {
            final int used = this.retryCounts.getOrDefault(chainId, 0);
            if (used >= MAX_WOUND_RETRIES) {
                return false;
            }
            this.retryCounts.put(chainId, used + 1);
            boundTrackedChainsLocked(chainId);
            return true;
        }
    }

    private @Nullable WoundDecision evaluateAddEdgeLocked(
        final CausalTicket waiterTicket,
        final long holderChainId,
        final String resourceKey
    ) {
        final long waiterChain = waiterTicket.chainId();
        this.ticketsByChain.put(waiterChain, waiterTicket);
        boundTrackedChainsLocked(waiterChain);

        if (waiterChain == holderChainId) {
            return issueWoundLocked(waiterChain, waiterChain, resourceKey, false);
        }

        // Total-order wound-wait check: if waiter is strictly older than holder, waiter wounds holder immediately.
        final CausalTicket holderTicket = this.ticketsByChain.get(holderChainId);
        this.outgoingWaitEdges.computeIfAbsent(waiterChain, ignored -> new LinkedHashSet<>()).add(holderChainId);

        // Bounded O(V + E) cycle detection starting from holderChainId searching for waiterChain.
        final Set<Long> visited = new HashSet<>();
        final ArrayDeque<Long> stack = new ArrayDeque<>();
        stack.push(holderChainId);
        boolean cycleFound = false;
        boolean overflow = false;

        while (!stack.isEmpty()) {
            final long current = stack.pop();
            if (!visited.add(current)) {
                continue;
            }
            if (visited.size() > MAX_WFG_NODES) {
                overflow = true;
                break;
            }
            final Set<Long> nexts = this.outgoingWaitEdges.get(current);
            if (nexts == null) {
                continue;
            }
            for (final Long next : nexts) {
                if (next == waiterChain) {
                    cycleFound = true;
                    break;
                }
                if (!visited.contains(next)) {
                    stack.push(next);
                }
            }
            if (cycleFound) {
                break;
            }
        }

        if (overflow) {
            this.capOverflows.increment();
            final long victim = selectStrictlyYoungestLocked(waiterChain, visited);
            final long winner = selectStrictlyOldestOtherLocked(victim, waiterChain, visited);
            return issueWoundLocked(winner, victim, resourceKey, true);
        }

        if (cycleFound) {
            // Find the strictly youngest chain among waiter and holder (or visited cycle) using total order.
            final long winner;
            final long victim;
            if (holderTicket != null) {
                if (waiterTicket.compareTotalOrder(holderTicket) < 0) {
                    winner = waiterChain;
                    victim = holderChainId;
                } else {
                    winner = holderChainId;
                    victim = waiterChain;
                }
            } else {
                // Deterministic fallback if holder ticket not registered: smaller chainId wins.
                winner = Math.min(waiterChain, holderChainId);
                victim = Math.max(waiterChain, holderChainId);
            }
            return issueWoundLocked(winner, victim, resourceKey, false);
        }

        return null;
    }

    private WoundDecision issueWoundLocked(
        final long winnerChainId,
        final long woundedChainId,
        final String resourceKey,
        final boolean capOverflow
    ) {
        clearChainLocked(woundedChainId, false);
        this.woundsIssued.increment();
        final WoundDecision decision = new WoundDecision(winnerChainId, woundedChainId, resourceKey, capOverflow);
        TickHazardMonitor.recordCompatDeadlockWound(
            woundedChainId,
            winnerChainId,
            capOverflow ? ("MAX_WFG_NODES overflow on " + resourceKey) : ("cycle on " + resourceKey)
        );
        final Consumer<WoundDecision> listener = this.woundListener;
        if (listener != null) {
            listener.accept(decision);
        }
        return decision;
    }

    private long selectStrictlyYoungestLocked(final long waiterChain, final Set<Long> visited) {
        long youngest = waiterChain;
        for (final Long candidateObj : visited) {
            final long candidate = candidateObj.longValue();
            if (compareChainOrderLocked(candidate, youngest) > 0) {
                youngest = candidate;
            }
        }
        return youngest;
    }

    private long selectStrictlyOldestOtherLocked(final long excludedVictim, final long waiterChain, final Set<Long> visited) {
        long oldest = Long.MIN_VALUE;
        boolean found = false;
        if (waiterChain != excludedVictim) {
            oldest = waiterChain;
            found = true;
        }
        for (final Long candidateObj : visited) {
            final long candidate = candidateObj.longValue();
            if (candidate == excludedVictim) {
                continue;
            }
            if (!found || compareChainOrderLocked(candidate, oldest) < 0) {
                oldest = candidate;
                found = true;
            }
        }
        return found ? oldest : excludedVictim;
    }

    private int compareChainOrderLocked(final long chainA, final long chainB) {
        if (chainA == chainB) {
            return 0;
        }
        final CausalTicket ticketA = this.ticketsByChain.get(chainA);
        final CausalTicket ticketB = this.ticketsByChain.get(chainB);
        if (ticketA != null && ticketB != null) {
            return ticketA.compareTotalOrder(ticketB);
        }
        if (ticketA != null) {
            return -1;
        }
        if (ticketB != null) {
            return 1;
        }
        return Long.compare(chainA, chainB);
    }

    private void clearChainLocked(final long chainId, final boolean terminal) {
        this.outgoingWaitEdges.remove(chainId);
        final Iterator<Map.Entry<Long, Set<Long>>> it = this.outgoingWaitEdges.entrySet().iterator();
        while (it.hasNext()) {
            final Set<Long> targets = it.next().getValue();
            targets.remove(chainId);
            if (targets.isEmpty()) {
                it.remove();
            }
        }
        if (terminal) {
            this.ticketsByChain.remove(chainId);
            this.retryCounts.remove(chainId);
        }
    }

    private void boundTrackedChainsLocked(final long protectedChainId) {
        if (this.ticketsByChain.size() <= MAX_TRACKED_CHAINS && this.retryCounts.size() <= MAX_TRACKED_CHAINS) {
            return;
        }
        final Set<Long> activeEdgeChains = new HashSet<>(this.outgoingWaitEdges.size() * 2);
        for (final Map.Entry<Long, Set<Long>> entry : this.outgoingWaitEdges.entrySet()) {
            activeEdgeChains.add(entry.getKey());
            activeEdgeChains.addAll(entry.getValue());
        }
        evictExcessFromMapLocked(this.ticketsByChain, activeEdgeChains, protectedChainId);
        evictExcessFromMapLocked(this.retryCounts, activeEdgeChains, protectedChainId);
    }

    private static <V> void evictExcessFromMapLocked(
        final Map<Long, V> map,
        final Set<Long> activeEdgeChains,
        final long protectedChainId
    ) {
        if (map.size() <= MAX_TRACKED_CHAINS) {
            return;
        }
        final Iterator<Map.Entry<Long, V>> it = map.entrySet().iterator();
        while (it.hasNext() && map.size() > MAX_TRACKED_CHAINS) {
            final long cid = it.next().getKey().longValue();
            if (cid != protectedChainId && !activeEdgeChains.contains(cid)) {
                it.remove();
            }
        }
        if (map.size() > MAX_TRACKED_CHAINS) {
            final Iterator<Map.Entry<Long, V>> fallback = map.entrySet().iterator();
            while (fallback.hasNext() && map.size() > MAX_TRACKED_CHAINS) {
                final long cid = fallback.next().getKey().longValue();
                if (cid != protectedChainId) {
                    fallback.remove();
                }
            }
        }
    }

    public int trackedChainCount() {
        synchronized (this.singleWriterGuard) {
            return this.ticketsByChain.size();
        }
    }

    public int trackedRetryCount() {
        synchronized (this.singleWriterGuard) {
            return this.retryCounts.size();
        }
    }

    public long woundsIssued() {
        return this.woundsIssued.sum();
    }

    public long capOverflows() {
        return this.capOverflows.sum();
    }

    public int trackedEdgeCount() {
        synchronized (this.singleWriterGuard) {
            int count = 0;
            for (final Set<Long> targets : this.outgoingWaitEdges.values()) {
                count += targets.size();
            }
            return count;
        }
    }
}
