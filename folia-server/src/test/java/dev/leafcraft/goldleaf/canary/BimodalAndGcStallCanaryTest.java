package dev.leafcraft.goldleaf.canary;

import dev.leafcraft.goldleaf.scheduler.DynamicSimulationDistanceController;
import dev.leafcraft.goldleaf.scheduler.GoldLeafPredictPacer;
import dev.leafcraft.goldleaf.scheduler.RegionChunkPacer;
import dev.leafcraft.goldleaf.security.DecodeTimePacketGuard;
import dev.leafcraft.goldleaf.sharding.CrowdOffloadCoordinator;
import dev.leafcraft.goldleaf.telemetry.PostGcHeapOccupancyProbe;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.leaf.predict.BudgetPacer;
import net.leaf.predict.EwmaEstimator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic {@code @Tag("Canary")} suite covering bimodal tick/task bursts, noisy 97–99%
 * overload leaky integration, per-region AIMD isolation, post-GC packet burst survival, and
 * post-GC heap probe TTL stability.
 *
 * @governedBy goldleaf-ADR-033, goldleaf-ADR-036, goldleaf-ADR-053
 * @trace S-004, S-005
 */
@Tag("Canary")
final class BimodalAndGcStallCanaryTest {

    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1L);

    @Test
    void bimodalTickEnvelopeAndVarianceAwareBudgetPacerPreventBlindSpots() {
        // 1. 3x10ms + 1x100ms bimodal replay on RegionChunkPacer -> 0 dips below 30ms after warmup
        final RegionChunkPacer pacer = new RegionChunkPacer(RegionChunkPacer.Config.defaults());
        long now = 10_000L * MS;
        int dipsBelowSoft = 0;
        for (int tick = 0; tick < 360; tick++) {
            now += 50L * MS;
            final long dur = (tick % 4 == 3) ? 100L * MS : 10L * MS;
            pacer.onTickEnd(dur, now);
            if (tick >= 4 && pacer.effectiveRegionMsptMs() < RegionChunkPacer.DEFAULT_GEN_MSPT_SOFT_THRESHOLD_MS) {
                dipsBelowSoft++;
            }
        }
        assertEquals(0, dipsBelowSoft, "Fast-attack/slow-decay spike envelope must prevent bimodal dips below 30 ms");
        assertTrue(pacer.isGenMsptGatingActive());

        // 2. Bimodal task stream (9x 0.1ms + 1x 25ms) on variance-aware BudgetPacer yields before deadline overrun
        final BudgetPacer meanOnly = BudgetPacer.ofEstimator(EwmaEstimator.ofAlpha(0.125D, 500_000.0D), 1.10D);
        final BudgetPacer varAware = BudgetPacer.ofEstimator(EwmaEstimator.ofAlpha(0.125D, 500_000.0D), 1.10D, 1.0D);
        for (int cycle = 0; cycle < 15; cycle++) {
            for (int i = 0; i < 9; i++) {
                meanOnly.recordDuration(100_000L);
                varAware.recordDuration(100_000L);
            }
            meanOnly.recordDuration(25_000_000L);
            varAware.recordDuration(25_000_000L);
        }
        final long meanPred = meanOnly.predictedCostNanos();
        final long varPred = varAware.predictedCostNanos();
        assertTrue(varPred > meanPred + 3_000_000L, "Variance cushion must dominate bimodal tail risk");
        final long budget = 20_000_000L;
        final long elapsed = budget - meanPred - 500_000L;
        assertTrue(meanOnly.canExecute(elapsed, budget, true));
        assertFalse(varAware.canExecute(elapsed, budget, true));
    }

    @Test
    void noisyOverload97To99PercentStillTriggersSimStepDownAndCrowdScaleUp() {
        // 1. 97.2% jittery overload (35x 46ms + 1x 39ms over 2,000 ticks) steps DynamicSimulationDistanceController down
        final DynamicSimulationDistanceController.Config simCfg = new DynamicSimulationDistanceController.Config(
            true, 4, 40.0D, 0.75D, 0.80D, 40, 200
        );
        final DynamicSimulationDistanceController simController = new DynamicSimulationDistanceController(simCfg);
        for (int tick = 0; tick < 2_000; tick++) {
            final double mspt = (tick % 36 == 35) ? 39.0D : 46.0D;
            simController.tickRegionSample(10, mspt, 0.40D, 0.30D);
        }
        assertEquals(4, simController.effectiveSimDistance(), "97.2% jittery overload must step sim distance down to floor");
        assertTrue(simController.stepDownCount() >= 6L);

        // 2. 98.9% jittery overload (89x 45ms + 1x 39ms over 3,000 samples) triggers CrowdOffloadCoordinator SCALE_UP
        final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();
        final var key = new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", 4, -2);
        int scaleUps = 0;
        long nowMs = 500_000L;
        for (int step = 0; step < 3_000; step++) {
            nowMs += 100L;
            final double mspt = (step % 90 == 89) ? 39.0D : 45.0D;
            final var action = coordinator.evaluateSectionHysteresis(
                key, 60, mspt, 0, 4, 80, 55, 40.0D, 10_000L, 15_000L, nowMs
            );
            if (action == CrowdOffloadCoordinator.HysteresisAction.SCALE_UP) {
                scaleUps++;
            }
        }
        assertTrue(scaleUps >= 20, "98.9% noisy overload must trigger SCALE_UP cleanly, got " + scaleUps);
    }

    @Test
    void elevenHealthyRegionsAreNeverPinnedByOneSpikingRegionOver60s() {
        final int healthyCount = 11;
        final GoldLeafPredictPacer[] healthy = new GoldLeafPredictPacer[healthyCount];
        for (int i = 0; i < healthyCount; i++) {
            healthy[i] = new GoldLeafPredictPacer();
        }
        final GoldLeafPredictPacer spiking = new GoldLeafPredictPacer();

        long now = TimeUnit.SECONDS.toNanos(100L);
        int healthyPinned = 0;
        for (int step = 0; step < 600; step++) {
            now += TimeUnit.MILLISECONDS.toNanos(100L);
            final double spikeMspt = (step % 40 == 0) ? 45.0D : 12.0D;
            spiking.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, spikeMspt, 40.0D, 0L, false, now);
            for (int r = 0; r < healthyCount; r++) {
                healthy[r].evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, 12.0D, 40.0D, 0L, false, now);
                if (healthy[r].currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH) < 11.99D) {
                    healthyPinned++;
                }
            }
        }
        assertEquals(0, healthyPinned, "Isolated region-local pacers must leave 0% floor pinning on healthy regions");
        assertTrue(spiking.currentPublishedMs(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH) < 12.0D);
    }

    @Test
    void normalClientSurvives4sGcStallPacketBurstWhileSustained200PktFloodDisconnects() {
        final DecodeTimePacketGuard guard = new DecodeTimePacketGuard();
        final UUID normal = UUID.randomUUID();
        long nowMs = 100_000L;

        // 30 pkt/s steady traffic for 2 seconds
        for (int i = 0; i < 60; i++) {
            nowMs += 33L;
            assertTrue(guard.validatePacketBurst(normal, "ServerboundMovePlayerPacket", nowMs).accepted());
        }

        // 4s GC stall: 120 queued packets decoded at once -> 0 disconnects
        nowMs += 4_000L;
        int disconnects = 0;
        for (int i = 0; i < 120; i++) {
            if (guard.validatePacketBurst(normal, "ServerboundMovePlayerPacket", nowMs).shouldDisconnect()) {
                disconnects++;
            }
        }
        assertEquals(0, disconnects, "Normal 30 pkt/s client must survive 4s GC pause burst with 0 disconnects");

        // Sustained 200 pkt/s flood disconnects
        final UUID flooder = UUID.randomUUID();
        long floodMs = 200_000L;
        boolean floodDisconnected = false;
        for (int i = 0; i < 300; i++) {
            floodMs += 5L;
            if (guard.validatePacketBurst(flooder, "ServerboundMovePlayerPacket", floodMs).shouldDisconnect()) {
                floodDisconnected = true;
                break;
            }
        }
        assertTrue(floodDisconnected, "Sustained 200 pkt/s flood must still disconnect");
    }

    @Test
    void postGcHeapOccupancyProbeMaintains250msTtlCachingAndBoundedLiveReadingsUnderChurn() {
        final AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(10L));
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<Double> simulated = new AtomicReference<>(0.35D);
        final PostGcHeapOccupancyProbe cached = new PostGcHeapOccupancyProbe(
            () -> {
                calls.incrementAndGet();
                return simulated.get();
            },
            clockNanos::get,
            PostGcHeapOccupancyProbe.DEFAULT_CACHE_TTL_NANOS
        );

        for (int i = 0; i < 1_000; i++) {
            assertEquals(0.35D, cached.sampleOccupancy(), 1e-9D);
            clockNanos.addAndGet(TimeUnit.MICROSECONDS.toNanos(200L));
        }
        assertEquals(1, calls.get(), "250 ms TTL cache must coalesce 1,000 hot-path reads into 1 probe call");

        // Synthetic short-lived allocation churn against live global probe stays finite and bounded in [0, 1]
        long sink = 0L;
        for (int i = 0; i < 200; i++) {
            final byte[] scratch = new byte[64 * 1024];
            sink += scratch[0] + i;
            final double reading = PostGcHeapOccupancyProbe.global().sampleOccupancy();
            assertTrue(Double.isFinite(reading) && reading >= 0.0D && reading <= 1.0D, "Invalid live probe ratio: " + reading);
        }
        assertTrue(sink > 0L);
    }
}
