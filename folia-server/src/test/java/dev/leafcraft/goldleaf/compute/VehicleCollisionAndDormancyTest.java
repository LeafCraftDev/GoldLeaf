package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure;
import dev.leafcraft.goldleaf.security.ChunkLoadBackpressurePolicy;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.RailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for vehicle {@link EntityCollisionGrid} parity, equilibrium vehicle-pile dormancy
 * with flat unpowered-rail safety, and {@link AdaptiveChunkGenBackpressure} MSPT isolation
 * ({@code goldleaf-ADR-049}, {@code goldleaf-ADR-012}, {@code S-001}, {@code S-002}).
 */
class VehicleCollisionAndDormancyTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Minecart mockRestingCart(
        final int id,
        final double x,
        final double y,
        final double z,
        final Vec3 vel
    ) {
        final Minecart cart = mock(Minecart.class);
        when(cart.getId()).thenReturn(id);
        when(cart.isAlive()).thenReturn(true);
        when(cart.isRemoved()).thenReturn(false);
        when(cart.onGround()).thenReturn(true);
        when(cart.isPassenger()).thenReturn(false);
        when(cart.isVehicle()).thenReturn(false);
        when(cart.isInWater()).thenReturn(false);
        when(cart.isInLava()).thenReturn(false);
        when(cart.isOnFire()).thenReturn(false);
        when(cart.getHurtTime()).thenReturn(0);
        when(cart.getDamage()).thenReturn(0.0F);
        when(cart.getX()).thenReturn(x);
        when(cart.getY()).thenReturn(y);
        when(cart.getZ()).thenReturn(z);
        when(cart.getBlockY()).thenReturn((int) Math.floor(y));
        when(cart.chunkPosition()).thenReturn(new ChunkPos(((int) Math.floor(x)) >> 4, ((int) Math.floor(z)) >> 4));
        when(cart.getDeltaMovement()).thenReturn(vel);
        when(cart.getBoundingBox()).thenReturn(new AABB(x - 0.49D, y, z - 0.49D, x + 0.49D, y + 0.7D, z + 0.49D));
        when(cart.goldleaf$checkEquilibriumAnchor(org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(cart.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        cart.xo = x;
        cart.yo = y;
        cart.zo = z;
        return cart;
    }

    @Test
    void entityCollisionGridMatchesBruteForceForDenseMinecartAndBoatPiles() {
        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(100L);
        final List<Entity> vehicles = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            final double x = 4.0D + (i % 8) * 0.45D;
            final double z = 4.0D + (i / 8) * 0.45D;
            final Entity v = (i % 2 == 0)
                ? mockRestingCart(i + 1, x, 64.0D, z, Vec3.ZERO)
                : mock(Boat.class);
            if (v instanceof Boat boat) {
                when(boat.getId()).thenReturn(i + 1);
                when(boat.isRemoved()).thenReturn(false);
                when(boat.getX()).thenReturn(x);
                when(boat.getY()).thenReturn(64.0D);
                when(boat.getZ()).thenReturn(z);
                when(boat.getBlockX()).thenReturn((int) Math.floor(x));
                when(boat.getBlockZ()).thenReturn((int) Math.floor(z));
                when(boat.getBoundingBox()).thenReturn(new AABB(x - 0.68D, 64.0D, z - 0.68D, x + 0.68D, 64.56D, z + 0.68D));
            } else {
                when(v.getBlockX()).thenReturn((int) Math.floor(x));
                when(v.getBlockZ()).thenReturn((int) Math.floor(z));
            }
            vehicles.add(v);
            grid.insertEntity(v);
        }

        final Entity probe = vehicles.get(27);
        final AABB queryBox = probe.getBoundingBox().inflate(0.2D, 0.0D, 0.2D);
        final List<Entity> bruteForce = new ArrayList<>();
        for (final Entity e : vehicles) {
            if (e != probe && e.getBoundingBox().intersects(queryBox)) {
                bruteForce.add(e);
            }
        }
        final List<Entity> fromGrid = new ArrayList<>();
        grid.queryChunk(0, 0, probe, queryBox, fromGrid, null);
        assertEquals(bruteForce.size(), fromGrid.size(), "EntityCollisionGrid must match brute-force vehicle overlap count");
        assertTrue(fromGrid.containsAll(bruteForce));
    }

    @Test
    void equilibriumPileCartSleepsOnFlatUnpoweredRailButNeverOnPoweredOrSlopedRail() {
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();
        final ServerLevel level = mock(ServerLevel.class);
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getLocalPlayers()).thenReturn(List.of());
        when(worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class))).thenReturn(true);

        // 1. Powered rail must NEVER allow vehicle sleep (S-001)
        final BlockState poweredRail = Blocks.POWERED_RAIL.defaultBlockState()
            .setValue(PoweredRailBlock.POWERED, true)
            .setValue(PoweredRailBlock.SHAPE, RailShape.NORTH_SOUTH);
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenReturn(poweredRail);
        final Minecart poweredCart = mockRestingCart(1, 5.5D, 64.0D, 5.5D, new Vec3(0.02D, 0.0D, 0.0D));
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, poweredCart, 100L, 1, 600));
        assertFalse(scheduler.isDormant(poweredCart));

        // 2. Ascending/sloped rail must NEVER allow vehicle sleep (S-001)
        final BlockState slopedRail = Blocks.RAIL.defaultBlockState()
            .setValue(RailBlock.SHAPE, RailShape.ASCENDING_EAST);
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenReturn(slopedRail);
        final Minecart slopedCart = mockRestingCart(2, 5.5D, 64.0D, 5.5D, Vec3.ZERO);
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, slopedCart, 100L, 1, 600));
        assertFalse(scheduler.isDormant(slopedCart));

        // 3. Flat unpowered rail with equilibrium micro-push velocity (|v|^2 <= 4e-3, moveSq == 0) MUST sleep cleanly
        final BlockState flatUnpoweredRail = Blocks.POWERED_RAIL.defaultBlockState()
            .setValue(PoweredRailBlock.POWERED, false)
            .setValue(PoweredRailBlock.SHAPE, RailShape.NORTH_SOUTH);
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenReturn(flatUnpoweredRail);
        final Minecart quietPileCart = mockRestingCart(3, 5.5D, 64.0D, 5.5D, new Vec3(0.04D, 0.0D, -0.03D));
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, quietPileCart, 100L, 1, 600));
        assertTrue(scheduler.isDormant(quietPileCart));

        // 4. Section mutation (e.g. powering the rail) must wake with 0-tick latency
        final int woken = scheduler.onSectionMutated(worldData, 0, 4, 0, false, 105L);
        assertEquals(1, woken, "Rail block mutation must wake dormant minecart immediately");
        assertFalse(scheduler.isDormant(quietPileCart));

        // 5. Cart at y = 64.0 over solid STONE at y = 63 with rail at y = 64 must still inspect the rail at y = 64
        final BlockState stone = Blocks.STONE.defaultBlockState();
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() == 63 ? stone : poweredRail;
        });
        final Minecart stoneBelowPoweredCart = mockRestingCart(4, 5.5D, 64.0D, 5.5D, Vec3.ZERO);
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, stoneBelowPoweredCart, 106L, 1, 600));
        assertFalse(scheduler.isDormant(stoneBelowPoweredCart));

        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() == 63 ? stone : slopedRail;
        });
        final Minecart stoneBelowSlopedCart = mockRestingCart(5, 5.5D, 64.0D, 5.5D, Vec3.ZERO);
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, stoneBelowSlopedCart, 106L, 1, 600));
        assertFalse(scheduler.isDormant(stoneBelowSlopedCart));

        final BlockState waterloggedFlatRail = Blocks.RAIL.defaultBlockState()
            .setValue(RailBlock.SHAPE, RailShape.NORTH_SOUTH)
            .setValue(RailBlock.WATERLOGGED, true);
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() == 63 ? stone : waterloggedFlatRail;
        });
        final Minecart waterloggedRailCart = mockRestingCart(6, 5.5D, 64.0D, 5.5D, Vec3.ZERO);
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, waterloggedRailCart, 106L, 1, 600));
        assertFalse(scheduler.isDormant(waterloggedRailCart));

        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() == 63 ? stone : flatUnpoweredRail;
        });
        final Minecart vanillaOffsetCart = mockRestingCart(7, 5.5D, 64.0625D, 5.5D, Vec3.ZERO);
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, vanillaOffsetCart, 106L, 1, 600));
        assertTrue(scheduler.isDormant(vanillaOffsetCart));
    }

    @Test
    void adaptiveChunkGenBackpressureThrottlesFreshGenerationPerRegionWithoutCrossRegionLeakage() {
        final AdaptiveChunkGenBackpressure bp = AdaptiveChunkGenBackpressure.withHeapOccupancySupplier(() -> 0.25D);
        final UUID hotRegionPlayer = UUID.randomUUID();
        final UUID wildernessPlayer = UUID.randomUUID();
        final long t0 = TimeUnit.SECONDS.toNanos(100L);

        // Low region MSPT -> untouched generation rate
        final ChunkLoadBackpressurePolicy.PacingDecision lowLoad = bp.evaluate(hotRegionPlayer, 0, 100L, 10, 18.0D, t0);
        assertEquals(100L, lowLoad.maxGenerationsThisTick());
        assertFalse(lowLoad.backpressureActive());

        // Elevated region EWMA MSPT (38.0 ms in [30, 42]) -> throttled smoothly inside THAT region
        final ChunkLoadBackpressurePolicy.PacingDecision highLoad = bp.evaluate(
            hotRegionPlayer, 0, 100L, 10, 38.0D, t0 + TimeUnit.SECONDS.toNanos(2L)
        );
        assertTrue(highLoad.backpressureActive(), "Region EWMA MSPT >= 30ms must engage per-region generation backpressure");
        assertTrue(highLoad.maxGenerationsThisTick() < 40L && highLoad.maxGenerationsThisTick() >= 1L);

        // Hard region EWMA MSPT (>= 42.0 ms) -> pauses fresh generation (0L) in the hot region
        final ChunkLoadBackpressurePolicy.PacingDecision hardLoad = bp.evaluate(
            hotRegionPlayer, 0, 100L, 10, 44.0D, t0 + TimeUnit.SECONDS.toNanos(3L)
        );
        assertTrue(hardLoad.backpressureActive());
        assertEquals(0L, hardLoad.maxGenerationsThisTick());

        // Independent healthy wilderness region evaluated on the exact same tick must NOT be throttled
        final ChunkLoadBackpressurePolicy.PacingDecision wildernessLoad = bp.evaluate(
            wildernessPlayer, 0, 100L, 10, 12.0D, t0 + TimeUnit.SECONDS.toNanos(3L)
        );
        assertEquals(100L, wildernessLoad.maxGenerationsThisTick());
        assertFalse(wildernessLoad.backpressureActive(), "Hot region MSPT must never stall an independent healthy region");

        // Global 5-arg evaluate (used when RegionizedPlayerChunkLoader already paces MSPT per-region) stays unpolluted
        final ChunkLoadBackpressurePolicy.PacingDecision globalEval = bp.evaluate(
            wildernessPlayer, 0, 100L, 10, t0 + TimeUnit.SECONDS.toNanos(3L)
        );
        assertEquals(100L, globalEval.maxGenerationsThisTick());
        assertFalse(globalEval.backpressureActive());
    }

    @Test
    void compoundVehicleWithSleepEligibleBoatPassengerSleepsAndWakesTogetherOnPassengerInterrupt() {
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();
        final ServerLevel level = mock(ServerLevel.class);
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getLocalPlayers()).thenReturn(List.of());
        when(worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class))).thenReturn(true);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() <= 64 ? stone : air;
        });

        final Boat passengerBoat = mock(Boat.class);
        when(passengerBoat.getId()).thenReturn(202);
        when(passengerBoat.isAlive()).thenReturn(true);
        when(passengerBoat.isRemoved()).thenReturn(false);
        when(passengerBoat.isVehicle()).thenReturn(false);
        when(passengerBoat.isPassenger()).thenReturn(true);
        when(passengerBoat.isInWater()).thenReturn(false);
        when(passengerBoat.isInLava()).thenReturn(false);
        when(passengerBoat.isOnFire()).thenReturn(false);
        when(passengerBoat.getHurtTime()).thenReturn(0);
        when(passengerBoat.getDamage()).thenReturn(0.0F);

        final Minecart cart = mockRestingCart(201, 5.5D, 65.0D, 5.5D, Vec3.ZERO);
        when(cart.isVehicle()).thenReturn(true);
        when(cart.getPassengers()).thenReturn(List.of(passengerBoat));
        when(passengerBoat.getRootVehicle()).thenReturn(cart);

        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, cart, 100L, 1, 600),
            "Stationary minecart carrying quiescent boat must sleep as a compound vehicle unit");
        assertTrue(scheduler.isDormant(cart));
        assertTrue(cart.goldleaf$dormant);
        assertTrue(passengerBoat.goldleaf$dormant);

        // Waking the passenger boat must wake the root minecart and clear both dormant flags (S-001)
        assertTrue(scheduler.wakeEntity(worldData, passengerBoat, 105L));
        assertFalse(scheduler.isDormant(cart));
        assertFalse(cart.goldleaf$dormant);
        assertFalse(passengerBoat.goldleaf$dormant);

        // A minecart carrying a non-vehicle passenger (e.g. Player) must NEVER sleep (S-001)
        final net.minecraft.world.entity.player.Player rider = mock(net.minecraft.world.entity.player.Player.class);
        when(cart.getPassengers()).thenReturn(List.of(rider));
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, cart, 110L, 1, 600));
        assertFalse(scheduler.isDormant(cart));
    }

    @Test
    void stackedEntitiesOnBoatsSleepOverSameSectionSolidFloorAndWakeOnVehicleInterrupt() {
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();
        final ServerLevel level = mock(ServerLevel.class);
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getLocalPlayers()).thenReturn(List.of());
        when(worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class))).thenReturn(true);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() <= 64 ? stone : air;
        });

        // Supporting boat resting directly on stone at y = 65.0
        final Boat baseBoat = mock(Boat.class);
        when(baseBoat.getId()).thenReturn(301);
        when(baseBoat.isAlive()).thenReturn(true);
        when(baseBoat.isRemoved()).thenReturn(false);
        when(baseBoat.onGround()).thenReturn(true);
        when(baseBoat.isPassenger()).thenReturn(false);
        when(baseBoat.isVehicle()).thenReturn(false);
        when(baseBoat.isInWater()).thenReturn(false);
        when(baseBoat.isInLava()).thenReturn(false);
        when(baseBoat.isOnFire()).thenReturn(false);
        when(baseBoat.getHurtTime()).thenReturn(0);
        when(baseBoat.getDamage()).thenReturn(0.0F);
        when(baseBoat.getX()).thenReturn(8.5D);
        when(baseBoat.getY()).thenReturn(65.0D);
        when(baseBoat.getZ()).thenReturn(8.5D);
        when(baseBoat.getBlockY()).thenReturn(65);
        when(baseBoat.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(baseBoat.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(baseBoat.goldleaf$checkEquilibriumAnchor(org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(baseBoat.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        baseBoat.xo = 8.5D;
        baseBoat.yo = 65.0D;
        baseBoat.zo = 8.5D;
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, baseBoat, 200L, 1, 600));

        // ExperienceOrb resting atop the boat at y = 65.5625 (air at y=65, solid stone at y=64, both section 4)
        final net.minecraft.world.entity.ExperienceOrb orb = mock(net.minecraft.world.entity.ExperienceOrb.class);
        when(orb.getId()).thenReturn(302);
        when(orb.isAlive()).thenReturn(true);
        when(orb.isRemoved()).thenReturn(false);
        when(orb.onGround()).thenReturn(true);
        when(orb.isPassenger()).thenReturn(false);
        when(orb.isVehicle()).thenReturn(false);
        when(orb.isInWater()).thenReturn(false);
        when(orb.isInLava()).thenReturn(false);
        when(orb.isOnFire()).thenReturn(false);
        when(orb.paper$hasFollowingPlayer()).thenReturn(false);
        when(orb.getX()).thenReturn(8.6D);
        when(orb.getY()).thenReturn(65.5625D);
        when(orb.getZ()).thenReturn(8.6D);
        when(orb.getBlockY()).thenReturn(65);
        when(orb.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(orb.getDeltaMovement()).thenReturn(new Vec3(0.01D, -0.03D, 0.0D));
        when(orb.goldleaf$checkEquilibriumAnchor(org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(orb.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        orb.xo = 8.59D;
        orb.yo = 65.5625D;
        orb.zo = 8.6D;
        orb.age = 100;
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, orb, 200L, 1, 600),
            "Orb resting atop a boat over same-section solid stone must enter dormancy");
        assertTrue(scheduler.isDormant(orb));

        // Interrupt-waking the supporting boat must immediately wake stacked entities in its column (S-001)
        assertTrue(scheduler.wakeEntity(worldData, baseBoat, 205L));
        assertFalse(scheduler.isDormant(baseBoat));
        assertFalse(scheduler.isDormant(orb), "Interrupting supporting boat must wake stacked orb with 0-tick latency");

        // Orb following a player must NEVER sleep
        when(orb.paper$hasFollowingPlayer()).thenReturn(true);
        assertFalse(scheduler.trySleepQuiescentEntity(level, worldData, orb, 210L, 1, 600));
        assertFalse(scheduler.isDormant(orb));
    }

    @Test
    void passiveProximityVehicleWakeDefersStackedItemWakeUntilVehicleMovesOrIsRemoved() {
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();
        final ServerLevel level = mock(ServerLevel.class);
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getLocalPlayers()).thenReturn(List.of());
        when(worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class))).thenReturn(true);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() <= 64 ? stone : air;
        });

        final Boat baseBoat = mock(Boat.class);
        when(baseBoat.getId()).thenReturn(401);
        when(baseBoat.isAlive()).thenReturn(true);
        when(baseBoat.isRemoved()).thenReturn(false);
        when(baseBoat.onGround()).thenReturn(true);
        when(baseBoat.isPassenger()).thenReturn(false);
        when(baseBoat.isVehicle()).thenReturn(false);
        when(baseBoat.isInWater()).thenReturn(false);
        when(baseBoat.isInLava()).thenReturn(false);
        when(baseBoat.isOnFire()).thenReturn(false);
        when(baseBoat.getHurtTime()).thenReturn(0);
        when(baseBoat.getDamage()).thenReturn(0.0F);
        when(baseBoat.getX()).thenReturn(8.5D);
        when(baseBoat.getY()).thenReturn(65.0D);
        when(baseBoat.getZ()).thenReturn(8.5D);
        when(baseBoat.getBlockY()).thenReturn(65);
        when(baseBoat.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(baseBoat.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(baseBoat.goldleaf$checkEquilibriumAnchor(org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(baseBoat.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        baseBoat.xo = 8.5D;
        baseBoat.yo = 65.0D;
        baseBoat.zo = 8.5D;
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, baseBoat, 300L, 1, 600));

        final net.minecraft.world.entity.item.ItemEntity stackedItem = mock(net.minecraft.world.entity.item.ItemEntity.class);
        when(stackedItem.getId()).thenReturn(402);
        when(stackedItem.isAlive()).thenReturn(true);
        when(stackedItem.isRemoved()).thenReturn(false);
        when(stackedItem.onGround()).thenReturn(true);
        when(stackedItem.isPassenger()).thenReturn(false);
        when(stackedItem.isVehicle()).thenReturn(false);
        when(stackedItem.isInWater()).thenReturn(false);
        when(stackedItem.isInLava()).thenReturn(false);
        when(stackedItem.isOnFire()).thenReturn(false);
        when(stackedItem.paper$getDespawnRate()).thenReturn(6000);
        when(stackedItem.getX()).thenReturn(8.5D);
        when(stackedItem.getY()).thenReturn(65.5625D);
        when(stackedItem.getZ()).thenReturn(8.5D);
        when(stackedItem.getBlockY()).thenReturn(65);
        when(stackedItem.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(stackedItem.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(stackedItem.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        stackedItem.xo = 8.5D;
        stackedItem.yo = 65.5625D;
        stackedItem.zo = 8.5D;
        stackedItem.pickupDelay = 32767;
        stackedItem.age = 100;
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, stackedItem, 300L, 1, 600));
        assertTrue(scheduler.isDormant(stackedItem));

        // Player walks within 4b of baseBoat: boat wakes passively, stacked unpickable item stays dormant.
        final net.minecraft.server.level.ServerPlayer passerby = mock(net.minecraft.server.level.ServerPlayer.class);
        when(passerby.isSpectator()).thenReturn(false);
        when(passerby.isRemoved()).thenReturn(false);
        when(passerby.getX()).thenReturn(11.0D);
        when(passerby.getY()).thenReturn(65.0D);
        when(passerby.getZ()).thenReturn(8.5D);
        when(passerby.getBlockX()).thenReturn(11);
        when(passerby.getBlockY()).thenReturn(65);
        when(passerby.getBlockZ()).thenReturn(8);
        when(worldData.getLocalPlayers()).thenReturn(List.of(passerby));

        scheduler.beginEntityTick(level, worldData, 301L);
        assertFalse(scheduler.isDormant(baseBoat), "Boat must wake when player walks within 4b");
        assertTrue(scheduler.isDormant(stackedItem), "Stacked item must stay dormant while proximity-woken boat has not moved");

        // Once the awake boat actually moves, trySleepQuiescentEntity immediately wakes the stacked item (0-tick, S-001).
        when(baseBoat.getX()).thenReturn(8.75D);
        scheduler.trySleepQuiescentEntity(level, worldData, baseBoat, 301L, 1, 600);
        assertFalse(scheduler.isDormant(stackedItem), "Stacked item must wake immediately once supporting boat moves");
    }

    @Test
    void wakeableProximityBucketsSeparatePickableItemsFromUnpickableShulkers() {
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();
        final ServerLevel level = mock(ServerLevel.class);
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getLocalPlayers()).thenReturn(List.of());
        when(worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class))).thenReturn(true);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() <= 64 ? stone : air;
        });

        final net.minecraft.world.entity.item.ItemEntity unpickable = mock(net.minecraft.world.entity.item.ItemEntity.class);
        when(unpickable.getId()).thenReturn(501);
        when(unpickable.isAlive()).thenReturn(true);
        when(unpickable.isRemoved()).thenReturn(false);
        when(unpickable.onGround()).thenReturn(true);
        when(unpickable.isPassenger()).thenReturn(false);
        when(unpickable.isVehicle()).thenReturn(false);
        when(unpickable.isInWater()).thenReturn(false);
        when(unpickable.isInLava()).thenReturn(false);
        when(unpickable.isOnFire()).thenReturn(false);
        when(unpickable.paper$getDespawnRate()).thenReturn(6000);
        when(unpickable.getX()).thenReturn(8.5D);
        when(unpickable.getY()).thenReturn(65.0D);
        when(unpickable.getZ()).thenReturn(8.5D);
        when(unpickable.getBlockY()).thenReturn(65);
        when(unpickable.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(unpickable.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(unpickable.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        unpickable.xo = 8.5D;
        unpickable.yo = 65.0D;
        unpickable.zo = 8.5D;
        unpickable.pickupDelay = 32767;
        unpickable.age = 50;

        final net.minecraft.world.entity.item.ItemEntity pickable = mock(net.minecraft.world.entity.item.ItemEntity.class);
        when(pickable.getId()).thenReturn(502);
        when(pickable.isAlive()).thenReturn(true);
        when(pickable.isRemoved()).thenReturn(false);
        when(pickable.onGround()).thenReturn(true);
        when(pickable.isPassenger()).thenReturn(false);
        when(pickable.isVehicle()).thenReturn(false);
        when(pickable.isInWater()).thenReturn(false);
        when(pickable.isInLava()).thenReturn(false);
        when(pickable.isOnFire()).thenReturn(false);
        when(pickable.paper$getDespawnRate()).thenReturn(6000);
        when(pickable.getX()).thenReturn(8.6D);
        when(pickable.getY()).thenReturn(65.0D);
        when(pickable.getZ()).thenReturn(8.5D);
        when(pickable.getBlockY()).thenReturn(65);
        when(pickable.chunkPosition()).thenReturn(new ChunkPos(0, 0));
        when(pickable.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(pickable.goldleaf$incrementNonMobQuietTicks()).thenReturn(1);
        pickable.xo = 8.6D;
        pickable.yo = 65.0D;
        pickable.zo = 8.5D;
        pickable.pickupDelay = 0;
        pickable.age = 50;

        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, unpickable, 400L, 1, 600));
        assertTrue(scheduler.trySleepQuiescentEntity(level, worldData, pickable, 400L, 1, 600));

        // Player walks right next to both items: pickable item wakes, unpickable shulker stays dormant in O(1).
        final net.minecraft.server.level.ServerPlayer passerby = mock(net.minecraft.server.level.ServerPlayer.class);
        when(passerby.isSpectator()).thenReturn(false);
        when(passerby.isRemoved()).thenReturn(false);
        when(passerby.getX()).thenReturn(9.5D);
        when(passerby.getY()).thenReturn(65.0D);
        when(passerby.getZ()).thenReturn(8.5D);
        when(passerby.getBlockX()).thenReturn(9);
        when(passerby.getBlockY()).thenReturn(65);
        when(passerby.getBlockZ()).thenReturn(8);
        when(worldData.getLocalPlayers()).thenReturn(List.of(passerby));

        scheduler.beginEntityTick(level, worldData, 401L);
        assertFalse(scheduler.isDormant(pickable), "Pickable item must wake when player enters pickup proximity");
        assertTrue(scheduler.isDormant(unpickable), "Unpickable item must stay dormant and skip proximity bucket scan");

        // Local floor block break must still wake unpickable item via proximityCellBuckets (S-001).
        scheduler.onBlockMutated(worldData, 8, 64, 8, false, 402L);
        assertFalse(scheduler.isDormant(unpickable), "Floor block edit must still wake unpickable dormant item");
    }
}
