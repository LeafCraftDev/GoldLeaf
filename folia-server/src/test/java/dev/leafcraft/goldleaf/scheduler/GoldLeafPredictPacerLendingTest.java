package dev.leafcraft.goldleaf.scheduler;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for {@link GoldLeafPredictPacer} elastic idle-{@code CHUNK_GEN_DISPATCH} headroom
 * lending, immediate zero-debt reclamation, and borrowing-lane-only AIMD breach attribution
 * ({@code goldleaf-ADR-027} §2.1).
 */
class GoldLeafPredictPacerLendingTest {

    @Test
    void testIdleChunkGenLendsHeadroomAfterQuietWindow() {
        final GoldLeafPredictPacer.LendingPolicy policy = new GoldLeafPredictPacer.LendingPolicy(
            true,
            TimeUnit.MILLISECONDS.toNanos(250L),
            50
        );
        final GoldLeafPredictPacer pacer = new GoldLeafPredictPacer(policy);
        final long t0 = TimeUnit.SECONDS.toNanos(10L);

        // Prime CHUNK_GEN_DISPATCH and mark it active at t0
        final long chunkGenBudget = pacer.evaluateLaneBudgetNanos(
            GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, 20.0, 40.0, 0L, false, t0
        );
        pacer.recordLaneActivity(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, t0);
        assertFalse(pacer.isChunkGenQuiescent(t0 + TimeUnit.MILLISECONDS.toNanos(100L)));

        // Within quiet window: zero lending
        final long lcaActiveBudget = pacer.evaluateLaneBudgetNanos(
            GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO, 20.0, 40.0, 0L, false, t0 + TimeUnit.MILLISECONDS.toNanos(100L)
        );
        assertEquals(0L, pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO));

        // After quiet window: OFF_TICK_LCA_IO and PACKET_FLUSH both borrow up to 50% combined
        final long tQuiet = t0 + TimeUnit.MILLISECONDS.toNanos(300L);
        assertTrue(pacer.isChunkGenQuiescent(tQuiet));

        final long lcaQuietBudget = pacer.evaluateLaneBudgetNanos(
            GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO, 20.0, 40.0, 0L, false, tQuiet
        );
        final long pktQuietBudget = pacer.evaluateLaneBudgetNanos(
            GoldLeafPredictPacer.WorkLane.PACKET_FLUSH, 20.0, 40.0, 0L, false, tQuiet
        );
        pacer.evaluateLaneBudgetNanos(
            GoldLeafPredictPacer.WorkLane.SHARD_MIGRATION, 20.0, 40.0, 0L, false, tQuiet
        );

        final long lentLca = pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO);
        final long lentPkt = pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.PACKET_FLUSH);
        final long maxAllowedTotal = (chunkGenBudget * 50L) / 100L;

        assertTrue(lentLca > 0L, "OFF_TICK_LCA_IO must borrow idle chunk-gen headroom");
        assertTrue(lentPkt > 0L, "PACKET_FLUSH must borrow idle chunk-gen headroom");
        assertTrue(lentLca + lentPkt <= maxAllowedTotal, "Combined lent headroom must not exceed pacer-max-lend-pct");
        assertTrue(lcaQuietBudget > lcaActiveBudget, "Effective OFF_TICK_LCA_IO budget must increase when borrowing");
        assertTrue(pktQuietBudget > Math.round(pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.PACKET_FLUSH) * 1_000_000.0));
        assertEquals(0L, pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.SHARD_MIGRATION));
    }

    @Test
    void testImmediateZeroDebtReclaimOnChunkGenActivity() {
        final GoldLeafPredictPacer.LendingPolicy policy = new GoldLeafPredictPacer.LendingPolicy(
            true,
            TimeUnit.MILLISECONDS.toNanos(100L),
            60
        );
        final GoldLeafPredictPacer pacer = new GoldLeafPredictPacer(policy);
        final long t0 = TimeUnit.SECONDS.toNanos(20L);

        pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, 20.0, 40.0, 0L, false, t0);
        final double chunkGenBefore = pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH);

        pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO, 20.0, 40.0, 0L, false, t0);
        pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.PACKET_FLUSH, 20.0, 40.0, 0L, false, t0);
        assertTrue(pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO) > 0L);
        assertTrue(pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.PACKET_FLUSH) > 0L);

        // Resuming CHUNK_GEN_DISPATCH via chargeWork immediately reclaims all lent headroom with zero debt
        final long tResume = t0 + TimeUnit.MILLISECONDS.toNanos(50L);
        assertTrue(pacer.chargeWork(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, 500_000L, tResume));
        assertEquals(0L, pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO));
        assertEquals(0L, pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.PACKET_FLUSH));
        assertFalse(pacer.isChunkGenQuiescent(tResume));
        assertEquals(chunkGenBefore, pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH), 1e-9);
    }

    @Test
    void testBorrowingLaneBreachDoesNotPenalizeChunkGen() {
        final GoldLeafPredictPacer.LendingPolicy policy = new GoldLeafPredictPacer.LendingPolicy(
            true,
            TimeUnit.MILLISECONDS.toNanos(100L),
            50
        );
        final GoldLeafPredictPacer pacer = new GoldLeafPredictPacer(policy);
        final long t0 = TimeUnit.SECONDS.toNanos(30L);

        pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, 20.0, 40.0, 0L, false, t0);
        final double chunkGenBefore = pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH);

        pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO, 20.0, 40.0, 0L, false, t0);
        final double lcaBefore = pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO);
        assertTrue(pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO) > 0L);

        // MSPT breach on borrowing lane cuts OFF_TICK_LCA_IO and stops its borrowing, but leaves CHUNK_GEN_DISPATCH untouched
        final long tBreach = t0 + TimeUnit.MILLISECONDS.toNanos(50L);
        pacer.evaluateLaneBudgetNanos(
            GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO, 65.0, 40.0, TimeUnit.MILLISECONDS.toNanos(50L), false, tBreach
        );
        assertEquals(0L, pacer.currentLentBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO));
        assertTrue(
            pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO) < lcaBefore,
            "Borrowing lane AIMD must absorb the MSPT breach"
        );
        assertEquals(
            chunkGenBefore,
            pacer.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH),
            1e-9,
            "CHUNK_GEN_DISPATCH ceiling must not be penalized by a borrower's breach"
        );
    }

    @Test
    void testRegionLocalPacersIsolateHealthyRegionsFromSpikingPeerAndResetCleanly() {
        assertEquals(
            "goldleaf:predict_pacer",
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.PREDICT_PACER.name()
        );
        final int healthyCount = 11;
        final GoldLeafPredictPacer[] healthy = new GoldLeafPredictPacer[healthyCount];
        for (int i = 0; i < healthyCount; i++) {
            healthy[i] = new GoldLeafPredictPacer();
        }
        final GoldLeafPredictPacer spiking = new GoldLeafPredictPacer();

        long now = TimeUnit.SECONDS.toNanos(100L);
        int healthyPinnedCount = 0;
        // 60 seconds at 100ms cadence (600 evaluations): 1 region spikes to 45ms every 4s, 11 regions stay at 12ms
        for (int step = 0; step < 600; step++) {
            now += TimeUnit.MILLISECONDS.toNanos(100L);
            final double spikeMspt = (step % 40 == 0) ? 45.0D : 12.0D;
            spiking.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, spikeMspt, 40.0D, 0L, false, now);
            for (int r = 0; r < healthyCount; r++) {
                healthy[r].evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, 12.0D, 40.0D, 0L, false, now);
                if (healthy[r].currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH) < 11.99D) {
                    healthyPinnedCount++;
                }
            }
        }
        assertEquals(0, healthyPinnedCount, "Healthy region-local pacers must never be pinned by a spiking peer region");
        assertTrue(
            spiking.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH) < 12.0D,
            "Spiking region's own pacer must absorb its breaches"
        );

        // RegionLocal reset() restores full ceilings and clears lending/activity timestamps
        spiking.recordLaneActivity(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, now);
        assertFalse(spiking.isChunkGenQuiescent(now));
        spiking.reset();
        assertEquals(12.0D, spiking.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH), 1e-9D);
        assertTrue(spiking.isChunkGenQuiescent(now));
    }
}
