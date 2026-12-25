package dev.leafcraft.goldleaf.compute;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link EntityCollisionGrid} returns bit-exact equivalent candidate sets
 * compared to brute-force {@code O(P^2)} AABB scanning across dense overlapping crowds, and
 * releases all entity references on {@code clear()} ({@code S-001}, {@code S-002}).
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-051, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, F-001
 */
@org.bukkit.support.environment.VanillaFeature
class EntityCollisionGridTest {

    private static Entity mockEntity(final int id, final double x, final double y, final double z) {
        final Entity e = mock(Entity.class);
        when(e.getId()).thenReturn(id);
        when(e.getX()).thenReturn(x);
        when(e.getY()).thenReturn(y);
        when(e.getZ()).thenReturn(z);
        when(e.getBlockX()).thenReturn((int) Math.floor(x));
        when(e.getBlockZ()).thenReturn((int) Math.floor(z));
        when(e.isRemoved()).thenReturn(false);
        when(e.getBoundingBox()).thenReturn(new AABB(x - 0.3D, y, z - 0.3D, x + 0.3D, y + 1.8D, z + 0.3D));
        return e;
    }

    @Test
    void matchesBruteForcePushCandidateSetsAcrossDenseCrowd() {
        final Random rng = new Random(0x6B67C011L);
        final int count = 200;
        final Entity[] crowd = new Entity[count];
        for (int i = 0; i < count; i++) {
            final double x = 0.5D + rng.nextDouble() * 14.5D; // inside chunk (0,0)
            final double z = 0.5D + rng.nextDouble() * 14.5D;
            crowd[i] = mockEntity(i + 1, x, 64.0D, z);
        }

        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(100L);
        grid.indexChunkEntities(0L, crowd, crowd.length);
        assertEquals(count, grid.indexedEntityCount());

        final Predicate<Entity> evenOnly = e -> (e.getId() & 1) == 0;
        final List<Entity> gridOut = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final Entity self = crowd[i];
            final AABB box = self.getBoundingBox();

            final Set<Entity> brute = new HashSet<>();
            for (int j = 0; j < count; j++) {
                final Entity other = crowd[j];
                if (other != self && other.getBoundingBox().intersects(box) && evenOnly.test(other)) {
                    brute.add(other);
                }
            }

            gridOut.clear();
            grid.queryChunk(0, 0, self, box, gridOut, evenOnly);
            assertEquals(brute.size(), gridOut.size(), "candidate count mismatch for entity " + i);
            assertEquals(brute, new HashSet<>(gridOut), "candidate set mismatch for entity " + i);
        }

        grid.clear();
        assertEquals(0, grid.indexedEntityCount());
    }

    @Test
    void directChunkHeadsPickableFilterAndShortCircuitHasAnyMatchBruteForce() {
        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(200L);
        final long chunkKey = EntityCollisionGrid.packChunkKey(0, 0);
        final int[] heads = grid.beginChunkIndexAndGetHeads(chunkKey);
        org.junit.jupiter.api.Assertions.assertNotNull(heads);
        org.junit.jupiter.api.Assertions.assertNull(grid.beginChunkIndexAndGetHeads(chunkKey));

        final net.minecraft.world.entity.item.ItemEntity pickable = mock(net.minecraft.world.entity.item.ItemEntity.class);
        when(pickable.getX()).thenReturn(4.5D);
        when(pickable.getY()).thenReturn(64.0D);
        when(pickable.getZ()).thenReturn(4.5D);
        when(pickable.isRemoved()).thenReturn(false);
        when(pickable.getBoundingBox()).thenReturn(new AABB(4.25D, 64.0D, 4.25D, 4.75D, 64.5D, 4.75D));
        pickable.pickupDelay = 0;

        final net.minecraft.world.entity.item.ItemEntity locked = mock(net.minecraft.world.entity.item.ItemEntity.class);
        when(locked.getX()).thenReturn(4.5D);
        when(locked.getY()).thenReturn(64.0D);
        when(locked.getZ()).thenReturn(4.5D);
        when(locked.isRemoved()).thenReturn(false);
        when(locked.getBoundingBox()).thenReturn(new AABB(4.25D, 64.0D, 4.25D, 4.75D, 64.5D, 4.75D));
        locked.pickupDelay = 32767;

        grid.indexPickableItemBatchForChunk(chunkKey, heads, new Entity[] { pickable, locked }, 2);
        assertEquals(1, grid.indexedEntityCount(), "Unpickable pickupDelay>0 items must be skipped");

        final AABB hitBox = new AABB(4.0D, 63.5D, 4.0D, 5.0D, 65.0D, 5.0D);
        final AABB missBox = new AABB(12.0D, 63.5D, 12.0D, 13.0D, 65.0D, 13.0D);
        org.junit.jupiter.api.Assertions.assertTrue(grid.hasAnyInChunk(0, 0, null, hitBox, null));
        org.junit.jupiter.api.Assertions.assertFalse(grid.hasAnyInChunk(0, 0, pickable, hitBox, null));
        org.junit.jupiter.api.Assertions.assertFalse(grid.hasAnyInChunk(0, 0, null, missBox, null));

        final List<Entity> out = new ArrayList<>();
        grid.queryChunk(0, 0, null, hitBox, out, null);
        assertEquals(List.of(pickable), out);
        grid.clear();
    }

    @Test
    void hasAnyHardCollisionInChunkMatchesCollisionUtilSemantics() {
        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(300L);
        final long chunkKey = EntityCollisionGrid.packChunkKey(0, 0);
        final int[] heads = grid.beginChunkIndexAndGetHeads(chunkKey);

        final Entity spectatorBoat = mockEntity(10, 6.5D, 64.0D, 6.5D);
        when(spectatorBoat.isSpectator()).thenReturn(true);
        when(spectatorBoat.canBeCollidedWith(org.mockito.ArgumentMatchers.any())).thenReturn(true);

        final Entity solidBoat = mockEntity(11, 7.6D, 64.0D, 6.5D);
        when(solidBoat.isSpectator()).thenReturn(false);
        when(solidBoat.canBeCollidedWith(org.mockito.ArgumentMatchers.any())).thenReturn(true);

        final Entity queryItem = mockEntity(12, 6.6D, 64.0D, 6.5D);
        when(queryItem.canCollideWith(solidBoat)).thenReturn(true);
        when(queryItem.canCollideWith(spectatorBoat)).thenReturn(true);

        grid.indexSectionBatchForChunk(chunkKey, heads, new Entity[] { spectatorBoat, solidBoat }, 2);

        // Center cell contains only spectatorBoat (must be ignored); neighbor cell contains solidBoat (must match).
        final AABB overlapSolid = new AABB(6.3D, 64.0D, 6.3D, 7.4D, 64.5D, 6.8D);
        final AABB onlySpectator = new AABB(6.3D, 64.0D, 6.3D, 6.7D, 64.5D, 6.7D);
        org.junit.jupiter.api.Assertions.assertFalse(grid.hasAnyHardCollisionInChunk(0, 0, queryItem, onlySpectator, null));
        org.junit.jupiter.api.Assertions.assertTrue(grid.hasAnyHardCollisionInChunk(0, 0, queryItem, overlapSolid, null));
        org.junit.jupiter.api.Assertions.assertTrue(grid.hasAnyHardCollisionInChunk(0, 0, null, overlapSolid, null));
        org.junit.jupiter.api.Assertions.assertFalse(grid.hasAnyHardCollisionInChunk(0, 0, solidBoat, overlapSolid, null));
        org.junit.jupiter.api.Assertions.assertFalse(
            grid.hasAnyHardCollisionInChunk(0, 0, queryItem, overlapSolid, e -> e.getId() != 11)
        );
        grid.clear();
    }

    @Test
    void queryChunkPushableFastMatchesBruteForceMinecartsOnlyAndVehicleCap() {
        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(400L);
        final long chunkKey = EntityCollisionGrid.packChunkKey(0, 0);
        final int[] heads = grid.beginChunkIndexAndGetHeads(chunkKey);

        final net.minecraft.world.entity.vehicle.boat.AbstractBoat selfBoat =
            mock(net.minecraft.world.entity.vehicle.boat.AbstractBoat.class);
        when(selfBoat.getX()).thenReturn(4.5D);
        when(selfBoat.getY()).thenReturn(64.0D);
        when(selfBoat.getZ()).thenReturn(4.5D);
        when(selfBoat.isRemoved()).thenReturn(false);
        when(selfBoat.isVehicle()).thenReturn(false);
        when(selfBoat.getBoundingBox()).thenReturn(new AABB(3.8D, 64.0D, 3.8D, 5.2D, 64.6D, 5.2D));

        final List<Entity> entities = new ArrayList<>();
        entities.add(selfBoat);
        for (int i = 0; i < 6; i++) {
            final net.minecraft.world.entity.vehicle.boat.AbstractBoat b =
                mock(net.minecraft.world.entity.vehicle.boat.AbstractBoat.class);
            when(b.getX()).thenReturn(4.5D);
            when(b.getY()).thenReturn(64.0D);
            when(b.getZ()).thenReturn(4.5D);
            when(b.isRemoved()).thenReturn(false);
            when(b.isVehicle()).thenReturn(false);
            when(b.getBoundingBox()).thenReturn(new AABB(3.8D, 64.0D, 3.8D, 5.2D, 64.6D, 5.2D));
            entities.add(b);
        }
        for (int i = 0; i < 5; i++) {
            final net.minecraft.world.entity.vehicle.minecart.AbstractMinecart c =
                mock(net.minecraft.world.entity.vehicle.minecart.AbstractMinecart.class);
            when(c.getX()).thenReturn(4.5D);
            when(c.getY()).thenReturn(64.0D);
            when(c.getZ()).thenReturn(4.5D);
            when(c.isRemoved()).thenReturn(false);
            when(c.isVehicle()).thenReturn(false);
            when(c.isFurnace()).thenReturn(false);
            when(c.getBoundingBox()).thenReturn(new AABB(4.0D, 64.0D, 4.0D, 5.0D, 64.7D, 5.0D));
            entities.add(c);
        }
        final net.minecraft.world.entity.LivingEntity living = mock(net.minecraft.world.entity.LivingEntity.class);
        when(living.getX()).thenReturn(4.5D);
        when(living.getY()).thenReturn(64.0D);
        when(living.getZ()).thenReturn(4.5D);
        when(living.isRemoved()).thenReturn(false);
        when(living.isSpectator()).thenReturn(false);
        when(living.isPushable()).thenReturn(true);
        when(living.canCollideWithBukkit(selfBoat)).thenReturn(true);
        when(living.getBoundingBox()).thenReturn(new AABB(4.2D, 64.0D, 4.2D, 4.8D, 65.8D, 4.8D));
        entities.add(living);

        grid.indexSectionBatchForChunk(chunkKey, heads, entities.toArray(new Entity[0]), entities.size());

        final AABB queryBox = new AABB(3.5D, 63.5D, 3.5D, 5.5D, 66.0D, 5.5D);
        final List<Entity> uncapped = new ArrayList<>();
        final int uncappedUnridden = grid.queryChunkPushableFast(0, 0, selfBoat, queryBox, uncapped, true, false, 0, true);
        assertEquals(12, uncapped.size(), "Uncapped query must return all 6 boats + 5 minecarts + 1 living");
        assertEquals(11, uncappedUnridden);

        final List<Entity> cartsOnly = new ArrayList<>();
        final int cartsCapped = grid.queryChunkPushableFast(0, 0, selfBoat, queryBox, cartsOnly, true, true, 3, true);
        assertEquals(3, cartsOnly.size(), "minecartsOnly with cap=3 must stop after 3 minecarts");
        assertEquals(3, cartsCapped);
        org.junit.jupiter.api.Assertions.assertTrue(
            cartsOnly.stream().allMatch(e -> e instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart)
        );

        final List<Entity> cappedWithLiving = new ArrayList<>();
        final int addedWithLiving = grid.queryChunkPushableFast(0, 0, selfBoat, queryBox, cappedWithLiving, true, false, 2, true);
        assertEquals(2, addedWithLiving, "Unridden vehicles must cap at 2");
        assertEquals(3, cappedWithLiving.size(), "LivingEntity must never be dropped by unridden vehicle cap");
        org.junit.jupiter.api.Assertions.assertTrue(cappedWithLiving.contains(living));

        final List<Entity> zeroVehiclesKeepLiving = new ArrayList<>();
        final int addedZero = grid.queryChunkPushableFast(0, 0, selfBoat, queryBox, zeroVehiclesKeepLiving, true, false, -1, true);
        assertEquals(0, addedZero);
        assertEquals(List.of(living), zeroVehiclesKeepLiving, "Negative cap skips unridden vehicles while keeping LivingEntity");
        grid.clear();
    }

    @Test
    void collectHardCollisionAABBsInChunkMatchesCollisionUtilSemantics() {
        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(500L);
        final long chunkKey = EntityCollisionGrid.packChunkKey(0, 0);
        final int[] heads = grid.beginChunkIndexAndGetHeads(chunkKey);

        final Entity spectator = mockEntity(20, 5.5D, 64.0D, 5.5D);
        when(spectator.isSpectator()).thenReturn(true);
        when(spectator.canBeCollidedWith(org.mockito.ArgumentMatchers.any())).thenReturn(true);

        final Entity boatA = mockEntity(21, 5.5D, 64.0D, 5.5D);
        when(boatA.isSpectator()).thenReturn(false);
        when(boatA.canBeCollidedWith(org.mockito.ArgumentMatchers.any())).thenReturn(true);

        final Entity boatB = mockEntity(22, 6.0D, 64.0D, 5.5D);
        when(boatB.isSpectator()).thenReturn(false);
        when(boatB.canBeCollidedWith(org.mockito.ArgumentMatchers.any())).thenReturn(true);

        final Entity query = mockEntity(23, 5.5D, 64.0D, 5.5D);
        when(query.canCollideWith(boatA)).thenReturn(true);
        when(query.canCollideWith(boatB)).thenReturn(true);
        when(query.canCollideWith(spectator)).thenReturn(true);

        grid.indexSectionBatchForChunk(chunkKey, heads, new Entity[] { spectator, boatA, boatB }, 3);

        final AABB box = new AABB(5.0D, 64.0D, 5.0D, 6.5D, 65.0D, 6.0D);
        final List<AABB> aabbs = new ArrayList<>();
        org.junit.jupiter.api.Assertions.assertTrue(grid.collectHardCollisionAABBsInChunk(0, 0, query, box, aabbs, null));
        assertEquals(2, aabbs.size(), "Must collect exactly boatA and boatB AABBs and skip spectator");
        org.junit.jupiter.api.Assertions.assertTrue(aabbs.contains(boatA.getBoundingBox()));
        org.junit.jupiter.api.Assertions.assertTrue(aabbs.contains(boatB.getBoundingBox()));
        grid.clear();
    }
}
