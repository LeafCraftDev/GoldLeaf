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
        assertFalse(group.isOutsideHorizontalRadiusSq(0.0D, 0.0D, 24.0D * 24.0D));
        // Entity at (20, 0): furthest AABB corner is (-10, 8) -> dx=30, dz=8 -> distSq=964 > 576,
        // nearest AABB point is (10, 0) -> distSq=100 <= 576 (partially inside Ring 1)
        assertFalse(group.isWithinHorizontalRadiusSq(20.0D, 0.0D, 24.0D * 24.0D));
        assertFalse(group.isOutsideHorizontalRadiusSq(20.0D, 0.0D, 24.0D * 24.0D));
        // Entity at (35, 0): nearest AABB point is (10, 0) -> distSq=625 > 576 (100% outside Ring 1)
        assertTrue(group.isOutsideHorizontalRadiusSq(35.0D, 0.0D, 24.0D * 24.0D));
        assertTrue(group.hasZeroFallbackViewers());
        // Combat-pinned Ring-2 radius (64^2 = 4096): distSq=964 <= 4096
        assertTrue(group.isWithinHorizontalRadiusSq(20.0D, 0.0D, 64.0D * 64.0D));

        group.clearRefs();
        assertFalse(group.hasViewerBounds);
        assertFalse(group.isWithinHorizontalRadiusSq(0.0D, 0.0D, 24.0D * 24.0D));
        assertFalse(group.isOutsideHorizontalRadiusSq(100.0D, 100.0D, 24.0D * 24.0D),
            "Unbounded group must fail closed and never O(1)-drop");
    }

    @Test
    void liveBeginTrackerTickDebouncesTransientMsptSpikesBeforeEnteringLod() {
        final BroadcastLodController ctrl = new BroadcastLodController();
        // 39 ticks (< 2 s) of high MSPT below enterViewers (512) must stay NORMAL
        for (int i = 0; i < 39; i++) {
            ctrl.beginTrackerTick(200, 35.0D);
        }
        assertEquals(BroadcastLodController.Mode.NORMAL, ctrl.mode());

        // Single drop below enterMspt resets debounce counter
        ctrl.beginTrackerTick(200, 20.0D);
        ctrl.beginTrackerTick(200, 35.0D);
        assertEquals(BroadcastLodController.Mode.NORMAL, ctrl.mode());

        // 40 consecutive overloaded ticks (2 s sustained) engages CROWD_LOD
        for (int i = 0; i < 39; i++) {
            ctrl.beginTrackerTick(200, 35.0D);
        }
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());

        // Viewer count >= enterViewers still engages immediately on first tick
        ctrl.reset();
        ctrl.beginTrackerTick(600, 10.0D);
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());
    }

    @Test
    void chunkLodPartitionClearsAllReferencesAndDormantParkStridesStormBuckets() {
        final SharedBroadcastPacketEncoder.ChunkLodPartition part = new SharedBroadcastPacketEncoder.ChunkLodPartition();
        part.ring1Group = new SharedBroadcastPacketEncoder.WaveViewerGroup();
        part.ring2Group = new SharedBroadcastPacketEncoder.WaveViewerGroup();
        part.ring3Group = new SharedBroadcastPacketEncoder.WaveViewerGroup();
        part.ring2ViewerCount = 120;
        part.ring3ViewerCount = 80;
        part.clearRefs();
        assertEquals(0, part.ring2ViewerCount);
        assertEquals(0, part.ring3ViewerCount);
        assertTrue(part.ring1Group == null && part.ring2Group == null && part.ring3Group == null);

        // DormantTrackerPark storm-bucket stride vs non-storm immediate unpark
        final DormantTrackerPark park = new DormantTrackerPark();
        final io.papermc.paper.threadedregions.RegionizedWorldData worldData =
            mock(io.papermc.paper.threadedregions.RegionizedWorldData.class);
        worldData.trackerEntities = new ca.spottedleaf.moonrise.common.list.ReferenceList<>(
            new net.minecraft.world.entity.Entity[0]
        );
        final ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk chunk =
            mock(ca.spottedleaf.moonrise.common.misc.NearbyPlayers.TrackedChunk.class);
        final ca.spottedleaf.moonrise.common.list.ReferenceList<net.minecraft.server.level.ServerPlayer> viewers =
            new ca.spottedleaf.moonrise.common.list.ReferenceList<>(new net.minecraft.server.level.ServerPlayer[0]);
        viewers.add(mock(net.minecraft.server.level.ServerPlayer.class));
        when(chunk.getPlayers(ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.VIEW_DISTANCE))
            .thenReturn(viewers);
        when(chunk.goldleaf$getViewDistanceUpdateCount()).thenReturn(1L);

        final long chunkKey = 0L;
        for (int i = 0; i < 4; i++) {
            final net.minecraft.world.entity.Entity e = mock(net.minecraft.world.entity.Entity.class);
            when(e.getId()).thenReturn(1000 + i);
            when(e.isRemoved()).thenReturn(false);
            worldData.trackerEntities.add(e);
            assertTrue(park.park(worldData, e, chunkKey, chunk, 1L));
        }
        assertEquals(4, park.totalParkedCount());

        // Mutate viewer count on non-stride tick (tick=1, threshold=4 -> storm bucket stays parked)
        when(chunk.goldleaf$getViewDistanceUpdateCount()).thenReturn(2L);
        assertEquals(0, park.unparkDirtyChunks(worldData, 1L, 4),
            "Storm bucket with steady viewers must wait for 20-tick stride");
        assertEquals(4, park.totalParkedCount());

        // On 20-tick stride boundary (tick=20), storm bucket unparks cleanly
        assertEquals(4, park.unparkDirtyChunks(worldData, 20L, 4));
        assertEquals(0, park.totalParkedCount());
        assertEquals(4, worldData.trackerEntities.size());
    }

    @Test
    void uplinkBudgetHysteresisCombatPinRadiusAndSevereSwingDecimation() {
        final dev.leafcraft.goldleaf.config.GoldLeafConfig defaults =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        assertTrue(defaults.network.nettyPooledAllocator);
        assertEquals(24, defaults.network.broadcastLodCombatPinRadius);
        assertEquals(0, defaults.network.uplinkBudgetMbps);

        final BroadcastLodController ctrl = new BroadcastLodController();
        // Below 75% of 850 Mbps (637.5 Mbps) with low viewers/MSPT stays NORMAL
        ctrl.beginTrackerTickWithBandwidth(100, 12.0D, true, 512, 384, 30.0D, 22.0D, 24, 64, 24, 850, 500.0D);
        assertEquals(BroadcastLodController.Mode.NORMAL, ctrl.mode());
        assertFalse(ctrl.isSevereLoad());
        assertEquals(
            BroadcastLodController.PACKET_CRITICAL,
            ctrl.classifyPacketForCurrentLoad(mock(net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket.class))
        );

        // Crossing 75% (640 Mbps) engages CROWD_LOD (moderate) even with low CPU MSPT
        ctrl.beginTrackerTickWithBandwidth(100, 12.0D, true, 512, 384, 30.0D, 22.0D, 24, 64, 24, 850, 640.0D);
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());
        assertFalse(ctrl.isSevereLoad());
        // With combatPinRadius=24, 40b combat entity stays in Ring 2 while <=24b stays Ring 1 lossless
        assertEquals(BroadcastLodController.RING_1, ctrl.ringForDistanceSq(20.0D * 20.0D, true));
        assertEquals(BroadcastLodController.RING_2, ctrl.ringForDistanceSq(40.0D * 40.0D, true));

        // Crossing 90% (770 Mbps) engages severeLoad -> distant swings/animations decimate while hurt stays critical
        ctrl.beginTrackerTickWithBandwidth(100, 12.0D, true, 512, 384, 30.0D, 22.0D, 24, 64, 24, 850, 770.0D);
        assertTrue(ctrl.isSevereLoad());
        assertEquals(
            BroadcastLodController.PACKET_COSMETIC_STATELESS,
            ctrl.classifyPacketForCurrentLoad(mock(net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket.class))
        );
        assertEquals(
            BroadcastLodController.PACKET_COSMETIC_STATELESS,
            ctrl.classifyPacketForCurrentLoad(mock(ClientboundAnimatePacket.class))
        );
        assertEquals(
            BroadcastLodController.PACKET_CRITICAL,
            ctrl.classifyPacketForCurrentLoad(mock(ClientboundHurtAnimationPacket.class))
        );

        // Deadband (65% = 552.5 Mbps): stays in CROWD_LOD without flapping
        ctrl.beginTrackerTickWithBandwidth(100, 12.0D, true, 512, 384, 30.0D, 22.0D, 24, 64, 24, 850, 552.5D);
        assertEquals(BroadcastLodController.Mode.CROWD_LOD, ctrl.mode());
        assertFalse(ctrl.isSevereLoad());

        // Dropping <= 60% (500 Mbps) returns cleanly to NORMAL
        ctrl.beginTrackerTickWithBandwidth(100, 12.0D, true, 512, 384, 30.0D, 22.0D, 24, 64, 24, 850, 500.0D);
        assertEquals(BroadcastLodController.Mode.NORMAL, ctrl.mode());
    }
}
