package dev.leafcraft.goldleaf.network;

import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.flag.FeatureFlags;
import org.bukkit.support.RegistryHelper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link BroadcastLodController} pressure-gated hysteresis transitions,
 * Ring 1/2/3 distance classification and decimation strides, combat/vehicle Ring-1 pinning,
 * and critical-packet bypass ({@code goldleaf-ADR-036}, {@code goldleaf-ADR-051}, {@code S-001}).
 *
 * @governedBy goldleaf-ADR-036, goldleaf-ADR-051, goldleaf-ADR-009, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
@org.bukkit.support.environment.VanillaFeature
class BroadcastLodControllerTest {

    @Test
    void hysteresisEngagesAndExitsWithoutFlapping() {
        final BroadcastLodController ctrl = new BroadcastLodController();

        // Normal gameplay below thresholds stays NORMAL
        ctrl.beginTrackerTickWithConfig(50, 12.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertEquals(BroadcastLodController.Mode.NORMAL, ctrl.mode());
        assertFalse(ctrl.isLodActiveForViewerCount(50));

        // Crossing enter viewers engages CROWD_LOD
        ctrl.beginTrackerTickWithConfig(130, 18.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());
        assertFalse(ctrl.isSevereLoad());
        assertEquals(2, ctrl.ring2Stride()); // 10 Hz moderate load

        // Inside deadband (110 viewers, 20 ms): must stay in CROWD_LOD (no flapping)
        ctrl.beginTrackerTickWithConfig(110, 20.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());

        // Severe load (>= 2x enterViewers or >= enterMspt + 10): Ring 2 drops to 5 Hz (stride 4)
        ctrl.beginTrackerTickWithConfig(300, 42.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertTrue(ctrl.isSevereLoad());
        assertEquals(4, ctrl.ring2Stride());

        // Dropping viewers below exit while MSPT still high stays in CROWD_LOD
        ctrl.beginTrackerTickWithConfig(80, 28.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());

        // Both below exit thresholds returns cleanly to NORMAL (first tick sees previous peak=80)
        ctrl.beginTrackerTickWithConfig(80, 18.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertEquals(BroadcastLodController.Mode.NORMAL, ctrl.mode());
        assertFalse(ctrl.isSevereLoad());
    }

    @Test
    void classifiesCriticalPacketsForBypassAndCosmeticPacketsForLod() {
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundAddEntityPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundRemoveEntitiesPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundTeleportEntityPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundEntityPositionSyncPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundSetEntityDataPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundSetEquipmentPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundHurtAnimationPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundEntityEventPacket.class)));
        assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(mock(ClientboundAnimatePacket.class)));

        final ClientboundMoveEntityPacket.Pos movePos = mock(ClientboundMoveEntityPacket.Pos.class);
        when(movePos.hasPosition()).thenReturn(true);
        final ClientboundMoveEntityPacket.Rot moveRot = new ClientboundMoveEntityPacket.Rot(1, (byte) 4, (byte) 0, true);
        assertEquals(BroadcastLodController.PACKET_COSMETIC_POS, BroadcastLodController.classifyPacket(movePos));
        assertEquals(BroadcastLodController.PACKET_COSMETIC_STATELESS, BroadcastLodController.classifyPacket(moveRot));
        assertEquals(BroadcastLodController.PACKET_COSMETIC_STATELESS, BroadcastLodController.classifyPacket(mock(ClientboundRotateHeadPacket.class)));
        assertEquals(BroadcastLodController.PACKET_COSMETIC_STATELESS, BroadcastLodController.classifyPacket(mock(ClientboundSetEntityMotionPacket.class)));
    }

    @Test
    void enforcesRingRadiiCombatPinningAndExactTickStrides() {
        final BroadcastLodController ctrl = new BroadcastLodController();
        ctrl.beginTrackerTickWithConfig(300, 35.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);

        // Unpinned entity rings
        assertEquals(BroadcastLodController.RING_1, ctrl.ringForDistanceSq(20.0D * 20.0D, false));
        assertEquals(BroadcastLodController.RING_2, ctrl.ringForDistanceSq(40.0D * 40.0D, false));
        assertEquals(BroadcastLodController.RING_3, ctrl.ringForDistanceSq(80.0D * 80.0D, false));

        // Combat/vehicle pinned entity promotes 24-64b to Ring 1 (20 Hz)
        assertEquals(BroadcastLodController.RING_1, ctrl.ringForDistanceSq(40.0D * 40.0D, true));
        assertEquals(BroadcastLodController.RING_2, ctrl.ringForDistanceSq(80.0D * 80.0D, true));

        final LivingEntity hurtMob = mock(LivingEntity.class);
        hurtMob.hurtTime = 5;
        assertTrue(BroadcastLodController.isCombatOrVehiclePinned(hurtMob));

        final LivingEntity calmMob = mock(LivingEntity.class);
        calmMob.hurtTime = 0;
        when(calmMob.isSwinging()).thenReturn(false);
        calmMob.tickCount = 500;
        when(calmMob.getLastHurtByMobTimestamp()).thenReturn(100);
        when(calmMob.getLastHurtMobTimestamp()).thenReturn(100);
        assertFalse(BroadcastLodController.isCombatOrVehiclePinned(calmMob));

        // Over 20 ticks at severe load: Ring 1 delivers 20/20, Ring 2 delivers 5/20, Ring 3 delivers 2/20
        int r1Hits = 0, r2Hits = 0, r3Hits = 0;
        for (long t = 0; t < 20; t++) {
            if (ctrl.shouldDeliverToRing(BroadcastLodController.RING_1, 7, t)) r1Hits++;
            if (ctrl.shouldDeliverToRing(BroadcastLodController.RING_2, 7, t)) r2Hits++;
            if (ctrl.shouldDeliverToRing(BroadcastLodController.RING_3, 7, t)) r3Hits++;
        }
        assertEquals(20, r1Hits);
        assertEquals(5, r2Hits);
        assertEquals(2, r3Hits);
        assertEquals(24.0D * 24.0D, ctrl.ring1RadiusSq());
        assertEquals(64.0D * 64.0D, ctrl.ring2RadiusSq());
    }

    @Test
    void defaultConfigThresholdsPreserveTierAAndWaveGroupBoundsFastPassIsExact() {
        final dev.leafcraft.goldleaf.config.GoldLeafConfig defaults =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        assertTrue(defaults.network.broadcastLodEnabled);
        assertEquals(512, defaults.network.broadcastLodEnterViewers);
        assertEquals(384, defaults.network.broadcastLodExitViewers);
        assertEquals(30.0D, defaults.network.broadcastLodEnterMspt);

        final SharedBroadcastPacketEncoder.WaveViewerGroup group = new SharedBroadcastPacketEncoder.WaveViewerGroup();
        assertFalse(group.isWithinHorizontalRadiusSq(0.0D, 0.0D, 24.0D * 24.0D),
            "Unbounded group must fail closed and never skip LOD");

        group.minViewerX = -10.0D;
        group.maxViewerX = 10.0D;
        group.minViewerZ = -8.0D;
        group.maxViewerZ = 8.0D;
        group.hasViewerBounds = true;

        // Entity at origin: furthest AABB corner is (10, 8) -> distSq = 164 <= 576 (24^2)
        assertTrue(group.isWithinHorizontalRadiusSq(0.0D, 0.0D, 24.0D * 24.0D));
        // Entity at (20, 0): furthest AABB corner is (-10, 8) -> dx=30, dz=8 -> distSq=964 > 576
        assertFalse(group.isWithinHorizontalRadiusSq(20.0D, 0.0D, 24.0D * 24.0D));
        // Combat-pinned Ring-2 radius (64^2 = 4096): distSq=964 <= 4096
        assertTrue(group.isWithinHorizontalRadiusSq(20.0D, 0.0D, 64.0D * 64.0D));

        group.clearRefs();
        assertFalse(group.hasViewerBounds);
        assertFalse(group.isWithinHorizontalRadiusSq(0.0D, 0.0D, 24.0D * 24.0D));
    }
}
