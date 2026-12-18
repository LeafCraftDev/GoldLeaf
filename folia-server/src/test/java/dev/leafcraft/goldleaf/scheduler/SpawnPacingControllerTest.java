package dev.leafcraft.goldleaf.scheduler;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gate 1 unit tests for {@link SpawnPacingController}: traveling-player speed EMA,
 * farm-safe nearby-player gating, MSPT-gated short-term per-region spawn rate limits,
 * and {@link GoldLeafConfig} validation bounds ({@code goldleaf-ADR-008}, {@code F-001}).
 */
class SpawnPacingControllerTest {

    @Test
    @DisplayName("Speed EMA distinguishes walking/sprinting from elytra, ignores teleports, and decays 2x on stop")
    void speedEmaAndSustainedTravelCounterBehavior() {
        double ema = 0.0D;
        int fastTicks = 0;

        // 40 ticks of sprinting (~5.6 b/s -> 0.28 b/tick): stays below 7.0 b/s threshold
        for (int t = 0; t < 40; t++) {
            ema = SpawnPacingController.nextHorizontalSpeedEma(t * 0.28D, 0.0D, (t + 1) * 0.28D, 0.0D, ema);
            fastTicks = SpawnPacingController.nextFastTravelTicks(fastTicks, ema, false, 7.0D);
        }
        assertTrue(ema > 5.4D && ema < 5.7D, "Expected sprint EMA ~5.6 b/s, got " + ema);
        assertEquals(0, fastTicks, "Sprinting below 7.0 b/s must never accumulate fast-travel ticks");

        // Sudden 500-block teleport must NOT spike EMA
        final double postTp = SpawnPacingController.nextHorizontalSpeedEma(0.0D, 0.0D, 500.0D, 0.0D, ema);
        assertTrue(postTp < ema, "Teleport > 100 b/tick must decay EMA instead of spiking, got " + postTp);

        // 30 ticks of elytra/boat travel (24 b/s -> 1.2 b/tick)
        ema = 0.0D;
        fastTicks = 0;
        for (int t = 0; t < 30; t++) {
            ema = SpawnPacingController.nextHorizontalSpeedEma(t * 1.2D, 0.0D, (t + 1) * 1.2D, 0.0D, ema);
            fastTicks = SpawnPacingController.nextFastTravelTicks(fastTicks, ema, false, 7.0D);
        }
        assertTrue(ema > 23.0D, "Expected fast-travel EMA > 23 b/s, got " + ema);
        assertTrue(fastTicks >= 20, "Sustained fast travel should reach >= 20 ticks, got " + fastTicks);

        // Stopping decays fastTicks 2x faster per tick once EMA drops below threshold
        final int peakTicks = fastTicks;
        for (int t = 0; t < 20; t++) {
            ema = SpawnPacingController.nextHorizontalSpeedEma(36.0D, 0.0D, 36.0D, 0.0D, ema);
            fastTicks = SpawnPacingController.nextFastTravelTicks(fastTicks, ema, false, 7.0D);
        }
        assertTrue(fastTicks < peakTicks, "Stopping must decay sustained travel ticks quickly");
        for (int t = 0; t < 20; t++) {
            ema = SpawnPacingController.nextHorizontalSpeedEma(36.0D, 0.0D, 36.0D, 0.0D, ema);
            fastTicks = SpawnPacingController.nextFastTravelTicks(fastTicks, ema, false, 7.0D);
        }
        assertEquals(0, fastTicks, "Stopped player must return to 0 fast-travel ticks");
    }

    @Test
    @DisplayName("Category dampability damps transient categories only unless dampAnimals is enabled")
    void categoryDampabilityContract() {
        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.MONSTER, false));
        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.AMBIENT, false));
        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.WATER_AMBIENT, false));
        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.UNDERGROUND_WATER_CREATURE, false));
        assertFalse(SpawnPacingController.isCategoryTravelDampable(MobCategory.CREATURE, false));
        assertTrue(SpawnPacingController.isCategoryTravelDampable(MobCategory.CREATURE, true));
        assertFalse(SpawnPacingController.isCategoryTravelDampable(MobCategory.MISC, true));
    }

    @Test
    @DisplayName("Farm-safe nearby check damps only when EVERY nearby non-spectator player is fast-traveling")
    void farmSafeNearbyPlayerCheck() {
        final ServerPlayer flyer = mockPlayer(10.0D, 10.0D, false, true);
        final ServerPlayer afkFarmer = mockPlayer(50.0D, 10.0D, false, false);
        final ServerPlayer farFarmer = mockPlayer(300.0D, 10.0D, false, false);
        final ServerPlayer spectator = mockPlayer(12.0D, 12.0D, true, false);

        final ReferenceList<ServerPlayer> onlyFlyer = new ReferenceList<>(new ServerPlayer[0]);
        onlyFlyer.add(flyer);
        onlyFlyer.add(spectator);
        assertTrue(
            SpawnPacingController.areAllNearbyPlayersFastTraveling(0, 0, onlyFlyer, null, 7.0D, 20),
            "Flyer + spectator only must damp transient spawns"
        );

        final ReferenceList<ServerPlayer> flyerAndFarmer = new ReferenceList<>(new ServerPlayer[0]);
        flyerAndFarmer.add(flyer);
        flyerAndFarmer.add(afkFarmer);
        assertFalse(
            SpawnPacingController.areAllNearbyPlayersFastTraveling(0, 0, flyerAndFarmer, null, 7.0D, 20),
            "Stationary AFK farmer within 128b MUST preserve 100% vanilla spawning"
        );

        assertTrue(
            SpawnPacingController.areAllNearbyPlayersFastTraveling(0, 0, null, List.of(flyer, farFarmer), 7.0D, 20),
            "Stationary player > 136b away must not block damping for a chunk only near a flyer"
        );

        assertFalse(
            SpawnPacingController.areAllNearbyPlayersFastTraveling(0, 0, null, List.of(farFarmer), 7.0D, 20),
            "Chunk with zero nearby non-spectator players returns false"
        );
    }

    @Test
    @DisplayName("Short-term per-region spawn rate limiter is unthrottled below enterMspt and bounds per-tick/per-second above")
    void shortTermRateLimiterBudgetContract() {
        assertEquals(
            Integer.MAX_VALUE,
            SpawnPacingController.computeRemainingTickBudget(false, 30.0D, 16, 64, 55.0D, 60, 10)
        );
        assertEquals(
            Integer.MAX_VALUE,
            SpawnPacingController.computeRemainingTickBudget(true, 30.0D, 16, 64, 29.9D, 60, 10),
            "Healthy region (< enterMspt) must experience 0% throttling"
        );
        assertEquals(
            16,
            SpawnPacingController.computeRemainingTickBudget(true, 30.0D, 16, 64, 30.0D, 0, 0)
        );
        assertEquals(
            6,
            SpawnPacingController.computeRemainingTickBudget(true, 30.0D, 16, 64, 42.0D, 58, 2),
            "Rolling 20-tick window remainder (64-58=6) clamps below per-tick remainder (16-2=14)"
        );
        assertEquals(
            0,
            SpawnPacingController.computeRemainingTickBudget(true, 30.0D, 16, 64, 42.0D, 64, 0)
        );
    }

    @Test
    @DisplayName("Travel spawn damping stays inactive on healthy 20 TPS regions and engages only under MSPT or entity pressure")
    void travelSpawnDampingPressureGateContract() {
        // Healthy 20 TPS region (< 30 ms MSPT and < 400 entities) -> 0% vanilla deviation
        assertFalse(
            SpawnPacingController.isTravelDampingActive(true, 30.0D, 400, 12.5D, 120),
            "Healthy region below both MSPT and entity thresholds must not damp travel spawns"
        );
        // Disabled config always returns false even under heavy pressure
        assertFalse(
            SpawnPacingController.isTravelDampingActive(false, 30.0D, 400, 55.0D, 1000),
            "Disabled travel spawn damping must stay off under load"
        );
        // MSPT threshold engages damping even with low entity count
        assertTrue(
            SpawnPacingController.isTravelDampingActive(true, 30.0D, 400, 30.0D, 50),
            "MSPT >= enterMspt must engage travel spawn damping"
        );
        // Entity-count threshold engages damping even with low MSPT
        assertTrue(
            SpawnPacingController.isTravelDampingActive(true, 30.0D, 400, 10.0D, 400),
            "Region entity count >= enterEntities must engage travel spawn damping"
        );
        // Entity-count trigger = 0 disables entity trigger while keeping MSPT trigger
        assertFalse(
            SpawnPacingController.isTravelDampingActive(true, 30.0D, 0, 10.0D, 5000),
            "enterEntities == 0 must disable entity-count trigger"
        );
        // enterMspt == 0.0 opts into always-active damping when enabled
        assertTrue(
            SpawnPacingController.isTravelDampingActive(true, 0.0D, 400, 5.0D, 10),
            "enterMspt == 0.0 must engage immediately when enabled"
        );
        // Non-finite MSPT falls back safely to entity-count gate only
        assertFalse(SpawnPacingController.isTravelDampingActive(true, 30.0D, 400, Double.NaN, 100));
        assertTrue(SpawnPacingController.isTravelDampingActive(true, 30.0D, 400, Double.NaN, 400));

        // Fail-closed validation bounds on new GoldLeafConfig fields
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertTrue(defaults.entities.travelSpawnDampingEnabled);
        assertEquals(30.0D, defaults.entities.travelSpawnDampingEnterMspt);
        assertEquals(400, defaults.entities.travelSpawnDampingEnterEntities);

        final GoldLeafConfig badMspt = new GoldLeafConfig();
        badMspt.entities.travelSpawnDampingEnterMspt = -1.0D;
        assertThrows(ConfigurateException.class, badMspt::validate);

        final GoldLeafConfig badEntities = new GoldLeafConfig();
        badEntities.entities.travelSpawnDampingEnterEntities = -5;
        assertThrows(ConfigurateException.class, badEntities::validate);
    }

    @Test
    @DisplayName("GoldLeafConfig validates Track A & Track B parameter bounds fail-closed")
    void configValidationRejectsOutOfRangeTrackABFields() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.entities.travelSpawnDampingSpeedBps = 1.0D;
        assertThrows(ConfigurateException.class, cfg::validate);

        final GoldLeafConfig cfg2 = new GoldLeafConfig();
        cfg2.entities.regionSpawnRateLimitEnterMspt = 2.0D;
        assertThrows(ConfigurateException.class, cfg2::validate);

        final GoldLeafConfig cfg3 = new GoldLeafConfig();
        cfg3.entities.parallelPathfindingMaxNodes = 16;
        assertThrows(ConfigurateException.class, cfg3::validate);

        final GoldLeafConfig cfg4 = new GoldLeafConfig();
        cfg4.threading.intraRegionReadFanoutMaxWorkers = 0; // auto-scale allowed!
        cfg4.entities.parallelMobEngineMaxWorkers = 0; // auto-scale allowed!
        try {
            cfg4.validate();
        } catch (final ConfigurateException e) {
            throw new AssertionError("maxWorkers=0 auto-scale must validate cleanly", e);
        }
    }

    private static ServerPlayer mockPlayer(
        final double x,
        final double z,
        final boolean spectator,
        final boolean fastTraveling
    ) {
        final ServerPlayer player = mock(ServerPlayer.class);
        when(player.getX()).thenReturn(x);
        when(player.getZ()).thenReturn(z);
        when(player.isSpectator()).thenReturn(spectator);
        when(player.goldleaf$isFastTraveling(7.0D, 20)).thenReturn(fastTraveling);
        return player;
    }
}
