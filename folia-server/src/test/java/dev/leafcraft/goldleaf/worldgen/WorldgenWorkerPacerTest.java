package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.config.HardwareEnvelope;
import dev.leafcraft.goldleaf.threading.TickThreadAutoTuner;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldgenWorkerPacerTest {

    @Test
    void preservesExplicitConfiguredWorkerCount() {
        final GoldLeafConfig config = GoldLeafConfig.defaults();
        final HardwareEnvelope fourCore = HardwareEnvelope.of(4, 4L * 1024 * 1024 * 1024);
        assertEquals(6, WorldgenWorkerPacer.resolveWorkerThreads(6, config, fourCore));
    }

    @Test
    void fallsBackToUpstreamFormulaWhenAutoPacingDisabled() {
        final GoldLeafConfig config = GoldLeafConfig.defaults();
        config.worldgen.autoPaceGenerationWorkers = false;
        final HardwareEnvelope eightCore = HardwareEnvelope.of(8, 8L * 1024 * 1024 * 1024);
        assertEquals(
            WorldgenWorkerPacer.resolveUpstreamMoonriseWorkers(8),
            WorldgenWorkerPacer.resolveWorkerThreads(-1, config, eightCore)
        );
    }

    @Test
    void preservesTickThreadHeadroomOnSmallMachines() {
        final GoldLeafConfig config = GoldLeafConfig.defaults();
        for (final int cores : new int[] { 4, 6, 8 }) {
            final HardwareEnvelope env = HardwareEnvelope.of(cores, 8L * 1024 * 1024 * 1024);
            final int tickThreads = TickThreadAutoTuner.resolveTickThreads(-1, config, env);
            final int workerThreads = WorldgenWorkerPacer.resolveWorkerThreads(-1, config, env);
            assertTrue(workerThreads >= 1, "expected >= 1 worker on " + cores + " cores");
            assertTrue(
                tickThreads + workerThreads < cores,
                "expected tickThreads (" + tickThreads + ") + workerThreads (" + workerThreads
                    + ") < cores (" + cores + ")"
            );
        }
    }

    @Test
    void scalesCleanlyOnWorkstationAndCeilingHardware() {
        final GoldLeafConfig config = GoldLeafConfig.defaults();
        final HardwareEnvelope sixteenCore = HardwareEnvelope.of(16, 32L * 1024 * 1024 * 1024);
        final HardwareEnvelope thirtyTwoCore = HardwareEnvelope.of(32, 64L * 1024 * 1024 * 1024);

        final int workers16 = WorldgenWorkerPacer.resolveWorkerThreads(-1, config, sixteenCore);
        final int workers32 = WorldgenWorkerPacer.resolveWorkerThreads(-1, config, thirtyTwoCore);

        assertEquals(8, workers16);
        assertEquals(16, workers32);
    }

    @Test
    void optInSmtHeadroomPacingLeavesPhysicalCoresForTickThreads() {
        final GoldLeafConfig config = GoldLeafConfig.defaults();
        config.worldgen.smtHeadroomPacing = true;

        final HardwareEnvelope host16 = HardwareEnvelope.of(16, 16L * 1024 * 1024 * 1024);
        final HardwareEnvelope host24 = HardwareEnvelope.of(24, 16L * 1024 * 1024 * 1024);
        final HardwareEnvelope host32 = HardwareEnvelope.of(32, 32L * 1024 * 1024 * 1024);

        assertEquals(4, WorldgenWorkerPacer.resolveWorkerThreads(-1, config, host16));
        assertEquals(6, WorldgenWorkerPacer.resolveWorkerThreads(-1, config, host24));
        assertEquals(8, WorldgenWorkerPacer.resolveWorkerThreads(-1, config, host32));
        // Explicit override still wins
        assertEquals(12, WorldgenWorkerPacer.resolveWorkerThreads(12, config, host24));
    }

    @Test
    void resolveTier1SpilloverThreadsTracksHardwareEnvelopeAndOverrides() {
        final GoldLeafConfig config = GoldLeafConfig.defaults();
        assertEquals(1, WorldgenWorkerPacer.resolveTier1SpilloverThreads(0, config, HardwareEnvelope.of(4, 4L << 30)));
        assertEquals(3, WorldgenWorkerPacer.resolveTier1SpilloverThreads(0, config, HardwareEnvelope.of(8, 8L << 30)));
        assertEquals(8, WorldgenWorkerPacer.resolveTier1SpilloverThreads(0, config, HardwareEnvelope.of(16, 16L << 30)));
        assertEquals(16, WorldgenWorkerPacer.resolveTier1SpilloverThreads(0, config, HardwareEnvelope.of(32, 32L << 30)));
        assertEquals(32, WorldgenWorkerPacer.resolveTier1SpilloverThreads(0, config, HardwareEnvelope.of(64, 64L << 30)));

        // Explicit overrides win and clamp at 64
        assertEquals(12, WorldgenWorkerPacer.resolveTier1SpilloverThreads(12, config, HardwareEnvelope.of(64, 64L << 30)));
        assertEquals(64, WorldgenWorkerPacer.resolveTier1SpilloverThreads(128, config, HardwareEnvelope.of(64, 64L << 30)));

        // SMT headroom pacing applies consistently to auto spillover sizing
        config.worldgen.smtHeadroomPacing = true;
        assertEquals(8, WorldgenWorkerPacer.resolveTier1SpilloverThreads(0, config, HardwareEnvelope.of(32, 32L << 30)));
    }

    @Test
    void resolveHostApplyThreadsScalesCleanlyForWritebackOnlyPools() {
        // Auto writeback pool stays bounded [2, 8] per GPU so it does not compete with Tier-1 spillover
        assertEquals(2, WorldgenWorkerPacer.resolveHostApplyThreads(0, 4, 1));
        assertEquals(2, WorldgenWorkerPacer.resolveHostApplyThreads(0, 8, 1));
        assertEquals(4, WorldgenWorkerPacer.resolveHostApplyThreads(0, 16, 1));
        assertEquals(8, WorldgenWorkerPacer.resolveHostApplyThreads(0, 64, 2));
        assertEquals(8, WorldgenWorkerPacer.resolveHostApplyThreads(0, 64, 1));

        // Explicit apply-pool-threads divides across devices with floor 2 and cap 64
        assertEquals(12, WorldgenWorkerPacer.resolveHostApplyThreads(24, 64, 2));
        assertEquals(32, WorldgenWorkerPacer.resolveHostApplyThreads(96, 64, 2));
        assertEquals(2, WorldgenWorkerPacer.resolveHostApplyThreads(1, 64, 2));
    }
}
