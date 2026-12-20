package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PlayerCrowdVisibilitySelector;
import org.junit.jupiter.api.Test;

class PlayerCrowdVisibilitySelectorTest {

    @Test
    void capsCrowdToTargetNearestWhilePreservingMeleeAndCombatPins() {
        final int total = 600;
        final double maxRangeSq = 64.0D * 64.0D;
        final double[] distSq = new double[total];
        final boolean[] pinned = new boolean[total];
        final boolean[] wasSeen = new boolean[total];
        final boolean[] selected = new boolean[total];

        // 20 melee players (<= 12b), 5 far combat-pinned players (55b), 575 crowd players spread 13..63b
        for (int i = 0; i < 20; i++) {
            distSq[i] = (double) (i % 12) * (double) (i % 12);
        }
        for (int i = 20; i < 25; i++) {
            distSq[i] = 55.0D * 55.0D;
            pinned[i] = true;
        }
        for (int i = 25; i < total; i++) {
            final double r = 13.0D + ((double) (i - 25) * 50.0D) / 575.0D;
            distSq[i] = r * r;
        }

        final int count = PlayerCrowdVisibilitySelector.selectPrimitiveRadialBuckets(
            distSq, pinned, wasSeen, total, maxRangeSq, 96, selected
        );
        assertEquals(96, count, "Selected viewers must match target cap K");

        // All melee (<= 12b) and combat-pinned players must be selected.
        for (int i = 0; i < 25; i++) {
            assertTrue(selected[i], "Pinned/melee player " + i + " must never be culled");
        }
        // Farthest unpinned crowd players must be excluded.
        for (int i = total - 50; i < total; i++) {
            assertFalse(selected[i], "Far unpinned player " + i + " should be culled under K=96");
        }
    }

    @Test
    void boundaryBucketPrefersAlreadySeenViewersToPreventFlicker() {
        final int total = 40;
        final double maxRangeSq = 64.0D * 64.0D;
        final double[] distSq = new double[total];
        final boolean[] pinned = new boolean[total];
        final boolean[] wasSeen = new boolean[total];
        final boolean[] selected = new boolean[total];

        // All 40 players sit in the same radial distance bucket (30b), 10 already seen.
        for (int i = 0; i < total; i++) {
            distSq[i] = 30.0D * 30.0D;
            wasSeen[i] = i >= 30;
        }

        final int count = PlayerCrowdVisibilitySelector.selectPrimitiveRadialBuckets(
            distSq, pinned, wasSeen, total, maxRangeSq, 12, selected
        );
        assertEquals(12, count);
        for (int i = 30; i < 40; i++) {
            assertTrue(selected[i], "Already-seen boundary viewer " + i + " must be preferred");
        }
    }

    @Test
    void hardFloorPinsNeverCulledEvenWhenPinnedExceedsTargetCap() {
        final int total = 150;
        final double maxRangeSq = 64.0D * 64.0D;
        final double[] distSq = new double[total];
        final boolean[] pinned = new boolean[total];
        final boolean[] wasSeen = new boolean[total];
        final boolean[] selected = new boolean[total];

        for (int i = 0; i < 110; i++) {
            distSq[i] = 64.0D; // 8 blocks (melee pinned)
        }
        for (int i = 110; i < total; i++) {
            distSq[i] = 40.0D * 40.0D;
        }

        final int count = PlayerCrowdVisibilitySelector.selectPrimitiveRadialBuckets(
            distSq, pinned, wasSeen, total, maxRangeSq, 96, selected
        );
        assertEquals(110, count, "All 110 melee-pinned players must survive even above K=96");
        for (int i = 0; i < 110; i++) {
            assertTrue(selected[i]);
        }
        for (int i = 110; i < total; i++) {
            assertFalse(selected[i]);
        }
    }

    @Test
    void rebalanceScheduleStaggersAcrossTicksAndTriggersImmediatelyOnOverflowOrUnderflow() {
        // Overflow above keepCap forces immediate rebalance regardless of tick phase
        assertTrue(PlayerCrowdVisibilitySelector.shouldRebalance(true, 121, 96, 120, 3L, 4));
        // Underflow below targetCap/2 forces immediate rebalance
        assertTrue(PlayerCrowdVisibilitySelector.shouldRebalance(true, 47, 96, 120, 3L, 4));
        // Null seenBits forces immediate rebalance
        assertTrue(PlayerCrowdVisibilitySelector.shouldRebalance(false, 96, 96, 120, 3L, 4));

        // Within [targetCap/2, keepCap], rebalance executes exactly once per REBALANCE_INTERVAL_TICKS
        int hits = 0;
        for (long t = 0; t < PlayerCrowdVisibilitySelector.REBALANCE_INTERVAL_TICKS; t++) {
            if (PlayerCrowdVisibilitySelector.shouldRebalance(true, 100, 96, 120, t, 7)) {
                hits++;
            }
        }
        assertEquals(1, hits);
    }
}
