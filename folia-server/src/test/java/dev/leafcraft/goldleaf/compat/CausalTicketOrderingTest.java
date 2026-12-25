package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.CausalTicketOrderingQueue.FailReason;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Gate 2A tests for {@link CausalTicketOrderingQueue}: 100% FIFO causal order across 10,000
 * multi-region hops and out-of-order arrivals with zero unrelated-key stalls, explicit predecessor
 * retirement fail-closed ({@code S-004}), and {@code CAUSAL_REORDER_MAX_MS = 250} timeout eviction
 * ({@code goldleaf-ADR-044} §6.1, §12 Gate 2A, {@code COMPAT-06}).
 */
final class CausalTicketOrderingTest {

    @Test
    void enforcesStrictFifoCausalOrderAcross10000OutOfOrderMultiRegionHopsWithoutUnrelatedStalls() {
        final AtomicLong fakeNow = new AtomicLong(1_000L);
        final CausalTicketOrderingQueue<Integer> queue =
            new CausalTicketOrderingQueue<>(fakeNow::get, CausalTicketOrderingQueue.CAUSAL_REORDER_MAX_MS);
        final CausalTicket.Clock clock = new CausalTicket.Clock(1);

        final int chainCount = 1_000;
        final int hopsPerChain = 10; // 10,000 total tickets
        final List<CausalTicket> allTickets = new ArrayList<>(chainCount * hopsPerChain);
        for (int c = 0; c < chainCount; c++) {
            CausalTicket cur = clock.newRoot("entity:" + c);
            allTickets.add(cur);
            for (int h = 1; h < hopsPerChain; h++) {
                cur = clock.nextInChain(cur, "region:" + ((c + h) % 16));
                allTickets.add(cur);
            }
        }

        // Reverse within each chain so successors arrive before predecessors across region transfers.
        final List<CausalTicket> scrambled = new ArrayList<>(allTickets);
        Collections.reverse(scrambled);

        for (final CausalTicket t : scrambled) {
            queue.enqueue(t, (int) t.chainSeq(), null);
        }

        final Map<Long, List<Integer>> observedOrder = new ConcurrentHashMap<>();
        int totalExecuted = 0;
        int drained;
        while ((drained = queue.drainAndExecute(512, item ->
            observedOrder.computeIfAbsent(item.ticket().chainId(), ignored -> new ArrayList<>()).add(item.payload())
        )) > 0) {
            totalExecuted += drained;
        }

        assertEquals(chainCount * hopsPerChain, totalExecuted);
        assertEquals(chainCount, observedOrder.size());
        final List<Integer> expected = List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        for (final List<Integer> seqs : observedOrder.values()) {
            assertEquals(expected, seqs, "Every chain must execute in exact monotonic 1..10 causal order");
        }
        assertTrue(queue.reorderedCount() > 0L);
    }

    @Test
    void unrelatedAffinityKeysProceedImmediatelyAndOrphanedOrRetiredChainsFailClosed() {
        final AtomicLong fakeNow = new AtomicLong(5_000L);
        final CausalTicketOrderingQueue<String> queue =
            new CausalTicketOrderingQueue<>(fakeNow::get, CausalTicketOrderingQueue.CAUSAL_REORDER_MAX_MS);
        final CausalTicket.Clock clock = new CausalTicket.Clock(2);

        // Chain A has missing seq 1 (waiting on orphaned predecessor)
        final CausalTicket a1 = clock.newRoot("player:A");
        final CausalTicket a2 = clock.nextInChain(a1, "player:A");
        final List<FailReason> aFailures = new ArrayList<>();
        queue.enqueue(a2, "A2", aFailures::add);

        // Unrelated Chain B executes immediately with zero stall from Chain A!
        final CausalTicket b1 = clock.newRoot("player:B");
        final List<String> ran = new ArrayList<>();
        queue.enqueue(b1, "B1", null);
        assertEquals(1, queue.drainAndExecute(16, item -> ran.add(item.payload())));
        assertEquals(List.of("B1"), ran);

        // Advance clock past CAUSAL_REORDER_MAX_MS (250 ms) -> orphaned A2 fails closed.
        fakeNow.addAndGet(CausalTicketOrderingQueue.CAUSAL_REORDER_MAX_MS + 1L);
        assertEquals(1, queue.sweepHoldbackTimeouts());
        assertEquals(List.of(FailReason.HOLDBACK_TIMEOUT), aFailures);

        // Explicit predecessor retirement fails closed dependent tickets immediately (S-004).
        final CausalTicket c1 = clock.newRoot("player:C");
        final CausalTicket c2 = clock.nextInChain(c1, "player:C");
        final List<FailReason> cFailures = new ArrayList<>();
        queue.enqueue(c2, "C2", cFailures::add);
        assertEquals(1, queue.failChain(c1.chainId(), FailReason.PREDECESSOR_RETIRED));
        assertEquals(List.of(FailReason.PREDECESSOR_RETIRED), cFailures);
    }

    @Test
    void holdbackTimeout260msPreservesFutureEnqueuesAndExercisesPromotionExceptionAndIdleCleanup() {
        assertThrows(IllegalArgumentException.class, () -> new CausalTicketOrderingQueue<String>(System::currentTimeMillis, 0L));
        assertThrows(IllegalArgumentException.class, () -> new CausalTicketOrderingQueue<String>(System::currentTimeMillis, -10L));

        final AtomicLong fakeNow = new AtomicLong(10_000L);
        final CausalTicketOrderingQueue<String> queue =
            new CausalTicketOrderingQueue<>(fakeNow::get, CausalTicketOrderingQueue.CAUSAL_REORDER_MAX_MS);
        final CausalTicket.Clock clock = new CausalTicket.Clock(3);

        assertTrue(queue.pollReady(0).isEmpty());

        // Bucket 3 invariant: 260ms holdback timeout fails only timed-out pending item while chain accepts future enqueues
        final CausalTicket t1 = clock.newRoot("entity:holdback");
        final CausalTicket t2 = clock.nextInChain(t1, "entity:holdback");
        final List<FailReason> t2Fail = new ArrayList<>();
        assertTrue(queue.enqueue(t2, "T2", t2Fail::add));
        assertEquals(0, queue.readySize());
        assertEquals(1, queue.activeChainCount());

        // At 249ms (< 250ms), item is NOT yet timed out
        fakeNow.addAndGet(249L);
        assertEquals(0, queue.sweepHoldbackTimeouts());
        assertTrue(t2Fail.isEmpty());

        // At 260ms (>= 250ms), only T2 times out; subsequent root/ready enqueue on same chain still succeeds!
        fakeNow.addAndGet(11L);
        assertEquals(1, queue.sweepHoldbackTimeouts());
        assertEquals(List.of(FailReason.HOLDBACK_TIMEOUT), t2Fail);
        assertEquals(1L, queue.failedClosedCount());

        assertTrue(queue.enqueue(t1, "T1", null), "Holdback timeout must NOT permanently kill future enqueues on chain");
        assertEquals(1, queue.readySize());
        final List<String> ran = new ArrayList<>();
        assertEquals(1, queue.drainAndExecute(8, item -> ran.add(item.payload())));
        assertEquals(List.of("T1"), ran);
        assertEquals(1L, queue.executedCount());
        assertEquals(2L, queue.enqueuedCount());

        // Out-of-order successor followed by explicit markCompleted promotes strictly via promoteReadyForChain
        final CausalTicket t3 = clock.nextInChain(t2, "entity:holdback");
        assertTrue(queue.enqueue(t3, "T3", null));
        assertEquals(0, queue.readySize());
        queue.markCompleted(t2);
        assertEquals(1, queue.readySize());
        assertEquals(1, queue.drainAndExecute(8, item -> ran.add(item.payload())));
        assertEquals(List.of("T1", "T3"), ran);

        // Uncaught exception in drainAndExecute fails chain closed (PREDECESSOR_FAILED) and rejects subsequent enqueues
        final CausalTicket e1 = clock.newRoot("entity:err");
        final CausalTicket e2 = clock.nextInChain(e1, "entity:err");
        final List<FailReason> e2Fail = new ArrayList<>();
        assertTrue(queue.enqueue(e2, "E2", e2Fail::add));
        assertTrue(queue.enqueue(e1, "E1", null));
        assertThrows(IllegalStateException.class, () -> queue.drainAndExecute(8, item -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals(List.of(FailReason.PREDECESSOR_FAILED), e2Fail);

        final List<FailReason> e3Fail = new ArrayList<>();
        final CausalTicket e3 = clock.nextInChain(e2, "entity:err");
        assertFalse(queue.enqueue(e3, "E3", e3Fail::add));
        assertEquals(List.of(FailReason.PREDECESSOR_FAILED), e3Fail);

        // Idle chain eviction removes empty chains past holdbackTimeoutMs * 8L
        fakeNow.addAndGet(CausalTicketOrderingQueue.CAUSAL_REORDER_MAX_MS * 8L + 1L);
        assertEquals(0, queue.sweepHoldbackTimeouts());
        assertEquals(0, queue.activeChainCount());
    }
}
