package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for refault-distance adaptive ghost eviction, straight-line scan contraction,
 * cyclic base-orbit thrash elimination, bounded shadow ring, and per-dimension invalidation
 * ({@code goldleaf-ADR-047} {@code PAGER-04}, {@code PAGER-05}).
 */
final class GhostRefaultDistancePolicyTest {

    @Test
    void straightLineElytraScanContractsEffectiveEvictMarginToOne() {
        final GhostViewRingTracker.Config cfg = new GhostViewRingTracker.Config(true, 4, 1, 32, 0.50D);
        final GhostViewRingTracker tracker = new GhostViewRingTracker(cfg);
        assertEquals(4, tracker.effectiveEvictMargin());

        // Straight-line travel: direct-streamed chunks never falsely register refaults
        for (int step = 0; step < 64; step++) {
            final long chunkKey = ((long) step) & 0xFFFF_FFFFL;
            tracker.markDirectStreamedGhosted(chunkKey, step * 31L);
            tracker.onChunkTravelStep(10, 0.45D);
        }

        assertEquals(0L, tracker.currentEvictSeq(), "Direct-streamed chunks must not advance evictSeq");
        assertEquals(0L, tracker.refaultHitCount(), "Fresh straight-line flight must record zero refault hits");
        assertEquals(1, tracker.effectiveEvictMargin(), "Straight-line scan must contract effectiveEvictMargin to 1");
    }

    @Test
    void baseOrbitingLoopExpandsMarginAndCutsDiskRecallsOver80Percent() {
        final int simRadius = 4;
        final int maxMargin = 6;
        final int orbitChunks = 12;

        // Baseline: static margin=1 evicts chunks at distance 6 on every half-orbit
        int staticRecalls = 0;
        for (int lap = 0; lap < 20; lap++) {
            for (int c = 0; c < orbitChunks; c++) {
                // Static margin=1 always evicts & recalls chunks at orbit distance 6
                staticRecalls++;
            }
        }

        // Adaptive refault-distance tracker expands effectiveEvictMargin to cover orbit distance 6
        final GhostViewRingTracker.Config cfg = new GhostViewRingTracker.Config(true, 1, 1, 32, 0.50D);
        final GhostViewRingTracker adaptive = new GhostViewRingTracker(cfg);
        int adaptiveRecalls = 0;
        for (int lap = 0; lap < 20; lap++) {
            for (int c = 0; c < orbitChunks; c++) {
                final int orbitDist = simRadius + 2; // distance 6 -> evicted when margin=1, kept when margin>=2
                if (orbitDist > simRadius + adaptive.effectiveEvictMargin()) {
                    adaptive.markGhosted(c, 1000L + c, true);
                    final int activeSet = (2 * (simRadius + adaptive.effectiveEvictMargin()) + 1)
                        * (2 * (simRadius + adaptive.effectiveEvictMargin()) + 1);
                    adaptive.pollRecallDigest(c, activeSet, maxMargin, 0.55D);
                    adaptiveRecalls++;
                }
            }
        }

        assertTrue(adaptive.effectiveEvictMargin() >= 2, "Orbit refaults must expand effectiveEvictMargin");
        assertTrue(adaptive.refaultHitCount() > 0L);
        final double reduction = 1.0D - ((double) adaptiveRecalls / (double) staticRecalls);
        assertTrue(
            reduction > 0.80D,
            "Adaptive refault policy must cut orbit disk recalls by >80%, observed " + (reduction * 100.0D) + "%"
        );
    }

    @Test
    void boundedShadowRingDetectsBeyondVisualRefaultAndDimensionsNeverCollide() {
        final GhostViewRingTracker.Config cfg = new GhostViewRingTracker.Config(true, 2, 1, 32, 0.50D);
        final GhostChunkInvalidationRegistry overworld = GhostChunkInvalidationRegistry.forDimension("minecraft:overworld-test-adr047");
        final GhostChunkInvalidationRegistry nether = GhostChunkInvalidationRegistry.forDimension("minecraft:the_nether-test-adr047");
        try {
            final GhostViewRingTracker owTracker = new GhostViewRingTracker(cfg, overworld, 101L);
            final GhostViewRingTracker netherTracker = new GhostViewRingTracker(cfg, nether, 102L);

            // Identical chunkKey (0, 0) across two dimensions
            owTracker.markGhosted(0L, 111L, true);
            netherTracker.markGhosted(0L, 222L, true);

            // Mutate only Overworld (0, 0) -> Nether viewer must stay clean (PAGER-05)
            overworld.onChunkMutated(0L);
            assertTrue(owTracker.isInvalidated(0L));
            assertFalse(netherTracker.isInvalidated(0L));

            // Push > SHADOW_RING_CAPACITY chunks out of visual view -> shadow ring stays bounded at SHADOW_RING_CAPACITY
            final int totalEvicted = GhostViewRingTracker.SHADOW_RING_CAPACITY + 64;
            for (int i = 1; i <= totalEvicted; i++) {
                owTracker.markGhosted(i, 500L + i, true);
                assertTrue(owTracker.onLeaveBroadcastView(i));
            }
            assertEquals(GhostViewRingTracker.SHADOW_RING_CAPACITY, owTracker.shadowRingCount());
            // Recent beyond-visual chunk registers shadow refault check
            assertTrue(owTracker.recordShadowRefaultCheck((long) totalEvicted, 256, 6, 0.40D));
            assertTrue(owTracker.refaultHitCount() >= 1L);
        } finally {
            GhostChunkInvalidationRegistry.removeDimension("minecraft:overworld-test-adr047");
            GhostChunkInvalidationRegistry.removeDimension("minecraft:the_nether-test-adr047");
        }
    }

    @Test
    void expanded2048ShadowRingDetects300ChunkPatrolOrbitRefaultsAndHandlesWraparound() {
        assertEquals(2048, GhostViewRingTracker.SHADOW_RING_CAPACITY);
        final GhostViewRingTracker.Config cfg = new GhostViewRingTracker.Config(true, 2, 1, 32, 0.50D);
        final GhostViewRingTracker tracker = new GhostViewRingTracker(cfg);

        // 300-chunk patrol orbit leaves visual view (previously overflowed 256-slot shadow ring)
        for (int i = 0; i < 300; i++) {
            final long key = (i == 0) ? Long.MIN_VALUE : (long) i;
            tracker.markGhosted(key, 1000L + i, true);
            assertTrue(tracker.onLeaveBroadcastView(key));
        }

        // Revisiting oldest chunks (including sentinel-valued key Long.MIN_VALUE) detects refaults and expands margin > 2
        int detected = 0;
        for (int i = 0; i < 44; i++) {
            final long key = (i == 0) ? Long.MIN_VALUE : (long) i;
            if (tracker.recordShadowRefaultCheck(key, 512, 10, 0.40D)) {
                detected++;
            }
        }
        assertEquals(44, detected, "All 44 oldest chunks of a 300-chunk patrol orbit must register shadow refaults");
        assertTrue(tracker.effectiveEvictMargin() > 2, "Detected patrol refaults must expand evict margin > 2");

        // Full ring wraparound + duplicate key overwrites maintain exact O(1) index consistency
        for (int i = 1; i <= 5_000; i++) {
            final long key = i % 3_000;
            tracker.markGhosted(key, 2000L + i, true);
            assertTrue(tracker.onLeaveBroadcastView(key));
        }
        assertEquals(GhostViewRingTracker.SHADOW_RING_CAPACITY, tracker.shadowRingCount());
        assertTrue(tracker.recordShadowRefaultCheck(5_000L % 3_000L, 4096, 10, 0.40D));
        // Second lookup of the same removed key must miss cleanly
        assertFalse(tracker.recordShadowRefaultCheck(5_000L % 3_000L, 4096, 10, 0.40D));
    }

    @Test
    void evictionBudgetScalingAndShouldEvictOrRecallExactBoundaries() {
        final GhostViewRingTracker.Config cfg = new GhostViewRingTracker.Config(true, 2, 1, 32, 0.60D);
        // effectiveMaxEvictionsPerTick tiers: <0.80 -> 1x (32), [0.80,0.88) -> 4x (128), >=0.88 -> 8x (256), NaN -> 1x
        assertEquals(32, GhostViewRingTracker.effectiveMaxEvictionsPerTick(cfg, 0.79D));
        assertEquals(32, GhostViewRingTracker.effectiveMaxEvictionsPerTick(cfg, Double.NaN));
        assertEquals(128, GhostViewRingTracker.effectiveMaxEvictionsPerTick(cfg, 0.80D));
        assertEquals(128, GhostViewRingTracker.effectiveMaxEvictionsPerTick(cfg, 0.87D));
        assertEquals(256, GhostViewRingTracker.effectiveMaxEvictionsPerTick(cfg, 0.88D));

        final GhostViewRingTracker disabled = new GhostViewRingTracker(new GhostViewRingTracker.Config(false, 2, 1, 32, 0.60D));
        assertFalse(disabled.shouldEvictToGhost(10, 0, 4, 0.90D, false, false, 0));

        final GhostViewRingTracker tracker = new GhostViewRingTracker(cfg);
        // Non-player tickets, unsaved, over-budget, negative count, or inside rEvict (4 + 2 = 6) refuse eviction
        assertFalse(tracker.shouldEvictToGhost(7, 0, 4, 0.70D, true, false, 0));
        assertFalse(tracker.shouldEvictToGhost(7, 0, 4, 0.70D, false, true, 0));
        assertFalse(tracker.shouldEvictToGhost(7, 0, 4, 0.70D, false, false, -1));
        assertFalse(tracker.shouldEvictToGhost(7, 0, 4, 0.70D, false, false, 32));
        assertFalse(tracker.shouldEvictToGhost(6, 0, 4, 0.70D, false, false, 0));
        assertFalse(tracker.shouldEvictToGhost(7, 0, 4, 0.59D, false, false, 0));
        // Exact boundary: distance = 7 (> 6), heap = 0.60 (>= trigger) evicts; fresh untouched outer evicts even at low heap
        assertTrue(tracker.shouldEvictToGhost(7, 0, 4, 0.60D, false, false, 0));
        assertTrue(tracker.shouldEvictToGhost(7, 0, 4, 0.20D, false, true, true, 0));

        // Recall boundaries: inside rRecall (4 + 2 - 1 = 5) always recalls; at rEvict (6) recalls only when movingFast forward
        assertTrue(tracker.shouldRecallFromGhost(5, 0, 4, 0.0D, 0.0D, false));
        assertFalse(tracker.shouldRecallFromGhost(6, 0, 4, 1.0D, 0.0D, false));
        assertTrue(tracker.shouldRecallFromGhost(6, 0, 4, 1.0D, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(6, 0, 4, -1.0D, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(6, 0, 4, Double.NaN, 0.0D, true));
        assertFalse(tracker.shouldRecallFromGhost(7, 0, 4, 1.0D, 0.0D, true));

        // Critical heap (>= 0.88) forces effectiveEvictMargin down to 1 on refault evaluation
        final GhostViewRingTracker critical = new GhostViewRingTracker(new GhostViewRingTracker.Config(true, 4, 1, 32, 0.50D));
        critical.markGhosted(99L, 1234L, true);
        critical.pollRecallDigest(99L, 64, 8, 0.90D);
        assertEquals(1, critical.effectiveEvictMargin());
    }
}
