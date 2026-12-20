package dev.leafcraft.goldleaf.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.threadedregions.spi.RegionGracefulDegradationSpi;
import org.junit.jupiter.api.Test;

class RegionGracefulDegradationControllerTest {

    @Test
    void remainsAtTier0LosslessUnderHealthyMsptAndTransientSpikes() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        for (int i = 0; i < 50; i++) {
            ctrl.observeRegionMspt(24.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
        assertEquals(1, ctrl.chunkLoaderStride());
        assertEquals(1, ctrl.playerPushStride());
        assertEquals(1, ctrl.playerBlockEffectsStride());
        assertEquals(1, ctrl.playerHousekeepingStride());
        assertEquals(1, ctrl.idleMobTargetStride());

        // Transient spike shorter than ENTER_DEBOUNCE_TICKS must not escalate.
        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS - 1; i++) {
            ctrl.observeRegionMspt(46.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
        ctrl.observeRegionMspt(20.0D);
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
    }

    @Test
    void escalatesThroughTiersWithDebounceAndExitsWithAsymmetricHysteresis() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();

        // Enter Tier 1 (>= 32 ms sustained for 10 ticks)
        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(34.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_1_BACKGROUND, ctrl.currentTier());
        assertEquals(2, ctrl.chunkLoaderStride());
        assertEquals(1, ctrl.playerPushStride());
        assertEquals(2, ctrl.idleMobTargetStride());

        // Hysteresis holds Tier 1 at 28 ms (> 26 ms exit)
        ctrl.observeRegionMspt(28.0D);
        assertEquals(RegionGracefulDegradationSpi.TIER_1_BACKGROUND, ctrl.currentTier());

        // Enter Tier 2 (>= 38 ms sustained)
        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(40.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_2_SMOOTHING, ctrl.currentTier());
        assertEquals(4, ctrl.chunkLoaderStride());
        assertEquals(2, ctrl.playerPushStride());
        assertEquals(2, ctrl.playerBlockEffectsStride());
        assertEquals(4, ctrl.idleMobTargetStride());

        // Enter Tier 3 (>= 44 ms sustained)
        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(46.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_3_SURVIVAL, ctrl.currentTier());
        assertEquals(4, ctrl.playerPushStride());
        assertEquals(4, ctrl.playerBlockEffectsStride());
        assertEquals(4, ctrl.playerHousekeepingStride());
        assertEquals(8, ctrl.idleMobTargetStride());

        // Step down cleanly when MSPT cools below exit thresholds
        ctrl.observeRegionMspt(35.0D);
        assertEquals(RegionGracefulDegradationSpi.TIER_2_SMOOTHING, ctrl.currentTier());
        ctrl.observeRegionMspt(30.0D);
        assertEquals(RegionGracefulDegradationSpi.TIER_1_BACKGROUND, ctrl.currentTier());
        ctrl.observeRegionMspt(20.0D);
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
    }

    @Test
    void staggeredRotationCoversEveryEntityUniformlyAndFailsClosedOnNaN() {
        final int stride = 4;
        for (int entityId = 0; entityId < 16; entityId++) {
            int hits = 0;
            for (long tick = 0; tick < 16; tick++) {
                if (RegionGracefulDegradationSpi.shouldRunStaggered(tick, entityId, stride)) {
                    hits++;
                }
            }
            assertEquals(4, hits, "Each entity must execute exactly 1/stride ticks");
        }
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        ctrl.observeRegionMspt(Double.NaN);
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
        assertTrue(RegionGracefulDegradationSpi.shouldRunStaggered(7L, 3, 1));
    }

    @Test
    void monotonicRisingRampDoesNotStarveEnterDebounce() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        for (int i = 0; i < 5; i++) {
            ctrl.observeRegionMspt(34.0D);
        }
        for (int i = 0; i < 5; i++) {
            ctrl.observeRegionMspt(40.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_1_BACKGROUND, ctrl.currentTier());
        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(40.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_2_SMOOTHING, ctrl.currentTier());
    }

    @Test
    void spiDefaultProviderFailsClosedAtTier0WithUnitStrides() {
        final RegionGracefulDegradationSpi.Provider previous = RegionGracefulDegradationSpi.get();
        try {
            RegionGracefulDegradationSpi.resetDefault();
            assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, RegionGracefulDegradationSpi.currentTier());
            assertEquals(1, RegionGracefulDegradationSpi.chunkLoaderStride());
            assertEquals(1, RegionGracefulDegradationSpi.playerPushStride());
            assertEquals(1, RegionGracefulDegradationSpi.playerBlockEffectsStride());
            assertEquals(1, RegionGracefulDegradationSpi.playerHousekeepingStride());
            assertEquals(1, RegionGracefulDegradationSpi.idleMobTargetStride());
            assertEquals(Integer.MAX_VALUE, RegionGracefulDegradationSpi.playerCrowdVisibilityCap());
            assertEquals(Integer.MAX_VALUE, RegionGracefulDegradationSpi.playerCrowdVisibilityKeepCap());
            assertTrue(!RegionGracefulDegradationSpi.isCrowdCapActive(Integer.MAX_VALUE, 1000));
            assertTrue(!RegionGracefulDegradationSpi.isCrowdCapActive(160, 160));
            assertTrue(RegionGracefulDegradationSpi.isCrowdCapActive(160, 161));
        } finally {
            RegionGracefulDegradationSpi.register(previous);
        }
    }

    @Test
    void crowdVisibilityCapEngagesOnlyAtTier2AndTier3WithRetentionSlack() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityCap());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityKeepCap());

        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(34.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_1_BACKGROUND, ctrl.currentTier());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityCap());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityKeepCap());

        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(40.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_2_SMOOTHING, ctrl.currentTier());
        assertEquals(RegionGracefulDegradationController.TIER_2_CROWD_VISIBILITY_CAP, ctrl.playerCrowdVisibilityCap());
        assertEquals(RegionGracefulDegradationController.TIER_2_CROWD_VISIBILITY_KEEP_CAP, ctrl.playerCrowdVisibilityKeepCap());
        assertTrue(ctrl.playerCrowdVisibilityKeepCap() > ctrl.playerCrowdVisibilityCap());

        for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
            ctrl.observeRegionMspt(46.0D);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_3_SURVIVAL, ctrl.currentTier());
        assertEquals(RegionGracefulDegradationController.TIER_3_CROWD_VISIBILITY_CAP, ctrl.playerCrowdVisibilityCap());
        assertEquals(RegionGracefulDegradationController.TIER_3_CROWD_VISIBILITY_KEEP_CAP, ctrl.playerCrowdVisibilityKeepCap());
        assertTrue(ctrl.playerCrowdVisibilityKeepCap() > ctrl.playerCrowdVisibilityCap());
        assertTrue(ctrl.playerCrowdVisibilityCap() < RegionGracefulDegradationController.TIER_2_CROWD_VISIBILITY_CAP);
    }

    @Test
    void allTierStridesArePowersOfTwoAndMonotonic() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        final double[] samples = {20.0D, 34.0D, 40.0D, 46.0D};
        int prevChunk = 1;
        int prevPush = 1;
        int prevBlock = 1;
        int prevHk = 1;
        int prevMob = 1;
        for (final double mspt : samples) {
            for (int i = 0; i < RegionGracefulDegradationController.ENTER_DEBOUNCE_TICKS; i++) {
                ctrl.observeRegionMspt(mspt);
            }
            final int[] strides = {
                ctrl.chunkLoaderStride(),
                ctrl.playerPushStride(),
                ctrl.playerBlockEffectsStride(),
                ctrl.playerHousekeepingStride(),
                ctrl.idleMobTargetStride()
            };
            for (final int s : strides) {
                assertTrue(s >= 1 && (s & (s - 1)) == 0, "Stride must be a positive power of two: " + s);
            }
            assertTrue(strides[0] >= prevChunk);
            assertTrue(strides[1] >= prevPush);
            assertTrue(strides[2] >= prevBlock);
            assertTrue(strides[3] >= prevHk);
            assertTrue(strides[4] >= prevMob);
            prevChunk = strides[0];
            prevPush = strides[1];
            prevBlock = strides[2];
            prevHk = strides[3];
            prevMob = strides[4];
        }
    }

    @Test
    void broadcastDeliveryAxisEngagesCrowdCapAtHealthyMsptWithoutOscillationOrCpuStrides() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        // Healthy 28 ms MSPT with 400p (~280k deliveries/tick) stays completely uncapped.
        for (int i = 0; i < 30; i++) {
            ctrl.observeRegionMspt(28.0D);
            ctrl.observeBroadcastDeliveries(280_000L, 400);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
        assertEquals(0, ctrl.currentNetTier());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityCap());

        // 600p on fast CPU (still 31 ms MSPT < 32 ms Tier 1!) pushing 600k uncapped deliveries/tick triggers netTier=1 (K=160).
        // Closed-loop plant: once K=160 engages, actual deliveries drop proportionally to 600k * (160/600) = 160k.
        for (int i = 0; i < 30; i++) {
            ctrl.observeRegionMspt(31.0D);
            final int activeCap = ctrl.playerCrowdVisibilityCap();
            final long tickDeliveries = activeCap < 600 ? (600_000L * activeCap) / 600L : 600_000L;
            ctrl.observeBroadcastDeliveries(tickDeliveries, 600);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
        assertEquals(1, ctrl.currentNetTier());
        assertEquals(RegionGracefulDegradationController.TIER_2_CROWD_VISIBILITY_CAP, ctrl.playerCrowdVisibilityCap());
        assertEquals(RegionGracefulDegradationController.TIER_2_CROWD_VISIBILITY_KEEP_CAP, ctrl.playerCrowdVisibilityKeepCap());
        // CPU strides remain completely untouched (1) while MSPT is healthy.
        assertEquals(1, ctrl.chunkLoaderStride());
        assertEquals(1, ctrl.playerPushStride());
        assertEquals(1, ctrl.playerBlockEffectsStride());
        assertEquals(1, ctrl.playerHousekeepingStride());
        assertEquals(1, ctrl.idleMobTargetStride());

        // Continued steady-state at K=160 (160k actual -> 600k projected) must neither oscillate down nor falsely escalate to netTier=2.
        for (int i = 0; i < 40; i++) {
            ctrl.observeRegionMspt(29.0D);
            ctrl.observeBroadcastDeliveries(160_000L, 600);
            assertEquals(1, ctrl.currentNetTier(), "Must hold netTier=1 cleanly without oscillation or false escalation");
        }

        // Sustained 1.1M projected uncapped storm (e.g. 295k actual @ K=160, 600p) escalates cleanly to netTier=2 (K=96).
        for (int i = 0; i < 30; i++) {
            ctrl.observeRegionMspt(29.0D);
            final int activeCap = ctrl.playerCrowdVisibilityCap();
            final long tickDeliveries = (1_100_000L * Math.min(activeCap, 600)) / 600L;
            ctrl.observeBroadcastDeliveries(tickDeliveries, 600);
        }
        assertEquals(2, ctrl.currentNetTier());
        assertEquals(RegionGracefulDegradationController.TIER_3_CROWD_VISIBILITY_CAP, ctrl.playerCrowdVisibilityCap());

        // When crowd disperses to 250p with 60k actual deliveries (projected ~156k < 300k exit), cap releases cleanly to netTier=0.
        for (int i = 0; i < 40; i++) {
            ctrl.observeRegionMspt(24.0D);
            ctrl.observeBroadcastDeliveries(60_000L, 250);
        }
        assertEquals(0, ctrl.currentNetTier());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityCap());
    }

    @Test
    void byteRateGuardCatchesLargePacketBandwidthFloodEvenBelowDeliveryCountThreshold() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        // 400p at 4.8 MB/tick (~92 MiB/s) stays uncapped.
        for (int i = 0; i < 20; i++) {
            ctrl.observeRegionMspt(26.0D);
            ctrl.observeBroadcastDeliveries(240_000L, 4_800_000L, 400);
        }
        assertEquals(0, ctrl.currentNetTier());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityCap());

        // 600p pushing 240k deliveries/tick (< 420k delivery threshold) but 13.5 MB/tick (~257 MiB/s) of 58B PositionSync
        // packets at healthy 31 ms MSPT engages netTier=1 (K=160) cleanly without oscillation.
        for (int i = 0; i < 30; i++) {
            ctrl.observeRegionMspt(31.0D);
            final int activeCap = ctrl.playerCrowdVisibilityCap();
            final long deliv = activeCap < 600 ? (240_000L * activeCap) / 600L : 240_000L;
            final long bytes = activeCap < 600 ? (13_500_000L * activeCap) / 600L : 13_500_000L;
            ctrl.observeBroadcastDeliveries(deliv, bytes, 600);
        }
        assertEquals(RegionGracefulDegradationSpi.TIER_0_LOSSLESS, ctrl.currentTier());
        assertEquals(1, ctrl.currentNetTier());
        assertEquals(RegionGracefulDegradationController.TIER_2_CROWD_VISIBILITY_CAP, ctrl.playerCrowdVisibilityCap());

        // Dispersal back to 250p at 3 MB/tick releases cleanly to netTier=0.
        for (int i = 0; i < 40; i++) {
            ctrl.observeRegionMspt(24.0D);
            ctrl.observeBroadcastDeliveries(80_000L, 2_000_000L, 250);
        }
        assertEquals(0, ctrl.currentNetTier());
        assertEquals(Integer.MAX_VALUE, ctrl.playerCrowdVisibilityCap());
    }
}
