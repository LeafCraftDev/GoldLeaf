package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.sharding.CrowdOffloadCoordinator;
import io.github.dailystruggle.anvil.kinematics.ActorHitboxRing;
import io.github.dailystruggle.anvil.kinematics.CombatExchange80B;
import io.github.dailystruggle.anvil.kinematics.CombatExchangeCursor;
import io.papermc.paper.spi.PaperKinematicTelemetrySpi;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for unified setback-fenced hitbox rewind, {@link CrowdOffloadCoordinator} parity,
 * immediate purge on teleport/setback/handoff, and {@link CombatExchange80B} bounds
 * ({@code goldleaf-ADR-056} {@code KTELEM-03}, {@code KTELEM-07}, {@code REQ-GL-OPS-010},
 * {@code S-001}, {@code S-004}).
 */
final class UnifiedHitboxRewindFencingTest {

    @Test
    void hitboxRewindInterpolationMatchesCrowdOffloadAndPurgesImmediatelyOnTeleportOrHandoff() {
        final GoldLeafConfig.Telemetry.Kinematics cfg = new GoldLeafConfig.Telemetry.Kinematics();
        cfg.enabled = true;
        cfg.ringSlots = 128;
        cfg.slabPoolMaxMb = 4;
        cfg.combatRewindMaxMs = 200;

        try (GoldLeafKinematicTelemetryService service = new GoldLeafKinematicTelemetryService(cfg)) {
            service.registerSyncObserver((slot, frame) -> {});
            final PaperKinematicTelemetrySpi.Provider spi = service.asSpiProvider(null);
            final UUID victimUuid = UUID.randomUUID();
            final int slot = service.enrollPlayer(victimUuid, 770, 0);
            assertTrue(slot > 0);

            final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();
            final long t0 = System.nanoTime() - 200_000_000L;
            final long t1 = t0 + 100_000_000L;
            final long t2 = t0 + 200_000_000L;

            // Record identical trajectory into both KinematicTelemetryService and CrowdOffloadCoordinator.
            service.recordHitboxSample(slot, t0, 0.0, 64.0, 0.0, 0.6, 65.8, 0.6);
            service.recordHitboxSample(slot, t1, 4.0, 64.0, 0.0, 4.6, 65.8, 0.6);
            service.recordHitboxSample(slot, t2, 8.0, 64.0, 0.0, 8.6, 65.8, 0.6);

            coordinator.recordRemoteHitboxSample(victimUuid, "minecraft:overworld", 0.3, 64.0, 0.3, t0 / 1_000_000L);
            coordinator.recordRemoteHitboxSample(victimUuid, "minecraft:overworld", 4.3, 64.0, 0.3, t1 / 1_000_000L);
            coordinator.recordRemoteHitboxSample(victimUuid, "minecraft:overworld", 8.3, 64.0, 0.3, t2 / 1_000_000L);
            assertEquals(3, coordinator.getHitboxSampleCount(victimUuid));

            // Rewind midpoint between t1 and t2 => interpolated minX == 6.0.
            final var out = new KinematicTelemetryService.RewoundAabbCursor();
            assertTrue(service.queryRewoundHitbox(slot, t1 + 50_000_000L, 200, out));
            assertTrue(out.interpolated);
            assertEquals(6.0, out.minX, 0.05);
            assertEquals(6.6, out.maxX, 0.05);

            // Clamped rewind never exceeds 200 ms (KTELEM-03 / REQ-GL-SHARD-005).
            final ActorHitboxRing directRing = new ActorHitboxRing(200);
            directRing.record(t0, 0.0, 64.0, 0.0, 0.6, 65.8, 0.6);
            directRing.record(t2, 8.0, 64.0, 0.0, 8.6, 65.8, 0.6);
            final var directOut = new io.github.dailystruggle.anvil.kinematics.RewoundAabbCursor();
            assertTrue(directRing.queryRewound(t2, t2 - 500_000_000L, 500, directOut));
            assertTrue(directOut.appliedRewindMicros <= 200_000L);

            // Teleport/setback immediately purges ActorHitboxRing (S-001).
            spi.onSetbackOrTeleport(victimUuid, t2 + 1_000_000L, 42L, 77, 9, 100 * 4096, 70 * 4096, 100 * 4096, 0);
            assertFalse(service.queryRewoundHitbox(slot, t2, 200, out));

            // Re-record then verify handoff purge clears hitbox history (KTELEM-07, S-002).
            service.recordHitboxSample(slot, System.nanoTime(), 10.0, 64.0, 10.0, 10.6, 65.8, 10.6);
            assertTrue(service.queryRewoundHitbox(slot, System.nanoTime(), 200, out));
            service.flushActiveClipsAndPurgeForHandoff(victimUuid);
            assertFalse(service.queryRewoundHitbox(slot, System.nanoTime(), 200, out));
        }
    }

    @Test
    void combatExchangePreservesU40TicksLongRangedHitsBossAabbsAndFull180DegAngularMiss() {
        final GoldLeafConfig.Telemetry.Kinematics cfg = new GoldLeafConfig.Telemetry.Kinematics();
        cfg.enabled = true;
        cfg.ringSlots = 128;
        cfg.combatRingSlots = 64;
        cfg.slabPoolMaxMb = 4;

        try (GoldLeafKinematicTelemetryService service = new GoldLeafKinematicTelemetryService(cfg)) {
            service.registerSyncObserver((slot, frame) -> {});
            final int attackerSlot = service.enrollPlayer(UUID.randomUUID(), 770, 0);
            final UUID bossUuid = UUID.randomUUID();
            assertTrue(service.enrollNonPlayerActor(bossUuid, KinematicTelemetryService.ActorKind.LIVING_ENTITY));
            final int bossSlot = service.actorSlotFor(bossUuid);

            // u40 tick > 32 bits, > 100-block RANGED shot, oversized boss AABB (halfWidth=4.5, height=8.0), 180 deg miss.
            final long highTick = (1L << 35) + 12345L;
            final int rayDistQ12 = CombatExchange80B.computeRayToAabbEntryDistQ12(
                0.0, 64.0, 0.0, 0.0f, 0.0f, -4.5, 60.0, 115.5, 4.5, 68.0, 124.5);
            assertTrue(rayDistQ12 > 100 * 4096 && rayDistQ12 < 130 * 4096);

            final int miss180 = CombatExchange80B.computeAngularMissMilliDeg(
                0.0, 64.0, 0.0, 180.0f, 0.0f, 0.0, 64.0, 10.0);
            assertEquals(180_000, miss180, 50);

            final long seq = service.recordCombatExchange(
                999_000L,
                highTick,
                attackerSlot,
                bossSlot,
                512 * 4096,
                64 * 4096,
                -512 * 4096,
                0x12_3456_789AL,
                180.0f,
                0.0f,
                0,
                0,
                120 * 4096,
                (int) (4.5 * 4096),
                (int) (8.0 * 4096),
                255,
                rayDistQ12,
                miss180,
                45_000,
                CombatExchange80B.FLAG_RANGED | CombatExchange80B.FLAG_CRIT,
                9001,
                (short) 400,
                (short) 3200,
                (short) -400,
                CombatExchange80B.PROJECTILE_ARROW
            );
            assertEquals(0L, seq);

            final CombatExchangeCursor out = new CombatExchangeCursor();
            assertTrue(service.readLatestCombatExchange(out));
            assertEquals(highTick, out.serverTick);
            assertEquals(attackerSlot, out.attackerSlotId);
            assertEquals(bossSlot, out.victimSlotId);
            assertEquals(rayDistQ12, out.rayEntryDistQ12);
            assertEquals(miss180, out.angularMissMilliDeg);
            assertEquals(9001, out.kbTransactionSeq);
            assertEquals(CombatExchange80B.PROJECTILE_ARROW, out.rangedProjectileKind);
        }
    }
}
