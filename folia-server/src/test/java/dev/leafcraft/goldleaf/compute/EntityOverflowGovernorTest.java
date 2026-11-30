package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 unit tests for {@link EntityOverflowGovernor} hysteresis, GPU {@code K3a} distance
 * scaling, deterministic tick cadence, and fail-closed {@link GoldLeafConfig} bounds
 * ({@code goldleaf-ADR-035} §2.6, {@code S-004}).
 */
class EntityOverflowGovernorTest {

    @Test
    void ewmaHysteresisTransitionsCleanlyAcrossNormalHardOverflowAndEmergency() {
        final EntityOverflowGovernor gov = new EntityOverflowGovernor();
        assertEquals(EntityOverflowGovernor.State.NORMAL, gov.state());

        // Healthy ticks stay NORMAL.
        for (int i = 0; i < 10; i++) {
            assertEquals(EntityOverflowGovernor.State.NORMAL, gov.recordTickDurationMs(25.0D, 42.0D, 36.0D, 48.0D));
        }
        // NaN / negative samples are ignored without corrupting EWMA.
        final double beforeInvalid = gov.ewmaMspt();
        gov.recordTickDurationMs(Double.NaN, 42.0D, 36.0D, 48.0D);
        gov.recordTickDurationMs(-5.0D, 42.0D, 36.0D, 48.0D);
        assertEquals(beforeInvalid, gov.ewmaMspt(), 1.0e-9D);

        // Sustained 45ms ticks enter HARD_OVERFLOW.
        for (int i = 0; i < 30; i++) {
            gov.recordTickDurationMs(45.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.HARD_OVERFLOW, gov.state());
        assertTrue(gov.ewmaMspt() >= 42.0D && gov.ewmaMspt() < 48.0D);

        // Hysteresis band (38ms) stays in HARD_OVERFLOW (does not flap back to NORMAL).
        for (int i = 0; i < 30; i++) {
            gov.recordTickDurationMs(38.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.HARD_OVERFLOW, gov.state());

        // Sustained 55ms ticks escalate to EMERGENCY.
        for (int i = 0; i < 30; i++) {
            gov.recordTickDurationMs(55.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.EMERGENCY, gov.state());

        // Dropping below exitMspt (36ms) returns cleanly to NORMAL.
        for (int i = 0; i < 40; i++) {
            gov.recordTickDurationMs(20.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.NORMAL, gov.state());
    }

    @Test
    void distanceToCadenceScalingProtectsCloseMobsAndFailsSafeOnUnknownDistance() {
        // NORMAL never throttles.
        assertEquals(1, EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.NORMAL, 10000.0f, 16, 8));
        // Unknown distance (< 0) fails safe to 1 even in EMERGENCY.
        assertEquals(1, EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.EMERGENCY, -1.0f, 16, 8));

        // HARD_OVERFLOW protects close mobs (<= startDistance).
        assertEquals(1, EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.HARD_OVERFLOW, 0.0f, 16, 8));
        assertEquals(1, EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.HARD_OVERFLOW, 256.0f, 16, 8));

        // Beyond startDistance, scales monotonically up to maxTickInterval.
        final int mid = EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.HARD_OVERFLOW, 32.0f * 32.0f, 16, 8);
        final int far = EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.HARD_OVERFLOW, 80.0f * 80.0f, 16, 8);
        assertTrue(mid >= 2 && mid <= 8, "mid interval=" + mid);
        assertEquals(8, far);
        assertTrue(far >= mid);

        // No-player sentinel reaches maxTickInterval.
        assertEquals(8, EntityOverflowGovernor.computeTickInterval(
            EntityOverflowGovernor.State.HARD_OVERFLOW,
            EntityOverflowGovernor.NO_PLAYER_DIST_SQ_SENTINEL,
            16,
            8
        ));

        // EMERGENCY allows close-range 1/2 throttling.
        assertEquals(2, EntityOverflowGovernor.computeTickInterval(EntityOverflowGovernor.State.EMERGENCY, 100.0f, 16, 8));
    }

    @Test
    void deterministicCadenceRunsExactFractionAndHandlesNegativeIds() {
        for (final int interval : new int[] { 2, 4, 8 }) {
            int ran = 0;
            for (int tick = 0; tick < interval * 10; tick++) {
                if (!EntityOverflowGovernor.shouldSkipTick(tick, -12345, interval)) {
                    ran++;
                }
            }
            assertEquals(10, ran, "Expected exact 1/" + interval + " execution cadence");
        }
        assertFalse(EntityOverflowGovernor.shouldSkipTick(100, 42, 1));
    }

    @Test
    void configDefaultsAreDormantAndValidateFailClosed() throws ConfigurateException {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertFalse(defaults.entities.gpuAcceleration);
        assertEquals("off", defaults.entities.fastPathfinding);
        assertTrue(defaults.entities.protectMobFarms);
        assertFalse(defaults.entities.throttleDistantAiUnderLoad);
        assertTrue(defaults.entities.cacheUnreachableVillagerPois);

        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(defaults);
        assertFalse(policy.entitySlabOffloadEnabled());
        assertFalse(policy.entityK4PathEnabled());
        assertEquals("overflow", policy.entityK4Mode());
        assertTrue(policy.entityK4FarmExempt());
        assertFalse(policy.entityOverflowDabEnabled());
        assertEquals(42.0D, policy.entityOverflowEnterMspt());
        assertEquals(36.0D, policy.entityOverflowExitMspt());
        assertEquals(48.0D, policy.entityOverflowEmergencyMspt());
        assertEquals(16, policy.entityOverflowStartDistance());
        assertEquals(8, policy.entityOverflowMaxTickInterval());

        // Plain-English fast-pathfinding modes map cleanly to internal arbiter modes.
        defaults.entities.fastPathfinding = "under-load";
        defaults.validate();
        final GoldLeafWorkloadArbiter.ArbiterPolicy underLoad = GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(defaults);
        assertTrue(underLoad.entityK4PathEnabled());
        assertEquals("overflow", underLoad.entityK4Mode());

        defaults.entities.fastPathfinding = "always";
        defaults.validate();
        final GoldLeafWorkloadArbiter.ArbiterPolicy always = GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(defaults);
        assertTrue(always.entityK4PathEnabled());
        assertEquals("always", always.entityK4Mode());

        // Extreme out-of-range values clamp cleanly in fromConfig (S-004).
        defaults.entities.advanced.throttleEnterMspt = 300.0D;
        defaults.entities.advanced.throttleExitMspt = 250.0D;
        defaults.entities.advanced.throttleEmergencyMspt = 10.0D;
        final GoldLeafWorkloadArbiter.ArbiterPolicy clamped = GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(defaults);
        assertEquals(200.0D, clamped.entityOverflowEnterMspt());
        assertTrue(clamped.entityOverflowExitMspt() < clamped.entityOverflowEnterMspt());
        assertTrue(clamped.entityOverflowEmergencyMspt() >= clamped.entityOverflowEnterMspt());

        // validate() rejects invalid bounds and enum strings fail-closed.
        final GoldLeafConfig bad = GoldLeafConfig.defaults();
        bad.entities.advanced.throttleExitMspt = 42.0D;
        assertThrows(ConfigurateException.class, bad::validate);

        final GoldLeafConfig badMode = GoldLeafConfig.defaults();
        badMode.entities.fastPathfinding = "turbo";
        assertThrows(ConfigurateException.class, badMode::validate);

        final GoldLeafConfig badBackend = GoldLeafConfig.defaults();
        badBackend.entities.advanced.backend = "tpu";
        assertThrows(ConfigurateException.class, badBackend::validate);
    }

    @Test
    void yamlEntitiesSectionLoadsRoundTripIntoArbiterPolicy(@TempDir final Path tempDir) throws Exception {
        final Path yml = tempDir.resolve("goldleaf.yml");
        Files.writeString(yml, """
            entities:
              gpu-acceleration: true
              fast-pathfinding: under-load
              protect-mob-farms: true
              throttle-distant-ai-under-load: true
              cache-unreachable-villager-pois: false
              advanced:
                backend: gpu
                min-entities: 128
                max-entities-per-region: 8192
                fast-path-enter-mspt: 34.0
                fast-path-exit-mspt: 28.0
                fast-path-max-steps: 10
                fast-path-retry-cooldown-ticks: 60
                throttle-enter-mspt: 40.0
                throttle-exit-mspt: 34.0
                throttle-emergency-mspt: 46.0
                throttle-start-distance: 20
                throttle-max-interval: 6
                unreachable-poi-cache-ttl-ticks: 120
            """);
        final GoldLeafConfig loaded = GoldLeafConfig.load(yml);
        assertTrue(loaded.entities.gpuAcceleration);
        assertEquals("under-load", loaded.entities.fastPathfinding);
        assertTrue(loaded.entities.protectMobFarms);
        assertTrue(loaded.entities.throttleDistantAiUnderLoad);
        assertFalse(loaded.entities.cacheUnreachableVillagerPois);
        assertEquals(120, loaded.entities.advanced.unreachablePoiCacheTtlTicks);

        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(loaded);
        assertTrue(policy.entitySlabOffloadEnabled());
        assertEquals("gpu", policy.entitySlabBackend());
        assertEquals(128, policy.entitySlabMinEntities());
        assertEquals(8192, policy.entitySlabMaxCapacity());
        assertTrue(policy.entityK4PathEnabled());
        assertEquals("overflow", policy.entityK4Mode());
        assertTrue(policy.entityK4FarmExempt());
        assertEquals(34.0D, policy.entityK4EnterMspt());
        assertEquals(28.0D, policy.entityK4ExitMspt());
        assertEquals(10, policy.entityK4MaxHorizon());
        assertEquals(60, policy.entityK4StuckCooldownTicks());
        assertTrue(policy.entityOverflowDabEnabled());
        assertEquals(40.0D, policy.entityOverflowEnterMspt());
        assertEquals(34.0D, policy.entityOverflowExitMspt());
        assertEquals(46.0D, policy.entityOverflowEmergencyMspt());
        assertEquals(20, policy.entityOverflowStartDistance());
        assertEquals(6, policy.entityOverflowMaxTickInterval());
    }
}
