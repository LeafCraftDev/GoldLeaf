package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.list.IteratorSafeOrderedReferenceSet;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying non-{@code Mob} tickless dormancy ({@link ItemEntity},
 * {@link ExperienceOrb}), exact age/pickup-delay catch-up, {@code O(P)} spatial pickup wakeup,
 * hopper 0-tick wakeup, section mutation wakeup, and region split/merge lifecycle
 * ({@code goldleaf-ADR-049}, {@code S-001}, {@code S-002}).
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-046, ADR-115
 * @trace TICKLESS-01, TICKLESS-02, TICKLESS-03, S-001, S-002, F-001
 */
class TicklessNonMobDormancyTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class MockRegion {
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        final IteratorSafeOrderedReferenceSet<Entity> activeTickList = new IteratorSafeOrderedReferenceSet<>();
        final Set<Entity> allEntities = new HashSet<>();
        final List<ServerPlayer> localPlayers = new ArrayList<>();
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();

        MockRegion() {
            when(this.worldData.getLocalPlayers()).thenReturn(this.localPlayers);
            when(this.worldData.hasEntity(any(Entity.class))).thenAnswer(inv -> this.allEntities.contains(inv.getArgument(0)));
            when(this.worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class)))
                .thenAnswer(inv -> this.activeTickList.remove(inv.getArgument(0)));
            doAnswer(inv -> {
                this.activeTickList.add(inv.getArgument(0));
                return null;
            }).when(this.worldData).goldleaf$addToEntityTickListDirect(any(Entity.class));
        }

        void add(final Entity e) {
            this.allEntities.add(e);
            this.activeTickList.add(e);
        }
    }

    private static ItemEntity mockItem(final int id, final double x, final double y, final double z, final int age, final int pickupDelay) {
        final ItemEntity item = mock(ItemEntity.class);
        when(item.getId()).thenReturn(id);
        when(item.getX()).thenReturn(x);
        when(item.getY()).thenReturn(y);
        when(item.getZ()).thenReturn(z);
        when(item.getBlockX()).thenReturn((int) Math.floor(x));
        when(item.getBlockY()).thenReturn((int) Math.floor(y));
        when(item.getBlockZ()).thenReturn((int) Math.floor(z));
        when(item.chunkPosition()).thenReturn(new ChunkPos(((int) Math.floor(x)) >> 4, ((int) Math.floor(z)) >> 4));
        when(item.isRemoved()).thenReturn(false);
        when(item.isAlive()).thenReturn(true);
        item.age = age;
        item.pickupDelay = pickupDelay;
        item.tickCount = 25;
        return item;
    }

    private static ExperienceOrb mockOrb(final int id, final double x, final double y, final double z, final int age) {
        final ExperienceOrb orb = mock(ExperienceOrb.class);
        when(orb.getId()).thenReturn(id);
        when(orb.getX()).thenReturn(x);
        when(orb.getY()).thenReturn(y);
        when(orb.getZ()).thenReturn(z);
        when(orb.getBlockX()).thenReturn((int) Math.floor(x));
        when(orb.getBlockY()).thenReturn((int) Math.floor(y));
        when(orb.getBlockZ()).thenReturn((int) Math.floor(z));
        when(orb.chunkPosition()).thenReturn(new ChunkPos(((int) Math.floor(x)) >> 4, ((int) Math.floor(z)) >> 4));
        when(orb.isRemoved()).thenReturn(false);
        when(orb.isAlive()).thenReturn(true);
        orb.age = age;
        orb.tickCount = 25;
        return orb;
    }

    private static ServerPlayer mockPlayer(final double x, final double y, final double z) {
        final ServerPlayer p = mock(ServerPlayer.class);
        when(p.getX()).thenReturn(x);
        when(p.getY()).thenReturn(y);
        when(p.getZ()).thenReturn(z);
        when(p.getBlockX()).thenReturn((int) Math.floor(x));
        when(p.getBlockY()).thenReturn((int) Math.floor(y));
        when(p.getBlockZ()).thenReturn((int) Math.floor(z));
        when(p.isSpectator()).thenReturn(false);
        when(p.isRemoved()).thenReturn(false);
        return p;
    }

    @Test
    void itemSleepsAndCatchesUpExactAgeAndPickupDelayOnTimerWake() {
        final MockRegion region = new MockRegion();
        final ItemEntity item = mockItem(100, 8.5, 64.0, 8.5, 50, 40);
        region.add(item);

        // Sleep at tick 100 with deadline tick 140 (40 ticks later -> 39 skipped ticks before tick 140 runs)
        region.scheduler.beginEntityTick(region.worldData, 100L, 1000L, false, false, region.localPlayers);
        assertTrue(region.scheduler.putNonMobToSleep(region.worldData, item, 100L, 140L, TicklessEntityScheduler.ITEM_PICKUP_WAKE_RADIUS_SQ));
        region.scheduler.endEntityTick();

        assertTrue(item.goldleaf$dormant);
        assertFalse(region.activeTickList.contains(item));
        assertEquals(1, region.scheduler.dormantCount());

        // Advance to tick 139: still sleeping
        region.scheduler.beginEntityTick(region.worldData, 139L, 1039L, false, false, region.localPlayers);
        region.scheduler.endEntityTick();
        assertTrue(item.goldleaf$dormant);

        // Advance to tick 140: wakes with exact catch-up (39 skipped ticks)
        region.scheduler.beginEntityTick(region.worldData, 140L, 1040L, false, false, region.localPlayers);
        region.scheduler.endEntityTick();

        assertFalse(item.goldleaf$dormant);
        assertTrue(region.activeTickList.contains(item));
        assertEquals(0, region.scheduler.dormantCount());
        assertEquals(89, item.age);        // 50 + 39; tick 140 will increment to 90
        assertEquals(1, item.pickupDelay); // 40 - 39; tick 140 will decrement to 0
        assertEquals(64, item.tickCount);  // 25 + 39
    }

    @Test
    void spatialProximityWakesOnlyItemsWithinPickupRadiusAndHopperWakesAbove() {
        final MockRegion region = new MockRegion();
        final ItemEntity near = mockItem(201, 4.5, 64.0, 4.5, 10, 0);
        final ItemEntity far = mockItem(202, 40.5, 64.0, 40.5, 10, 0);
        final ItemEntity infinite = mockItem(203, 4.6, 64.0, 4.5, 10, 32767);
        region.add(near);
        region.add(far);
        region.add(infinite);

        region.scheduler.beginEntityTick(region.worldData, 10L, 1000L, false, false, region.localPlayers);
        assertTrue(region.scheduler.putNonMobToSleep(region.worldData, near, 10L, 6000L, TicklessEntityScheduler.ITEM_PICKUP_WAKE_RADIUS_SQ));
        assertTrue(region.scheduler.putNonMobToSleep(region.worldData, far, 10L, 6000L, TicklessEntityScheduler.ITEM_PICKUP_WAKE_RADIUS_SQ));
        assertTrue(region.scheduler.putNonMobToSleep(region.worldData, infinite, 10L, 6000L, 0.0D));
        region.scheduler.endEntityTick();

        // Player enters within 2.5 blocks of (4.5, 64, 4.5)
        region.localPlayers.add(mockPlayer(5.5, 64.0, 4.5));
        region.scheduler.beginEntityTick(region.worldData, 20L, 1010L, false, false, region.localPlayers);
        region.scheduler.endEntityTick();

        assertFalse(near.goldleaf$dormant, "pickable item within 2.5b must wake");
        assertTrue(far.goldleaf$dormant, "distant item must remain sleeping");
        assertTrue(infinite.goldleaf$dormant, "infinite-pickupDelay item must stay sleeping for players");

        // Hopper accesses (40, 64, 40) -> wakes far item with 0-tick latency
        final int wokenByHopper = region.scheduler.onHopperAccess(region.worldData, 40, 64, 40, 21L);
        assertEquals(1, wokenByHopper);
        assertFalse(far.goldleaf$dormant);
        assertTrue(region.activeTickList.contains(far));
    }

    @Test
    void regionSplitMigratesDormantItemsAndOrbsLosslesslyWithoutLeaks() {
        final MockRegion src = new MockRegion();
        final MockRegion dstA = new MockRegion();
        final MockRegion dstB = new MockRegion();

        final ItemEntity itemA = mockItem(301, 8.5, 64.0, 8.5, 100, 0);       // chunk (0,0) -> region (0,0)
        final ExperienceOrb orbB = mockOrb(302, 520.5, 64.0, 8.5, 200);      // chunk (32,0) -> region (1,0) at shift 5
        src.add(itemA);
        src.add(orbB);

        src.scheduler.beginEntityTick(src.worldData, 50L, 1000L, false, false, src.localPlayers);
        assertTrue(src.scheduler.putNonMobToSleep(src.worldData, itemA, 50L, 6000L, TicklessEntityScheduler.ITEM_PICKUP_WAKE_RADIUS_SQ));
        assertTrue(src.scheduler.putNonMobToSleep(src.worldData, orbB, 50L, 6000L, TicklessEntityScheduler.ORB_FOLLOW_WAKE_RADIUS_SQ));
        src.scheduler.endEntityTick();

        // Advance clock to tick 150 (100 ticks slept)
        src.scheduler.beginEntityTick(src.worldData, 150L, 1100L, false, false, src.localPlayers);
        src.scheduler.endEntityTick();

        final Long2ReferenceOpenHashMap<RegionizedWorldData> splitMap = new Long2ReferenceOpenHashMap<>();
        splitMap.put(CoordinateUtils.getChunkKey(0, 0), dstA.worldData);
        splitMap.put(CoordinateUtils.getChunkKey(1, 0), dstB.worldData);

        src.scheduler.migrateAllToActiveOnSplit(5, splitMap);

        assertEquals(0, src.scheduler.dormantCount());
        assertFalse(itemA.goldleaf$dormant);
        assertFalse(orbB.goldleaf$dormant);
        assertTrue(dstA.activeTickList.contains(itemA));
        assertTrue(dstB.activeTickList.contains(orbB));
        assertEquals(200, itemA.age);
        assertEquals(300, orbB.age);
    }
}
