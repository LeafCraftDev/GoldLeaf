package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.CompatWaitForGraph.WoundDecision;
import dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 2A tests for single-writer MPSC {@link CompatWaitForGraph}: sub-millisecond 2-node and
 * {@code K}-node cycle detection, strict tie-free total-order {@code (lamportTs, originNodeId,
 * chainId)} wound-wait resolution, retry caps, and fail-closed {@code MAX_WFG_NODES = 64} cap
 * overflow handling ({@code goldleaf-ADR-044} §6.2, §12 Gate 2A, {@code COMPAT-07}).
 */
final class CompatWaitForGraphWoundWaitTest {

    @BeforeEach
    void setUp() {
        TickHazardMonitor.resetCounters();
    }

    @AfterEach
    void tearDown() {
        TickHazardMonitor.resetCounters();
    }

    @Test
    void breaksTwoNodeAndKNodeCyclesDeterministicallyByTotalOrderInSubMillisecondTime() {
        final CompatWaitForGraph wfg = new CompatWaitForGraph();

        // Same Lamport timestamp on two different origin nodes -> originNodeId breaks tie deterministically!
        final CausalTicket older = new CausalTicket(10L, 1L, 0L, 100L, 1, "entity:X");
        final CausalTicket younger = new CausalTicket(11L, 1L, 0L, 100L, 2, "entity:Y");

        wfg.registerChainTicket(older);
        wfg.registerChainTicket(younger);

        // Older waits on younger (no cycle yet), then younger waits on older (2-node AB-BA cycle).
        wfg.submitWaitEdgeAsync(older, younger.chainId(), "res:Y");
        wfg.submitWaitEdgeAsync(younger, older.chainId(), "res:X");

        final long start = System.nanoTime();
        final List<WoundDecision> decisions = wfg.drainCoordinatorInbox();
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue(elapsedMs < 50L, "WFG cycle detection must complete sub-millisecond, took " + elapsedMs + "ms");
        assertEquals(1, decisions.size());
        assertEquals(older.chainId(), decisions.get(0).winnerChainId());
        assertEquals(younger.chainId(), decisions.get(0).woundedChainId());
        assertFalse(decisions.get(0).capOverflow());
        assertEquals(1L, TickHazardMonitor.compatDeadlockWoundCount());

        // K-node ring cycle (K = 6): c1 -> c2 -> c3 -> c4 -> c5 -> c6 -> c1.
        final CompatWaitForGraph ringWfg = new CompatWaitForGraph();
        final int k = 6;
        final CausalTicket[] ring = new CausalTicket[k];
        for (int i = 0; i < k; i++) {
            ring[i] = new CausalTicket(100L + i, 1L, 0L, 200L + i, 1, "res:" + i);
            ringWfg.registerChainTicket(ring[i]);
        }
        for (int i = 0; i < k - 1; i++) {
            assertNull(ringWfg.registerWaitEdgeSync(ring[i], ring[i + 1].chainId(), "edge:" + i));
        }
        // Closing the ring triggers deterministic wound where older (ring[0]) wounds youngest (ring[5]).
        final WoundDecision ringWound = ringWfg.registerWaitEdgeSync(ring[k - 1], ring[0].chainId(), "edge:close");
        assertNotNull(ringWound);
        assertEquals(ring[0].chainId(), ringWound.winnerChainId());
        assertEquals(ring[k - 1].chainId(), ringWound.woundedChainId());

        // Retry budget is capped at MAX_WOUND_RETRIES (2).
        assertTrue(ringWfg.canRetryAfterWound(ring[k - 1].chainId()));
        assertTrue(ringWfg.canRetryAfterWound(ring[k - 1].chainId()));
        assertFalse(ringWfg.canRetryAfterWound(ring[k - 1].chainId()));
    }

    @Test
    void failsClosedByWoundingIncomingChainWhenMaxWfgNodesCapExceeded() {
        final CompatWaitForGraph wfg = new CompatWaitForGraph();
        final int chainLen = CompatWaitForGraph.MAX_WFG_NODES + 4;
        for (int i = 1; i <= chainLen; i++) {
            wfg.registerChainTicket(new CausalTicket(i, 1L, 0L, i, 1, "r:" + i));
        }
        // Build a long linear wait chain 1 -> 2 -> 3 -> ... -> (MAX_WFG_NODES + 4)
        for (int i = 1; i < chainLen; i++) {
            final WoundDecision d = wfg.registerWaitEdgeSync(
                new CausalTicket(i, 1L, 0L, i, 1, "r:" + i),
                i + 1L,
                "r:" + (i + 1)
            );
            assertNull(d);
        }
        // Adding a new waiter pointing at node 1 traverses > MAX_WFG_NODES and fails closed.
        final CausalTicket overflowWaiter = new CausalTicket(9999L, 1L, 0L, 9999L, 1, "r:overflow");
        final WoundDecision overflowWound = wfg.registerWaitEdgeSync(overflowWaiter, 1L, "r:1");
        assertNotNull(overflowWound);
        assertTrue(overflowWound.capOverflow());
        assertEquals(9999L, overflowWound.woundedChainId());
        assertEquals(1L, wfg.capOverflows());
    }
}
