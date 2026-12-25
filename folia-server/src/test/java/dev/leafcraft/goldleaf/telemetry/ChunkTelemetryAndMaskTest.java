package dev.leafcraft.goldleaf.telemetry;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkTelemetryAndMaskTest {

    @AfterEach
    void tearDown() {
        ChunkTickTelemetry.clearAllListeners();
    }

    @Test
    void telemetryIdleByDefaultAndEnforcesListenerCap() {
        assertFalse(ChunkTickTelemetry.isActive());

        final RegionTickTelemetryListener l1 = (r, w, x, z, p, ns) -> {};
        final RegionTickTelemetryListener l2 = (r, w, x, z, p, ns) -> {};
        final RegionTickTelemetryListener l3 = (r, w, x, z, p, ns) -> {};
        final RegionTickTelemetryListener l4 = (r, w, x, z, p, ns) -> {};
        final RegionTickTelemetryListener l5 = (r, w, x, z, p, ns) -> {};

        assertTrue(ChunkTickTelemetry.registerListener(l1));
        assertTrue(ChunkTickTelemetry.isActive());
        assertFalse(ChunkTickTelemetry.registerListener(l1)); // duplicate rejected
        assertTrue(ChunkTickTelemetry.registerListener(l2));
        assertTrue(ChunkTickTelemetry.registerListener(l3));
        assertTrue(ChunkTickTelemetry.registerListener(l4));
        assertFalse(ChunkTickTelemetry.registerListener(l5)); // default cap = 4
        assertEquals(4, ChunkTickTelemetry.listenerCount());

        ChunkTickTelemetry.clearAllListeners();
        assertFalse(ChunkTickTelemetry.isActive());
    }

    @Test
    void faultyTelemetryListenerIsQuarantinedWhileHealthyListenerContinues() {
        final AtomicInteger faultyCalls = new AtomicInteger();
        final AtomicLong healthyTotalNanos = new AtomicLong();

        final RegionTickTelemetryListener faulty = (r, w, x, z, p, ns) -> {
            faultyCalls.incrementAndGet();
            throw new IllegalStateException("simulated plugin bug");
        };
        final RegionTickTelemetryListener healthy = (r, w, x, z, p, ns) -> healthyTotalNanos.addAndGet(ns);

        assertTrue(ChunkTickTelemetry.registerListener(faulty));
        assertTrue(ChunkTickTelemetry.registerListener(healthy));

        ChunkTickTelemetry.dispatchRegionPhaseSample(1L, "world", 3, -4, ChunkTickPhase.SCHEDULED_TICK, 1_500L);
        ChunkTickTelemetry.dispatchRegionPhaseSample(1L, "world", 3, -4, ChunkTickPhase.BLOCK_ENTITY, 2_500L);

        assertEquals(1, faultyCalls.get(), "faulty listener must be quarantined after first throw");
        assertEquals(4_000L, healthyTotalNanos.get(), "healthy listener must continue receiving samples");
        assertEquals(1, ChunkTickTelemetry.listenerCount());
    }

    @Test
    void activityCountersSnapshotIsNonDestructiveAcrossMultipleConsumers() {
        final ChunkActivityCounters counters = new ChunkActivityCounters();
        counters.recordRedstoneUpdate();
        counters.recordRedstoneUpdate();
        counters.recordHopperTransfer();
        counters.recordPistonMove();
        counters.recordBlockGrowth();
        counters.recordEntityTick();

        final ChunkActivityCounters.Snapshot firstRead = counters.snapshot();
        final ChunkActivityCounters.Snapshot secondRead = counters.snapshot();
        assertFalse(firstRead.isEmpty());
        assertEquals(firstRead, secondRead, "non-destructive snapshot must not steal counts from other readers");
        assertEquals(2L, firstRead.redstoneUpdates());
        assertEquals(1L, firstRead.hopperTransfers());
        assertEquals(1L, firstRead.pistonMoves());
        assertEquals(1L, firstRead.blockGrowths());
        assertEquals(1L, firstRead.entityTicks());

        counters.recordHopperTransfer();
        final ChunkActivityCounters.Snapshot afterIncrement = counters.snapshot();
        assertEquals(2L, afterIncrement.hopperTransfers());
        assertEquals(1L, afterIncrement.hopperTransfers() - secondRead.hopperTransfers());

        counters.reset();
        assertTrue(counters.snapshot().isEmpty());
    }

    @Test
    void telemetryPhaseEnumOnlyExposesMeasuredRegionPhases() {
        assertEquals(4, ChunkTickPhase.values().length);
        assertEquals(4, io.papermc.paper.telemetry.ChunkTelemetryService.TickPhase.values().length);
        assertEquals(ChunkTickPhase.ENTITY.ordinal(), io.papermc.paper.spi.PaperTelemetrySpi.PHASE_ENTITY);
        assertEquals(ChunkTickPhase.BLOCK_ENTITY.ordinal(), io.papermc.paper.spi.PaperTelemetrySpi.PHASE_BLOCK_ENTITY);
        assertEquals(ChunkTickPhase.SCHEDULED_TICK.ordinal(), io.papermc.paper.spi.PaperTelemetrySpi.PHASE_SCHEDULED_TICK);
        assertEquals(ChunkTickPhase.RANDOM_TICK.ordinal(), io.papermc.paper.spi.PaperTelemetrySpi.PHASE_RANDOM_TICK);
    }

    @Test
    void regionProximityViewAndAccumulatorBehaveDeterministically() {
        assertEquals(
            Double.POSITIVE_INFINITY,
            RegionProximityView.nearestPlayerDistanceSquared(new double[0], new double[0], 0, 0)
        );
        // Chunk (1, 0) center is (24.0, 8.0); player at (24.0, 12.0) is distance 4.0 -> distSq 16.0
        final double distSq = RegionProximityView.nearestPlayerDistanceSquared(
            new double[] { 100.0, 24.0 },
            new double[] { 100.0, 12.0 },
            1,
            0
        );
        assertEquals(16.0, distSq, 1e-6);

        final ChunkTickTelemetry.RegionAccumulator acc = new ChunkTickTelemetry.RegionAccumulator();
        acc.addPhaseNanos(ChunkTickPhase.ENTITY, 5_000L);
        acc.addPhaseNanos(ChunkTickPhase.ENTITY, 2_500L);
        assertEquals(7_500L, acc.getPhaseNanos(ChunkTickPhase.ENTITY));
        acc.reset();
        assertEquals(0L, acc.getPhaseNanos(ChunkTickPhase.ENTITY));
    }

    @Test
    void unregisteringOrQuarantiningLastListenerReturnsTelemetryToIdleState() {
        final RegionTickTelemetryListener listener = (r, w, x, z, p, ns) -> {};
        assertTrue(ChunkTickTelemetry.registerListener(listener));
        assertTrue(ChunkTickTelemetry.isActive());

        assertTrue(ChunkTickTelemetry.unregisterListener(listener));
        assertFalse(ChunkTickTelemetry.isActive(), "telemetryActive must return to false when last listener unregisters");

        final RegionTickTelemetryListener faulty = (r, w, x, z, p, ns) -> {
            throw new RuntimeException("boom");
        };
        assertTrue(ChunkTickTelemetry.registerListener(faulty));
        assertTrue(ChunkTickTelemetry.isActive());
        ChunkTickTelemetry.dispatchRegionPhaseSample(1L, "world", 0, 0, ChunkTickPhase.ENTITY, 100L);
        assertFalse(ChunkTickTelemetry.isActive(), "quarantining last listener must return telemetryActive to false");
    }

    @Test
    void publicChunkTelemetryServiceBridgesPhaseListenersAndCleanUnregister() {
        final GoldLeafChunkTelemetryService service = GoldLeafChunkTelemetryService.instance();
        final AtomicLong receivedNanos = new AtomicLong();
        final io.papermc.paper.telemetry.ChunkTelemetryService.PhaseListener apiListener =
            (regionId, world, centerX, centerZ, phase, nanos) -> {
                if (phase == io.papermc.paper.telemetry.ChunkTelemetryService.TickPhase.ENTITY) {
                    receivedNanos.addAndGet(nanos);
                }
            };

        assertTrue(service.isTelemetrySpiEnabled());
        assertTrue(service.registerPhaseListener(apiListener));
        assertTrue(service.isTelemetryActive());
        assertFalse(service.registerPhaseListener(apiListener)); // duplicate rejected

        ChunkTickTelemetry.dispatchRegionPhaseSample(7L, "minecraft:overworld", 2, -3, ChunkTickPhase.ENTITY, 4_200L);
        assertEquals(4_200L, receivedNanos.get());

        assertTrue(service.unregisterPhaseListener(apiListener));
        assertFalse(service.isTelemetryActive());
    }
}
