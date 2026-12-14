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
        final AdaptiveChunkGenBackpressure bp = new AdaptiveChunkGenBackpressure();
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
}
