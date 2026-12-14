package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 lifecycle tests for {@link RegionEntitySlabState} and {@link EntitySlabTickCoordinator}
 * ({@code goldleaf-ADR-008}, {@code goldleaf-ADR-027}, {@code S-001}, {@code S-002}).
 */
class EntitySlabLifecycleTest {

    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @AfterEach
    void cleanup() {
        EntitySlabTickCoordinator.shutdownAll();
    }

    private static Entity mockPushableEntity(final AABB box) {
        final Entity entity = Mockito.mock(Entity.class);
        Mockito.when(entity.isRemoved()).thenReturn(false);
        Mockito.when(entity.isPushable()).thenReturn(true);
        Mockito.when(entity.getBoundingBox()).thenReturn(box);
        entity.goldleafSlabSlot = -1;
        entity.goldleafSlabState = null;
        return entity;
    }

    @Test
    void regionEntitySlabStateClampsCapacityCompactsOnSwapRemoveTracksOversizedAndClosesIdempotently() {
        final RegionEntitySlabState small = new RegionEntitySlabState(10);
        assertEquals(64, small.capacity(), "Capacity below 64 must clamp and align to 64");
        small.close();

        final RegionEntitySlabState aligned = new RegionEntitySlabState(100);
        assertEquals(128, aligned.capacity(), "Capacity must round up to 64-entity alignment");
        assertTrue(aligned.needsFullSync());

        // Clear needsFullSync via empty syncAllFrom so incremental registerEntity is active
        final io.papermc.paper.threadedregions.RegionizedWorldData worldData =
            Mockito.mock(io.papermc.paper.threadedregions.RegionizedWorldData.class);
        aligned.syncAllFrom(worldData);
        assertFalse(aligned.needsFullSync());
        assertEquals(0, aligned.count());

        final Entity e0 = mockPushableEntity(new AABB(0.0, 64.0, 0.0, 0.6, 65.8, 0.6));
        final Entity e1 = mockPushableEntity(new AABB(10.0, 64.0, 10.0, 15.0, 68.0, 15.0)); // halfW = 2.5 > 1.95 -> oversized
        final Entity e2 = mockPushableEntity(new AABB(20.0, 64.0, 20.0, 20.6, 65.8, 20.6));

        aligned.registerEntity(e0);
        aligned.registerEntity(e1);
        aligned.registerEntity(e2);
        assertEquals(3, aligned.count());
        assertEquals(0, e0.goldleafSlabSlot);
        assertEquals(1, e1.goldleafSlabSlot);
        assertEquals(2, e2.goldleafSlabSlot);
        assertSame(aligned, e0.goldleafSlabState);
        assertTrue(aligned.hasOversized(), "Oversized entity e1 must set hasOversized()");
        assertTrue((aligned.readLiveFlags(1) & EntityComputeSlab.FLAG_OVERSIZED) != 0);

        // Shrink e1 bounds via writeBounds -> clears FLAG_OVERSIZED and updates cx/cy/cz in liveIn
        aligned.writeBounds(1, 10.0, 64.0, 10.0, 10.8, 65.8, 10.8);
        assertFalse(aligned.hasOversized(), "Shrinking e1 below MAX_SAFE_HALF_EXTENT must clear oversizedCount");
        assertEquals(0, aligned.readLiveFlags(1) & EntityComputeSlab.FLAG_OVERSIZED);
        final long base1 = (long) EntityComputeSlab.ENTITY_IN_STRIDE;
        assertEquals(10.4f, aligned.liveIn().get(FLOAT_LE, base1), 1e-4f);

        // Grow e1 back to oversized, then unregister e1 -> swap-remove moves e2 into slot 1 and decrements oversizedCount
        aligned.writeBounds(1, 10.0, 64.0, 10.0, 16.0, 68.0, 16.0);
        assertTrue(aligned.hasOversized());
        aligned.unregisterEntity(e1);
        assertEquals(2, aligned.count());
        assertFalse(aligned.hasOversized(), "Unregistering oversized entity must decrement oversizedCount");
        assertNull(e1.goldleafSlabState);
        assertEquals(-1, e1.goldleafSlabSlot);
        assertEquals(1, e2.goldleafSlabSlot, "Swap-remove must relocate tail entity e2 into freed slot 1");
        assertEquals(20.3f, aligned.liveIn().get(FLOAT_LE, base1), 1e-4f);

        // updateLiveFlags tracks oversized transitions safely
        aligned.updateLiveFlags(0, EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_OVERSIZED);
        assertTrue(aligned.hasOversized());
        aligned.updateLiveFlags(0, EntityComputeSlab.FLAG_PUSHABLE);
        assertFalse(aligned.hasOversized());
        assertEquals(0, aligned.readLiveFlags(-1));
        assertEquals(0, aligned.readLiveFlags(999));

        // Standard push entity filtering excludes special push-override types
        assertFalse(RegionEntitySlabState.isStandardPushEntityType(Mockito.mock(IronGolem.class)));
        assertFalse(RegionEntitySlabState.isSimplePushableCandidate(Mockito.mock(Player.class)));

        // detachAll + close must clear entity back-references and be idempotent (S-002)
        aligned.detachAll();
        assertTrue(aligned.isClosed());
        assertNull(e0.goldleafSlabState);
        assertEquals(-1, e0.goldleafSlabSlot);
        assertNull(e2.goldleafSlabState);
        assertEquals(-1, e2.goldleafSlabSlot);
        aligned.close(); // idempotent second close must not throw
    }

    @Test
    void coordinatorContextReleasesArbiterLeasesOnResizeAndClose() {
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true,
            TimeUnit.MILLISECONDS.toNanos(100L),
            60,
            64L * 1024L * 1024L,
            TimeUnit.MILLISECONDS.toNanos(2L),
            2,
            50,
            false,
            16,
            false,
            16,
            false,
            4,
            false,
            4,
            false,
            10_000
        );
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy);
        final OpenClFailureCircuitBreaker breaker = new OpenClFailureCircuitBreaker("entity-slab-test");
        final long now = TimeUnit.SECONDS.toNanos(10L);

        final GoldLeafWorkloadArbiter.DispatchAdmission adm0 = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            4L * 1024L * 1024L,
            128,
            64,
            breaker,
            now
        );
        assertTrue(adm0.admittedGpu());
        assertNotNull(adm0.lease());

        final EntitySlabTickCoordinator.RegionSlabContext ctx = new EntitySlabTickCoordinator.RegionSlabContext();
        final EntityComputeSlab slab256 = ctx.ensureSlab(256, false);
        assertSame(slab256, ctx.ensureSlab(256, false), "Matching capacity+backend must reuse existing slab");

        ctx.bufferLeases[0] = adm0.lease();
        assertEquals(4L * 1024L * 1024L, arbiter.snapshot().activeSteadyStateVramBytes());

        // Resizing slab must close previous slab and release held arbiter leases (S-002)
        final EntityComputeSlab slab512 = ctx.ensureSlab(512, false);
        assertNotSame(slab256, slab512);
        assertTrue(slab256.isClosed(), "Replaced slab must be closed");
        assertNull(ctx.bufferLeases[0], "Lease slot 0 must be cleared on slab reallocation");
        assertEquals(0L, arbiter.snapshot().activeSteadyStateVramBytes(), "Arbiter VRAM lease must be released on slab reallocation");

        // Closing context must also release any active lease and close the slab
        final GoldLeafWorkloadArbiter.DispatchAdmission adm1 = arbiter.tryAcquireGpuDispatch(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            2L * 1024L * 1024L,
            128,
            64,
            breaker,
            now
        );
        assertTrue(adm1.admittedGpu());
        assertNotNull(adm1.lease());
        ctx.bufferLeases[1] = adm1.lease();
        assertEquals(2L * 1024L * 1024L, arbiter.snapshot().activeSteadyStateVramBytes());

        ctx.close();
        assertTrue(slab512.isClosed());
        assertNull(ctx.bufferLeases[1]);
        assertEquals(0L, arbiter.snapshot().activeSteadyStateVramBytes(), "Arbiter VRAM lease must be released on context close (S-002)");

        // Coordinator fallback paths must be safe when no slab is active on this thread
        final Entity dummy = mockPushableEntity(new AABB(0, 64, 0, 0.6, 65.8, 0.6));
        assertEquals(-1.0f, EntitySlabTickCoordinator.lookupNearestPlayerDist2(dummy));
        EntitySlabTickCoordinator.pollBeforeEntityTick(null);
        EntitySlabTickCoordinator.endEntityTick(null);
    }

    @Test
    void disabledCoordinatorSkipsThreadLocalAllocationUntilActivatedAndResetsOnShutdown() {
        EntitySlabTickCoordinator.shutdownAll();
        GoldLeafWorkloadArbiter.invalidateGlobalPolicyCache();
        assertFalse(EntitySlabTickCoordinator.isEverActivatedForTest());
        assertEquals(0, EntitySlabTickCoordinator.activeContextCountForTest());

        final Entity dummy = mockPushableEntity(new AABB(0, 64, 0, 0.6, 65.8, 0.6));
        final net.minecraft.world.entity.LivingEntity mockLiving = Mockito.mock(net.minecraft.world.entity.LivingEntity.class);
        final net.minecraft.world.entity.Mob mockMob = Mockito.mock(net.minecraft.world.entity.Mob.class);

        EntitySlabTickCoordinator.pollBeforeEntityTick(null);
        EntitySlabTickCoordinator.endEntityTick(null);
        EntitySlabTickCoordinator.endRegionTick(null, null);
        assertFalse(EntitySlabTickCoordinator.tryApplyGpuPush(mockLiving, null, 24, null));
        assertEquals(-1.0f, EntitySlabTickCoordinator.lookupNearestPlayerDist2(dummy));
        assertFalse(EntitySlabTickCoordinator.isRegionK4OverflowActive());
        assertFalse(EntitySlabTickCoordinator.shouldSkipMobAiStep(mockMob));
        assertFalse(EntitySlabTickCoordinator.isEverActivatedForTest());
        assertEquals(0, EntitySlabTickCoordinator.activeContextCountForTest(),
            "Disabled coordinator fast-paths must not initialize ThreadLocal RegionSlabContext");

        final dev.leafcraft.goldleaf.config.GoldLeafConfig cfg = dev.leafcraft.goldleaf.config.GoldLeafConfig.get();
        final boolean prevGpuAccel = cfg.entities.gpuAcceleration;
        try {
            cfg.entities.gpuAcceleration = true;
            GoldLeafWorkloadArbiter.invalidateGlobalPolicyCache();
            final io.papermc.paper.threadedregions.RegionizedWorldData worldData =
                Mockito.mock(io.papermc.paper.threadedregions.RegionizedWorldData.class);
            try {
                final java.lang.reflect.Field extField =
                    io.papermc.paper.threadedregions.RegionizedWorldData.class.getDeclaredField("paper$extensions");
                extField.setAccessible(true);
                extField.set(
                    worldData,
                    io.papermc.paper.threadedregions.spi.RegionLocalRegistry.allocateExtensions(worldData)
                );
            } catch (final ReflectiveOperationException ex) {
                throw new IllegalStateException("Failed to init paper$extensions on mock", ex);
            }
            EntitySlabTickCoordinator.beginRegionTick(null, worldData);
            assertTrue(EntitySlabTickCoordinator.isEverActivatedForTest());
            assertEquals(1, EntitySlabTickCoordinator.activeContextCountForTest());
            // Mid-tick hot-disable keeps EVER_ACTIVATED latched until shutdownAll() so endEntityTick() can drain leases (S-002)
            cfg.entities.gpuAcceleration = false;
            GoldLeafWorkloadArbiter.invalidateGlobalPolicyCache();
            assertTrue(EntitySlabTickCoordinator.isEverActivatedForTest());
            EntitySlabTickCoordinator.endEntityTick(null);
        } finally {
            cfg.entities.gpuAcceleration = prevGpuAccel;
            GoldLeafWorkloadArbiter.invalidateGlobalPolicyCache();
            EntitySlabTickCoordinator.shutdownAll();
        }
        assertFalse(EntitySlabTickCoordinator.isEverActivatedForTest());
        assertEquals(0, EntitySlabTickCoordinator.activeContextCountForTest());
    }

    @Test
    void classifyK3aDespawnZoneRespectsMarginShapesAndCustomRadii() throws Exception {
        final io.papermc.paper.configuration.WorldConfiguration.Entities.Spawning.DespawnRangePair vanilla =
            io.papermc.paper.configuration.WorldConfiguration.Entities.Spawning.DespawnRangePair.createDefault();
        vanilla.soft().preComputed(32, "monster-soft");
        vanilla.hard().preComputed(128, "monster-hard");

        final io.papermc.paper.configuration.type.DespawnRange.Shape ellipsoid =
            io.papermc.paper.configuration.type.DespawnRange.Shape.ELLIPSOID;
        final io.papermc.paper.configuration.type.DespawnRange.Shape cylinder =
            io.papermc.paper.configuration.type.DespawnRange.Shape.CYLINDER;

        // Invalid / sentinel distances always fall back
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(-1.0f, vanilla, ellipsoid));

        // Vanilla 32/128 ELLIPSOID with 2-block safety margin
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_INSIDE_SOFT,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(0.0f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_INSIDE_SOFT,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(29.9f * 29.9f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(30.1f * 30.1f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(33.9f * 33.9f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_SOFT_ANNULUS,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(34.1f * 34.1f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_SOFT_ANNULUS,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(64.0f * 64.0f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_SOFT_ANNULUS,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(125.9f * 125.9f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(126.1f * 126.1f, vanilla, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(140.0f * 140.0f, vanilla, ellipsoid));

        // CYLINDER allows INSIDE_SOFT (3D sphere <= cylinder) but conservatively falls back in annulus
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_INSIDE_SOFT,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(29.0f * 29.0f, vanilla, cylinder));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(64.0f * 64.0f, vanilla, cylinder));

        // Asymmetric custom ELLIPSOID: soft=(40 horiz, 20 vert), hard=(128 horiz, 64 vert)
        final io.papermc.paper.configuration.type.DespawnRange customSoft =
            new io.papermc.paper.configuration.type.DespawnRange(
                new io.papermc.paper.configuration.type.number.IntOr.Default(java.util.OptionalInt.of(40)),
                new io.papermc.paper.configuration.type.number.IntOr.Default(java.util.OptionalInt.of(20)),
                true
            );
        final io.papermc.paper.configuration.type.DespawnRange customHard =
            new io.papermc.paper.configuration.type.DespawnRange(
                new io.papermc.paper.configuration.type.number.IntOr.Default(java.util.OptionalInt.of(128)),
                new io.papermc.paper.configuration.type.number.IntOr.Default(java.util.OptionalInt.of(64)),
                true
            );
        customSoft.preComputed(32, "custom-soft");
        customHard.preComputed(128, "custom-hard");
        final io.papermc.paper.configuration.WorldConfiguration.Entities.Spawning.DespawnRangePair custom =
            new io.papermc.paper.configuration.WorldConfiguration.Entities.Spawning.DespawnRangePair(customHard, customSoft);

        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_INSIDE_SOFT,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(17.9f * 17.9f, custom, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(25.0f * 25.0f, custom, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_SOFT_ANNULUS,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(50.0f * 50.0f, custom, ellipsoid));
        assertEquals(EntitySlabTickCoordinator.K3A_DESPAWN_FALLBACK,
            EntitySlabTickCoordinator.classifyK3aDespawnZone(62.5f * 62.5f, custom, ellipsoid));
    }

    @Test
    void computeFlagsMarksOnlyMobsDespawnEligibleAndTrackerInlineStatsBatchCleanly() {
        final net.minecraft.world.entity.Mob pushableMob = Mockito.mock(net.minecraft.world.entity.Mob.class);
        Mockito.when(pushableMob.isPushable()).thenReturn(true);
        final net.minecraft.world.entity.Mob nonPushableMob = Mockito.mock(net.minecraft.world.entity.Mob.class);
        Mockito.when(nonPushableMob.isPushable()).thenReturn(false);
        final Player player = Mockito.mock(Player.class);
        Mockito.when(player.isPushable()).thenReturn(true);

        final int fPushMob = RegionEntitySlabState.computeFlags(pushableMob, 0.3f, 0.3f);
        final int fNoPushMob = RegionEntitySlabState.computeFlags(nonPushableMob, 0.3f, 0.3f);
        final int fPlayer = RegionEntitySlabState.computeFlags(player, 0.3f, 0.3f);

        assertTrue((fPushMob & EntityComputeSlab.FLAG_DESPAWN_ELIGIBLE) != 0);
        assertTrue((fPushMob & EntityComputeSlab.FLAG_PUSHABLE) != 0);
        assertTrue((fNoPushMob & EntityComputeSlab.FLAG_DESPAWN_ELIGIBLE) != 0,
            "Non-pushable mobs must still receive K3 nearest-player distance");
        assertEquals(0, fNoPushMob & EntityComputeSlab.FLAG_PUSHABLE);
        assertEquals(0, fPlayer & EntityComputeSlab.FLAG_DESPAWN_ELIGIBLE,
            "Non-mob entities must be excluded from Mob-filtered K3");

        final long evalBefore = RegionEntityTrackerSlab.totalBatchEvaluated();
        final long skipBefore = RegionEntityTrackerSlab.totalFastPathSkips();
        RegionEntityTrackerSlab.recordInlineTickStats(120, 95);
        assertEquals(evalBefore + 120L, RegionEntityTrackerSlab.totalBatchEvaluated());
        assertEquals(skipBefore + 95L, RegionEntityTrackerSlab.totalFastPathSkips());
    }

    @Test
    void k3aLookupFailsClosedOnMidTickSwapRemoveOrTeleport() {
        final net.minecraft.world.entity.Mob nearMob = Mockito.mock(net.minecraft.world.entity.Mob.class);
        Mockito.when(nearMob.isPushable()).thenReturn(true);
        Mockito.when(nearMob.getBoundingBox()).thenReturn(new AABB(9.7, 64.0, 9.7, 10.3, 65.8, 10.3));
        final net.minecraft.world.entity.Mob farMob = Mockito.mock(net.minecraft.world.entity.Mob.class);
        Mockito.when(farMob.isPushable()).thenReturn(true);
        Mockito.when(farMob.getBoundingBox()).thenReturn(new AABB(199.7, 64.0, 199.7, 200.3, 65.8, 200.3));

        final EntitySlabTickCoordinator.RegionSlabContext ctx = new EntitySlabTickCoordinator.RegionSlabContext();
        try (RegionEntitySlabState slabState = new RegionEntitySlabState(64)) {
            slabState.syncAllFrom(Mockito.mock(io.papermc.paper.threadedregions.RegionizedWorldData.class));
            slabState.registerEntity(nearMob);
            slabState.registerEntity(farMob);
            assertEquals(0, nearMob.goldleafSlabSlot);
            assertEquals(1, farMob.goldleafSlabSlot);

            final EntityComputeSlab slab = ctx.ensureSlab(64, false);
            assertTrue(slab.tryAcquireForWrite(0));
            slab.copyEntitiesFromLive(0, slabState.liveIn(), 2);
            slab.writePlayer(0, 2, 0, 0.0f, 64.9f, 0.0f);
            final int modeFlags = EntityComputeSlab.packModeFlags(
                EntityComputeSlab.MODE_K3 | EntityComputeSlab.MODE_K3_FILTER_MOBS,
                8
            );
            assertTrue(slab.evalCpu(0, 2, 1, 0, modeFlags, null, false));

            ctx.activeBuf = 0;
            ctx.activeSlabState = slabState;
            ctx.entityCount = 2;
            ctx.playerCount = 1;
            ctx.playersValidForDespawn = true;
            ctx.resultsReady = true;

            // Before swap-remove: both mobs resolve their own tick-start distances
            final float nearD2 = EntitySlabTickCoordinator.lookupNearestPlayerDist2Internal(ctx, nearMob);
            final float farD2 = EntitySlabTickCoordinator.lookupNearestPlayerDist2Internal(ctx, farMob);
            assertEquals(200.0f, nearD2, 1.0f);
            assertEquals(80_000.0f, farD2, 2.0f);

            // Mid-tick death of nearMob swap-removes farMob into slot 0: must fail closed (-1.0f), never return nearD2!
            slabState.unregisterEntity(nearMob);
            assertEquals(0, farMob.goldleafSlabSlot);
            assertEquals(
                -1.0f,
                EntitySlabTickCoordinator.lookupNearestPlayerDist2Internal(ctx, farMob),
                "Mid-tick swap-remove must fail closed to vanilla checkDespawn instead of inheriting dead mob distance (S-001)"
            );

            // Mid-tick vertical teleport (> TELEPORT_GUARD_DIST) on an unchanged slot must also fail closed
            Mockito.when(farMob.getBoundingBox()).thenReturn(new AABB(9.7, 70.0, 9.7, 10.3, 71.8, 10.3));
            assertEquals(
                -1.0f,
                EntitySlabTickCoordinator.lookupNearestPlayerDist2Internal(ctx, farMob),
                "Mid-tick Y teleport must fail closed to vanilla checkDespawn (S-001)"
            );
        } finally {
            ctx.close();
            RegionEntitySlabState.shutdownAll();
        }
    }
}
