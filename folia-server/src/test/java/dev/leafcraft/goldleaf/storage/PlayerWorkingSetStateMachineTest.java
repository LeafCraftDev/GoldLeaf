package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.storage.PlayerWorkingSetStateMachine.ClientMirrorState;
import dev.leafcraft.goldleaf.storage.PlayerWorkingSetStateMachine.Event;
import dev.leafcraft.goldleaf.storage.PlayerWorkingSetStateMachine.ServerResidencyState;
import dev.leafcraft.goldleaf.storage.PlayerWorkingSetStateMachine.TransitionResult;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive Gate 1A property test for {@link PlayerWorkingSetStateMachine}
 * ({@code goldleaf-ADR-047} {@code PAGER-01}, {@code PAGER-02}, {@code PAGER-06}).
 */
final class PlayerWorkingSetStateMachineTest {

    @Test
    void exhaustiveStateMatrixPreservesClientForgetAndSessionFenceInvariants() {
        final long validDigest = 0L; // 0L is a valid SplitMix64 digest (PAGER-02)
        for (final ServerResidencyState s : ServerResidencyState.values()) {
            for (final ClientMirrorState c : ClientMirrorState.values()) {
                final byte packed = PlayerWorkingSetStateMachine.pack(s, c);
                assertEquals(s, PlayerWorkingSetStateMachine.serverState(packed));
                assertEquals(c, PlayerWorkingSetStateMachine.clientState(packed));

                for (final Event ev : Event.values()) {
                    // Valid session transition
                    final TransitionResult res = PlayerWorkingSetStateMachine.evaluatePure(
                        packed,
                        ev,
                        true,
                        validDigest,
                        validDigest
                    );
                    if (ev != Event.DIRECT_LCA_FAILED) {
                        final boolean expectedForget =
                            (c != ClientMirrorState.NOT_SENT) && (res.afterClient() == ClientMirrorState.NOT_SENT);
                        assertEquals(
                            expectedForget,
                            res.emitForgetPacket(),
                            "Client-Forget invariant violated for (" + s + ", " + c + ") + " + ev
                        );
                    }
                    if (ev == Event.LEAVE_SIM_RING_TO_GHOST) {
                        assertFalse(res.emitForgetPacket(), "Server eviction to ghost must never emit forget packet");
                    }
                    if (res.skipResend()) {
                        assertEquals(ClientMirrorState.CLIENT_CLEAN, c, "Resend skip requires CLIENT_CLEAN");
                        assertFalse(res.scheduleFreshSend(), "Cannot simultaneously skip resend and schedule fresh send");
                    }

                    // Stale session transition
                    final TransitionResult stale = PlayerWorkingSetStateMachine.evaluatePure(
                        packed,
                        ev,
                        false,
                        validDigest,
                        validDigest
                    );
                    if (ev == Event.DIRECT_LCA_SENT
                        || ev == Event.DIRECT_LCA_FAILED
                        || ev == Event.RECALL_OR_GEN_COMPLETE
                        || ev == Event.SEND_COMPLETE) {
                        assertTrue(stale.discardedStaleSession(), "Async completion must discard stale session: " + ev);
                        assertTrue(stale.releaseInFlightResource(), "Stale async completion must release resources: " + ev);
                        assertEquals(packed, stale.after(), "Stale async completion must not mutate state");
                    }
                }
            }
        }
    }

    @Test
    void cleanGhostRecallSkipsResendOnlyWhenDigestMatchesAndNotInvalidated() {
        final PlayerWorkingSetStateMachine sm = new PlayerWorkingSetStateMachine();
        final long chunkKey = 42L;
        final long gen = sm.currentSessionGen();

        // Direct .lca stream -> GHOST_DIGEST + CLIENT_CLEAN with valid 0L digest
        sm.apply(chunkKey, Event.ENTER_VISUAL_DIRECT_LCA, gen, GhostViewRingTracker.INVALIDATED_OR_ABSENT, 0L);
        sm.apply(chunkKey, Event.DIRECT_LCA_SENT, gen, GhostViewRingTracker.INVALIDATED_OR_ABSENT, 0L);
        assertEquals(ServerResidencyState.GHOST_DIGEST, PlayerWorkingSetStateMachine.serverState(sm.stateOf(chunkKey)));
        assertEquals(ClientMirrorState.CLIENT_CLEAN, PlayerWorkingSetStateMachine.clientState(sm.stateOf(chunkKey)));

        // Recall with matching 0L digest -> skips resend
        sm.apply(chunkKey, Event.ENTER_SIM_RING, gen, GhostViewRingTracker.INVALIDATED_OR_ABSENT, 0L);
        final TransitionResult cleanRecall = sm.apply(chunkKey, Event.RECALL_OR_GEN_COMPLETE, gen, 0L, 0L);
        assertTrue(cleanRecall.skipResend(), "0L is a valid digest and must skip resend on match");
        assertFalse(cleanRecall.scheduleFreshSend());
        assertEquals(ServerResidencyState.SIM_TICKING, cleanRecall.afterServer());

        // Evict back to ghost -> mutate -> recall must force fresh send
        final TransitionResult evict = sm.apply(chunkKey, Event.LEAVE_SIM_RING_TO_GHOST, gen, 0L, 0L);
        assertTrue(evict.releasePlayerSimTicket());
        assertFalse(evict.emitForgetPacket());

        sm.apply(chunkKey, Event.CHUNK_MUTATED_INVALIDATE, gen, 0L, 999L);
        assertEquals(ClientMirrorState.CLIENT_DIRTY, PlayerWorkingSetStateMachine.clientState(sm.stateOf(chunkKey)));

        sm.apply(chunkKey, Event.ENTER_SIM_RING, gen, GhostViewRingTracker.INVALIDATED_SENTINEL, 999L);
        final TransitionResult dirtyRecall = sm.apply(
            chunkKey,
            Event.RECALL_OR_GEN_COMPLETE,
            gen,
            GhostViewRingTracker.INVALIDATED_SENTINEL,
            999L
        );
        assertFalse(dirtyRecall.skipResend());
        assertTrue(dirtyRecall.scheduleFreshSend());
        assertEquals(ClientMirrorState.SEND_INFLIGHT, dirtyRecall.afterClient());

        // Leave visual ring emits exactly one forget packet; second leave emits none
        final TransitionResult leave1 = sm.apply(chunkKey, Event.LEAVE_VISUAL_RING, gen, 0L, 0L);
        assertTrue(leave1.emitForgetPacket());
        assertEquals(0, sm.trackedCount());

        final TransitionResult leave2 = sm.apply(chunkKey, Event.LEAVE_VISUAL_RING, gen, 0L, 0L);
        assertFalse(leave2.emitForgetPacket());
    }

    @Test
    void regionTransferPreservesCleanOverlapChunksAndLiveLeasePrecedence() {
        final PlayerWorkingSetStateMachine src = new PlayerWorkingSetStateMachine();
        final PlayerWorkingSetStateMachine dst = new PlayerWorkingSetStateMachine();
        final long gen = src.currentSessionGen();

        // Live-chunk precedence transitions to FULL_COLD + SEND_INFLIGHT without reading .lca disk
        final TransitionResult liveLease = src.apply(10L, Event.ENTER_VISUAL_LIVE_LEASE, gen, 0L, 0L);
        assertEquals(ServerResidencyState.FULL_COLD, liveLease.afterServer());
        assertEquals(ClientMirrorState.SEND_INFLIGHT, liveLease.afterClient());
        assertTrue(liveLease.scheduleFreshSend());
        src.apply(10L, Event.SEND_COMPLETE, gen, 0L, 12345L);
        src.recordServerChunkSent(20L, ServerResidencyState.SIM_TICKING, 77777L);

        final int moved = src.transferPreservedTo(dst, key -> key == 10L || key == 20L);
        assertEquals(2, moved);
        assertEquals(ClientMirrorState.CLIENT_CLEAN, PlayerWorkingSetStateMachine.clientState(dst.stateOf(10L)));
        assertEquals(12345L, dst.clientDigestOf(10L));
        assertEquals(77777L, dst.clientDigestOf(20L));
        assertEquals(2, src.clearAll());
        assertEquals(gen + 1L, src.currentSessionGen());
    }
}
