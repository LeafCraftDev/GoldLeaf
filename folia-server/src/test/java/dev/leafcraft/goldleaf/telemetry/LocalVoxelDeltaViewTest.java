package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.audit.RegionAuditRing;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link LocalVoxelDeltaService} and {@link RegionAuditRing#forEachRecentInAabb}
 * ({@code goldleaf-ADR-056} {@code KTELEM-04}, {@code REQ-GL-OPS-010}, {@code S-005}).
 */
final class LocalVoxelDeltaViewTest {

    @Test
    void queriesRegionAuditRingTailWithSpatialBloomShortCircuitAndEffectiveOverridePrecedence() {
        final GoldLeafConfig.Telemetry.Kinematics cfg = new GoldLeafConfig.Telemetry.Kinematics();
        cfg.enabled = true;
        cfg.ringSlots = 128;
        cfg.slabPoolMaxMb = 4;

        try (GoldLeafKinematicTelemetryService service = new GoldLeafKinematicTelemetryService(cfg)) {
            service.registerSyncObserver((slot, frame) -> {});
            final int worldSlot = service.registerWorld("minecraft:overworld");
            assertTrue(worldSlot > 0);
            final int playerSlot = service.enrollPlayer(UUID.randomUUID(), 770, 0);

            // Attach a RegionAuditRing to the worldSlot (history.actions.enabled = true path).
            final RegionAuditRing auditRing = new RegionAuditRing("minecraft:overworld", 0, 0, 1024);
            service.attachRegionAuditRing(worldSlot, auditRing);

            // Offer block mutations in chunk (0,0) at tick 100 and distant chunk (10,10) at tick 101.
            assertTrue(
                auditRing.offer(
                    100L, 4, 64, 4, 1, LcauArchiveFormat.ACTION_BLOCK_PLACE, 0, 42, 0, 0L));
            assertTrue(
                auditRing.offer(
                    101L, 165, 64, 165, 1, LcauArchiveFormat.ACTION_BLOCK_BREAK, 42, 0, 0, 0L));

            // Query AABB in chunk (0,0): finds exact mutation and skips tick 101 via O(1) Bloom mask.
            final AtomicInteger seen = new AtomicInteger();
            final AtomicInteger lastNewState = new AtomicInteger(-1);
            final int count =
                service.forEachRecentVoxelDelta(
                    worldSlot,
                    0,
                    60,
                    0,
                    15,
                    70,
                    15,
                    -1L,
                    (tick, seq, x, y, z, oldState, newState, flags) -> {
                        seen.incrementAndGet();
                        lastNewState.set(newState);
                    });
            assertEquals(1, count);
            assertEquals(1, seen.get());
            assertEquals(42, lastNewState.get());

            // Query completely untouched chunk (50,50): O(1) Bloom short-circuit returns 0 hits.
            final int emptyHits =
                service.forEachRecentVoxelDelta(
                    worldSlot, 800, 60, 800, 815, 70, 815, -1L, (t, s, x, y, z, o, n, f) -> {});
            assertEquals(0, emptyHits);

            // Query with sinceMutationSeq == 0 skips seq 0 cleanly.
            final int afterSeq0 =
                service.forEachRecentVoxelDelta(
                    worldSlot, 0, 60, 0, 15, 70, 15, 0L, (t, s, x, y, z, o, n, f) -> {});
            assertEquals(0, afterSeq0);

            // Detach audit ring -> falls back seamlessly to standalone off-heap VoxelDeltaRing.
            service.detachRegionAuditRing(worldSlot, auditRing);
            service.recordVoxelDelta(worldSlot, 102L, 8, 65, 8, 0, 77, 1);
            final AtomicInteger standaloneState = new AtomicInteger(-1);
            assertEquals(
                1,
                service.forEachRecentVoxelDelta(
                    worldSlot,
                    0,
                    60,
                    0,
                    15,
                    70,
                    15,
                    -1L,
                    (t, s, x, y, z, o, n, f) -> standaloneState.set(n)));
            assertEquals(77, standaloneState.get());

            // EffectiveCollisionResolver overrides published Tier 1 state per viewer (KTELEM-04).
            service.setPublishedBlockStateProvider((ws, x, y, z) -> 10);
            final KinematicTelemetryService.EffectiveCollisionResolver resolver =
                (actorSlot, ws, x, y, z) -> (actorSlot == playerSlot && x == 8 && y == 65 && z == 8) ? 99 : -1;
            service.registerEffectiveCollisionResolver(resolver);
            assertEquals(99, service.resolveEffectiveBlockState(playerSlot, worldSlot, 8, 65, 8));
            assertEquals(10, service.resolveEffectiveBlockState(playerSlot, worldSlot, 9, 65, 8));
            service.unregisterEffectiveCollisionResolver(resolver);
            assertEquals(10, service.resolveEffectiveBlockState(playerSlot, worldSlot, 8, 65, 8));
        }
    }
}
