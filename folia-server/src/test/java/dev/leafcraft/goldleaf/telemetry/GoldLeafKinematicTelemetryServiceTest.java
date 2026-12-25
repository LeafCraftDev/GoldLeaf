package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.kinematics.ImpulseTeleport40B;
import io.github.dailystruggle.anvil.kinematics.TransactionWatermark16B;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 tests for {@link GoldLeafKinematicTelemetryService} and {@link GoldLeafConfig}
 * {@code telemetry.kinematics.*} fail-closed bounds ({@code goldleaf-ADR-056}
 * {@code KTELEM-01..09}, {@code REQ-GL-OPS-010}).
 */
final class GoldLeafKinematicTelemetryServiceTest {

    @Test
    void defaultOffAndInactiveUntilConsumerSubscribes() {
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        assertFalse(cfg.telemetry.kinematics.enabled);
        try (GoldLeafKinematicTelemetryService disabled =
            new GoldLeafKinematicTelemetryService(cfg.telemetry.kinematics)) {
            assertFalse(disabled.isKinematicTelemetryEnabled());
            assertFalse(disabled.isKinematicTelemetryActive());
            assertEquals(-1, disabled.enrollPlayer(UUID.randomUUID(), 770, 0));
            assertNull(disabled.openAsyncStream("test", KinematicTelemetryService.StreamFilter.allActors()));
        }

        cfg.telemetry.kinematics.enabled = true;
        try (GoldLeafKinematicTelemetryService enabled =
            new GoldLeafKinematicTelemetryService(cfg.telemetry.kinematics)) {
            assertTrue(enabled.isKinematicTelemetryEnabled());
            assertFalse(enabled.isKinematicTelemetryActive()); // no consumers yet => ~0 ns idle bypass

            final KinematicTelemetryService.KinematicFrameObserver obs = (slot, frame) -> {};
            assertTrue(enabled.registerSyncObserver(obs));
            assertTrue(enabled.isKinematicTelemetryActive());
            assertTrue(enabled.unregisterSyncObserver(obs));
            assertFalse(enabled.isKinematicTelemetryActive());
        }
    }

    @Test
    void configValidationRejectsOutOfRangeOrNonPowerOfTwoBoundsFailClosed() {
        final GoldLeafConfig badRing = GoldLeafConfig.defaults();
        badRing.telemetry.kinematics.ringSlots = 300;
        assertThrows(ConfigurateException.class, badRing::validate);

        final GoldLeafConfig badPool = GoldLeafConfig.defaults();
        badPool.telemetry.kinematics.slabPoolMaxMb = 2;
        assertThrows(ConfigurateException.class, badPool::validate);

        final GoldLeafConfig badRewind = GoldLeafConfig.defaults();
        badRewind.telemetry.kinematics.combatRewindMaxMs = 250;
        assertThrows(ConfigurateException.class, badRewind::validate);

        final GoldLeafConfig badRadius = GoldLeafConfig.defaults();
        badRadius.telemetry.kinematics.hardCollidingVehicleRadiusBlocks = 100;
        assertThrows(ConfigurateException.class, badRadius::validate);
    }

    @Test
    void actorMetadataTagsNonPlayerCapHardCollidingVehiclesObserverQuarantineAndTeardown() {
        final GoldLeafConfig.Telemetry.Kinematics cfg = new GoldLeafConfig.Telemetry.Kinematics();
        cfg.enabled = true;
        cfg.ringSlots = 128;
        cfg.slabPoolMaxMb = 4;
        cfg.maxTrackedNonPlayerActors = 2;
        cfg.hardCollidingVehicleRadiusBlocks = 16;
        cfg.maxSyncObservers = 2;
        cfg.maxAsyncConsumers = 2;

        try (GoldLeafKinematicTelemetryService service = new GoldLeafKinematicTelemetryService(cfg)) {
            final UUID playerUuid = UUID.randomUUID();
            final int pSlot =
                service.enrollPlayer(
                    playerUuid,
                    770,
                    KinematicTelemetryService.CLIENT_FLAG_BEDROCK_GEYSER
                        | KinematicTelemetryService.CLIENT_FLAG_PROXY_REWRITTEN
                );
            assertTrue(pSlot > 0);
            assertEquals(pSlot, service.actorSlotFor(playerUuid));

            // Immutable ActorMetadata + bounded <= 8 tags (KTELEM-09).
            for (int i = 0; i < KinematicTelemetryService.MAX_ACTOR_TAGS; i++) {
                assertTrue(service.setActorTag(playerUuid, "k" + i, "v" + i));
            }
            assertFalse(service.setActorTag(playerUuid, "k8", "overflow"));
            assertFalse(service.setActorTag(playerUuid, "x".repeat(65), "too-long"));
            final KinematicTelemetryService.ActorMetadata meta = service.actorMetadata(pSlot);
            assertNotNull(meta);
            assertEquals(770, meta.clientProtocolVersion());
            assertTrue(meta.isBedrockGeyser());
            assertTrue(meta.isProxyRewritten());
            assertEquals(8, meta.tags().size());

            // Throwing sync observer is quarantined after 1 throw; healthy observer continues (KTELEM-05, S-004).
            final AtomicInteger healthyHits = new AtomicInteger();
            final AtomicInteger throwingHits = new AtomicInteger();
            assertTrue(
                service.registerSyncObserver(
                    (slot, frame) -> {
                        throwingHits.incrementAndGet();
                        throw new RuntimeException("boom");
                    }));
            assertTrue(service.registerSyncObserver((slot, frame) -> healthyHits.incrementAndGet()));

            // Async SPMC stream drain.
            final var sub =
                service.openAsyncStream(
                    "sleuth", KinematicTelemetryService.StreamFilter.playersOnly());
            assertNotNull(sub);

            // Auto-track hard-colliding vehicles within radius & cap (never evicting player).
            assertFalse(service.maybeAutoTrackHardCollidingVehicle(UUID.randomUUID(), 20.0 * 20.0));
            assertTrue(service.maybeAutoTrackHardCollidingVehicle(UUID.randomUUID(), 10.0 * 10.0));
            assertTrue(service.maybeAutoTrackHardCollidingVehicle(UUID.randomUUID(), 5.0 * 5.0));
            assertFalse(service.maybeAutoTrackHardCollidingVehicle(UUID.randomUUID(), 4.0 * 4.0));
            assertEquals(1L, service.actorCapRejectionsTotal());
            assertEquals(pSlot, service.actorSlotFor(playerUuid)); // player never evicted

            // Capture 2 frames + watermark + impulse + voxel delta + Tier 1 block box.
            service.recordOutboundTransactionWatermark(
                pSlot, 50, 7, 1234L, TransactionWatermark16B.FLAG_HAS_PENDING_INTERACTION);
            service.recordImpulse(
                pSlot,
                1000L,
                10L,
                ImpulseTeleport40B.IMPULSE_KIND_WIND_CHARGE,
                5,
                0,
                51,
                0.5f,
                1.0f,
                -0.5f,
                ImpulseTeleport40B.SOURCE_ENVIRONMENTAL);
            service.recordKinematicFrame(
                pSlot, 1000L, 10L, 0, 1.5, 64.0, -2.5, 90f, 0f, 50, 12000, 300, 1L, (byte) 0, 0L, 0,
                0, 0, 1);
            service.recordKinematicFrame(
                pSlot, 2000L, 11L, 0, 2.5, 64.0, -2.5, 90f, 0f, 50, 12000, 300, 1L, (byte) 0, 0L, 0,
                0, 0, 2);

            assertEquals(1, throwingHits.get());
            assertEquals(1L, service.quarantinedObserverCount());
            assertEquals(2, healthyHits.get());

            final var frameCursor = new KinematicTelemetryService.KinematicFrameCursor();
            assertTrue(service.readLatestFrame(pSlot, frameCursor));
            assertEquals(11L, frameCursor.serverTick);
            assertEquals(2.5, frameCursor.x);

            final var wmCursor = new KinematicTelemetryService.TransactionWatermarkCursor();
            assertTrue(service.readLatestAckedWatermark(pSlot, wmCursor));
            assertEquals(1234L, wmCursor.regionMutationSeqAtSend);

            final var impCursor = new KinematicTelemetryService.ImpulseTeleportCursor();
            final AtomicInteger impCount = new AtomicInteger();
            assertEquals(
                1,
                service.forEachImpulseOrTeleport(
                    pSlot, 50, impCursor, c -> impCount.incrementAndGet()));
            assertEquals(1, impCount.get());

            final AtomicInteger drained = new AtomicInteger();
            assertEquals(2, sub.drain(frameCursor, f -> drained.incrementAndGet(), 16));
            assertEquals(2, drained.get());

            // Published Tier 1 block reads + EffectiveCollisionResolver override + VoxelDeltaRing.
            final int wSlot = service.registerWorld("minecraft:overworld");
            service.setPublishedBlockStateProvider((ws, x, y, z) -> (ws == wSlot && y == 64) ? 42 : 0);
            assertEquals(42, service.getPublishedBlockState(wSlot, 0, 64, 0));
            final int[] box = new int[8];
            assertEquals(8, service.readPublishedBlockBox(wSlot, 0, 64, 0, 1, 65, 1, box));
            assertEquals(42, box[0]);
            assertEquals(0, box[4]);

            service.registerEffectiveCollisionResolver((as, ws, x, y, z) -> x == 0 ? 99 : -1);
            assertEquals(99, service.resolveEffectiveBlockState(pSlot, wSlot, 0, 64, 0));
            assertEquals(42, service.resolveEffectiveBlockState(pSlot, wSlot, 1, 64, 0));

            service.recordVoxelDelta(wSlot, 11L, 0, 64, 0, 0, 42, 1);
            final AtomicInteger deltaHits = new AtomicInteger();
            assertEquals(
                1,
                service.forEachRecentVoxelDelta(
                    wSlot, -1, 63, -1, 1, 65, 1, -1L, (t, seq, x, y, z, o, n, fl) -> deltaHits.incrementAndGet()));
            assertEquals(1, deltaHits.get());

            sub.close();
            service.close();
            assertEquals(0, service.slabPool().activeLeaseCount());
            assertEquals(0L, service.slabPool().leasedBytes());
        }
    }
}
