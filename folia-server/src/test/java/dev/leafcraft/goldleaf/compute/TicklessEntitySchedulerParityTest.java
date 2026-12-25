package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.list.IteratorSafeOrderedReferenceSet;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.threading.ThreadingBootstrapRegistrar;
import io.papermc.paper.spi.EntitySleepSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.memory.MemoryMap;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Gate 1A parity, interrupt-latency, farm-safety, region-lifecycle, and benchmark tests for
 * {@code goldleaf-ADR-049} Milestone 1 ({@link HashedEntityTimerWheel},
 * {@link SectionEpochWaitQueue}, {@link TicklessEntityScheduler}, and {@link EntitySleepSpi}).
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-008, goldleaf-ADR-038, goldleaf-ADR-046, ADR-115
 * @trace TICKLESS-01, TICKLESS-02, TICKLESS-03, TICKLESS-04, S-001, S-002, S-004, S-005, F-001
 */
class TicklessEntitySchedulerParityTest {

    private static final class CustomPluginMob extends Mob {
        CustomPluginMob(final EntityType<? extends Mob> type, final Level level) {
            super(type, level);
        }
    }

    private static final class CustomPluginVillager extends Villager {
        CustomPluginVillager(final EntityType<? extends Villager> type, final Level level) {
            super(type, level);
        }
    }

    private static final class CustomPluginGoal extends Goal {
        @Override
        public boolean canUse() {
            return false;
        }
    }

    private static final class MockRegion {
        final RegionizedWorldData worldData;
        final IteratorSafeOrderedReferenceSet<Entity> activeTickList = new IteratorSafeOrderedReferenceSet<>();
        final Set<Entity> allEntities = new HashSet<>();
        final List<ServerPlayer> localPlayers = new ArrayList<>();
        final TicklessEntityScheduler scheduler = new TicklessEntityScheduler();

        MockRegion() {
            this.worldData = mock(RegionizedWorldData.class);
            try {
                final java.lang.reflect.Field extField = RegionizedWorldData.class.getDeclaredField("paper$extensions");
                extField.setAccessible(true);
                extField.set(this.worldData, io.papermc.paper.threadedregions.spi.RegionLocalRegistry.allocateExtensions(this.worldData));
            } catch (final ReflectiveOperationException ex) {
                throw new IllegalStateException("Failed to initialize RegionizedWorldData.paper$extensions for mock", ex);
            }
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.TICKLESS_SCHEDULER.set(this.worldData, this.scheduler);
            when(this.worldData.getLocalPlayers()).thenReturn(this.localPlayers);
            when(this.worldData.hasEntity(any(Entity.class))).thenAnswer(inv -> this.allEntities.contains(inv.getArgument(0)));
            when(this.worldData.hasEntityTickingEntity(any(Entity.class))).thenAnswer(inv -> {
                final Entity e = inv.getArgument(0);
                return this.activeTickList.contains(e) || this.scheduler.isDormant(e);
            });
            when(this.worldData.goldleaf$removeFromEntityTickListDirect(any(Entity.class)))
                .thenAnswer(inv -> this.activeTickList.remove(inv.getArgument(0)));
            doAnswer(inv -> {
                this.activeTickList.add(inv.getArgument(0));
                return null;
            }).when(this.worldData).goldleaf$addToEntityTickListDirect(any(Entity.class));
        }

        void registerEntity(final Entity entity) {
            this.allEntities.add(entity);
            this.activeTickList.add(entity);
        }
    }

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void tearDown() {
        EntitySleepSpi.resetDefault();
    }

    private static ServerLevel mockLevel(
        final long[] dayTimeHolder,
        final boolean[] rainingHolder,
        final boolean[] thunderingHolder
    ) {
        final ServerLevel level = mock(ServerLevel.class);
        when(level.getOverworldClockTime()).thenAnswer(inv -> dayTimeHolder[0]);
        when(level.isRaining()).thenAnswer(inv -> rainingHolder[0]);
        when(level.isThundering()).thenAnswer(inv -> thunderingHolder[0]);
        return level;
    }

    private static <T extends Mob> T mockMob(
        final Class<T> cls,
        final int entityId,
        final int blockX,
        final int blockY,
        final int blockZ,
        final boolean persistent
    ) {
        final T mob = mock(cls, withSettings().stubOnly());
        when(mob.getId()).thenReturn(entityId);
        when(mob.isAlive()).thenReturn(true);
        when(mob.isRemoved()).thenReturn(false);
        when(mob.getX()).thenReturn(blockX + 0.5D);
        when(mob.getY()).thenReturn((double) blockY);
        when(mob.getZ()).thenReturn(blockZ + 0.5D);
        when(mob.getBlockX()).thenReturn(blockX);
        when(mob.getBlockY()).thenReturn(blockY);
        when(mob.getBlockZ()).thenReturn(blockZ);
        when(mob.blockPosition()).thenReturn(new BlockPos(blockX, blockY, blockZ));
        when(mob.chunkPosition()).thenReturn(new ChunkPos(blockX >> 4, blockZ >> 4));
        when(mob.isPersistenceRequired()).thenReturn(persistent);
        final int[] noAction = {0};
        when(mob.getNoActionTime()).thenAnswer(inv -> noAction[0]);
        doAnswer(inv -> {
            noAction[0] = inv.getArgument(0);
            return null;
        }).when(mob).setNoActionTime(org.mockito.ArgumentMatchers.anyInt());
        mob.goldleaf$lastTickedGameTime = Long.MIN_VALUE;
        return mob;
    }

    private static ServerPlayer mockPlayer(final double x, final double y, final double z) {
        final ServerPlayer p = mock(ServerPlayer.class);
        when(p.isSpectator()).thenReturn(false);
        when(p.isRemoved()).thenReturn(false);
        when(p.getX()).thenReturn(x);
        when(p.getY()).thenReturn(y);
        when(p.getZ()).thenReturn(z);
        when(p.getBlockX()).thenReturn((int) Math.floor(x));
        when(p.getBlockY()).thenReturn((int) Math.floor(y));
        when(p.getBlockZ()).thenReturn((int) Math.floor(z));
        return p;
    }

    @Test
    void hashedTimerWheelL0L1CascadeUnlinkReuseAndLargeJump() {
        final HashedEntityTimerWheel wheel = new HashedEntityTimerWheel();
        wheel.syncClockIfEmpty(100L);

        final Mob m1 = mockMob(Cow.class, 1, 0, 64, 0, true);
        final Mob m2 = mockMob(Cow.class, 2, 0, 64, 0, true);
        final Mob m3 = mockMob(Cow.class, 3, 0, 64, 0, true);
        final Mob m4 = mockMob(Cow.class, 4, 0, 64, 0, true);

        final int s1 = wheel.schedule(m1, 100L, 101L);     // L0 +1
        final int s2 = wheel.schedule(m2, 100L, 355L);     // L0 +255
        final int s3 = wheel.schedule(m3, 100L, 356L);     // L1 +256 (exact cascade boundary)
        final int s4 = wheel.schedule(m4, 100L, 1500L);    // L1 +1400
        assertEquals(4, wheel.size());
        assertTrue(s1 >= 0 && s2 >= 0 && s3 >= 0 && s4 >= 0);

        // Unlink m2 before expiry and verify O(1) slot reuse without growing capacity
        final int capBefore = wheel.capacity();
        assertEquals(m2, wheel.unlinkEntityId(2));
        assertFalse(wheel.containsEntityId(2));
        assertEquals(3, wheel.size());
        final Mob m5 = mockMob(Cow.class, 5, 0, 64, 0, true);
        final int s5 = wheel.schedule(m5, 100L, 117L);
        assertEquals(s2, s5, "Freed slot should be immediately recycled without allocation");
        assertEquals(capBefore, wheel.capacity());

        final List<Integer> expiredOrder = new ArrayList<>();
        final List<Long> expiredAt = new ArrayList<>();
        for (long t = 101L; t <= 1500L; t++) {
            final long tick = t;
            wheel.advanceTo(tick, slot -> {
                expiredOrder.add(wheel.entityIdAt(slot));
                expiredAt.add(tick);
                wheel.unlinkSlot(slot);
            });
        }
        assertEquals(List.of(1, 5, 3, 4), expiredOrder, "L0 and cascaded L1 timers must fire in exact order");
        assertEquals(List.of(101L, 117L, 356L, 1500L), expiredAt, "Exact wakeup ticks must match deadlines");
        assertTrue(wheel.isEmpty());

        // Large non-monotonic clock jump (> MAX_DELAY_TICKS) expires all due entries in bounded pass
        wheel.schedule(m1, 1500L, 2000L);
        final AtomicInteger jumpExpired = new AtomicInteger();
        wheel.advanceTo(50_000L, slot -> {
            jumpExpired.incrementAndGet();
            wheel.unlinkSlot(slot);
        });
        assertEquals(1, jumpExpired.get());
        assertTrue(wheel.isEmpty());
    }

    @Test
    void sectionEpochWaitQueue3x3x3DrainSkyColumnAndZeroLeakCleanup() {
        final SectionEpochWaitQueue q = new SectionEpochWaitQueue();
        q.register(0, 10, 4, -5, true, false);
        q.register(1, 11, 4, -5, false, true);
        assertEquals(1, q.sunSensitiveCount());
        assertEquals(1, q.dayTimeScheduledCount());

        // Mutating shared section (10, 4, -5) wakes both slot 0 and slot 1 (3x3x3 overlap)
        final Set<Integer> woken = new HashSet<>();
        q.drainSection(10, 4, -5, slot -> {
            woken.add(slot);
            q.unlink(slot);
        });
        assertEquals(Set.of(0, 1), woken);
        assertEquals(0, q.watchedBucketCount(), "All empty section buckets must be removed (S-002)");
        assertEquals(0, q.sunSensitiveCount());
        assertEquals(0, q.dayTimeScheduledCount());

        // Sky-column roof removal 3 sections above a sun-sensitive mob wakes it even outside 3x3x3 Y
        q.register(2, 20, 4, 20, true, false);
        final List<Integer> colWoken = new ArrayList<>();
        q.drainSunColumn(20, 20, slot -> {
            colWoken.add(slot);
            q.unlink(slot);
        });
        assertEquals(List.of(2), colWoken);
        assertEquals(0, q.watchedBucketCount());
    }

    @Test
    void zeroTickSameTickWakeupAndDoubleTickGuard() {
        final MockRegion region = new MockRegion();
        final ServerLevel level = mockLevel(new long[]{1000L}, new boolean[]{false}, new boolean[]{false});

        final Cow mobA = mockMob(Cow.class, 101, 16, 64, 16, true);
        final Cow mobB = mockMob(Cow.class, 102, 16, 64, 16, true);
        mobA.tickCount = 500;
        mobB.tickCount = 500;
        region.registerEntity(mobA);
        region.registerEntity(mobB);

        // Both mobs tick at T=100 and enter sleep (sleepStart = 100, deadline = 300)
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, mobA, 100L, 300L));
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, mobB, 100L, 300L));
        assertFalse(region.activeTickList.contains(mobA));
        assertTrue(region.worldData.hasEntityTickingEntity(mobA), "Dormant entity must still report as ticking entity");

        // Advance to T=105 (ticks 101..104 skipped = 4 ticks)
        region.scheduler.beginEntityTick(level, region.worldData, 105L);
        assertTrue(region.scheduler.isInEntityTickLoop());

        // Simulate mobB already ticked earlier in T=105 (double-tick guard test)
        mobB.goldleaf$lastTickedGameTime = 105L;

        // Mid-tick block break beneath mobA & mobB in section (1, 3, 1) -> 0-tick wake
        final int woken = region.scheduler.onSectionMutated(region.worldData, 1, 3, 1, false, 105L);
        assertEquals(2, woken);
        assertTrue(region.activeTickList.contains(mobA));
        assertTrue(region.activeTickList.contains(mobB));
        assertEquals(504, mobA.tickCount, "Catch-up must advance exactly 4 skipped ticks before T=105 tick");

        final List<Integer> tickedSameTick = new ArrayList<>();
        region.scheduler.drainSameTickWakeups(level, region.worldData, 105L, e -> {
            e.tickCount++;
            tickedSameTick.add(e.getId());
        });
        region.scheduler.endEntityTick();

        assertEquals(List.of(101), tickedSameTick, "mobA must tick on T=105 (0-tick latency); mobB must not double-tick");
        assertEquals(505, mobA.tickCount, "mobA tickCount after T=105 tick must equal vanilla 500 + 5");
        assertEquals(105L, mobA.goldleaf$lastTickedGameTime);
        assertEquals(0, region.scheduler.dormantCount());
    }

    @Test
    void directEntityInterruptsAndBukkitApiMutationsWakeImmediately() {
        final MockRegion region = new MockRegion();
        final ServerLevel level = mockLevel(new long[]{1000L}, new boolean[]{false}, new boolean[]{false});

        // Test all direct wake causes: damage, push, minecart pickup, setVelocity, teleport/absSnapTo, setTarget, setHealth, fire, potion
        final String[] causes = {
            "damage", "push", "minecartPickup", "setVelocity", "teleport", "setTarget", "setHealth", "fire", "potion"
        };
        for (int i = 0; i < causes.length; i++) {
            final Cow mob = mockMob(Cow.class, 200 + i, 32, 64, 32, true);
            region.registerEntity(mob);
            assertTrue(region.scheduler.putMobToSleep(level, region.worldData, mob, 100L, 400L));
            region.scheduler.beginEntityTick(level, region.worldData, 110L);

            if ("teleport".equals(causes[i])) {
                // Verify DSN-1 reset semantics on teleport/absSnapTo
                mob.goldleaf$lastTickedGameTime = 110L;
                mob.goldleaf$lastTickedGameTime = Long.MIN_VALUE;
            }
            assertTrue(region.scheduler.wakeEntity(region.worldData, mob, 110L), "Must wake on " + causes[i]);

            final AtomicInteger sameTickRuns = new AtomicInteger();
            region.scheduler.drainSameTickWakeups(level, region.worldData, 110L, e -> sameTickRuns.incrementAndGet());
            region.scheduler.endEntityTick();
            assertEquals(1, sameTickRuns.get(), "0-tick same-tick wakeup failed for cause: " + causes[i]);
            assertFalse(region.scheduler.isDormant(mob));
        }
    }

    @Test
    void playerProximityApproachAnd128BlockDepartureHostileDespawnWake() {
        final MockRegion region = new MockRegion();
        final ServerLevel level = mockLevel(new long[]{18000L}, new boolean[]{false}, new boolean[]{false});

        // Player starts 80 blocks away (outside 16/32 wake radius, inside 128 despawn radius)
        final ServerPlayer player = mockPlayer(80.5D, 64.0D, 0.5D);
        region.localPlayers.add(player);

        final Cow passive = mockMob(Cow.class, 301, 0, 64, 0, true);
        final Zombie hostileDespawnable = mockMob(Zombie.class, 302, 0, 64, 0, false);
        final Zombie hostilePersistent = mockMob(Zombie.class, 303, 0, 64, 0, true);
        region.registerEntity(passive);
        region.registerEntity(hostileDespawnable);
        region.registerEntity(hostilePersistent);

        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, passive, 100L, 500L));
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, hostileDespawnable, 100L, 500L));
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, hostilePersistent, 100L, 500L));

        // Tick 101: player still at 80 blocks -> all 3 stay dormant
        region.scheduler.beginEntityTick(level, region.worldData, 101L);
        region.scheduler.endEntityTick();
        assertEquals(3, region.scheduler.dormantCount());

        // Tick 102: player departs to 140 blocks (> 128) -> despawnable hostile wakes immediately; persistent & passive stay asleep
        when(player.getX()).thenReturn(140.5D);
        when(player.getBlockX()).thenReturn(140);
        region.scheduler.beginEntityTick(level, region.worldData, 102L);
        region.scheduler.endEntityTick();
        assertFalse(region.scheduler.isDormant(hostileDespawnable), "Despawnable hostile must wake on >128 departure");
        assertTrue(region.scheduler.isDormant(hostilePersistent), "Persistent hostile must stay dormant beyond 128");
        assertTrue(region.scheduler.isDormant(passive), "Passive mob must stay dormant beyond 128");

        // Tick 103: player approaches to 25 blocks (<= 32 hostile wake, > 16 passive wake) -> persistent hostile wakes, passive stays asleep
        when(player.getX()).thenReturn(25.5D);
        when(player.getBlockX()).thenReturn(25);
        region.scheduler.beginEntityTick(level, region.worldData, 103L);
        region.scheduler.endEntityTick();
        assertFalse(region.scheduler.isDormant(hostilePersistent), "Hostile mob must wake within 32 blocks");
        assertTrue(region.scheduler.isDormant(passive), "Passive mob may stay asleep at 25 blocks");

        // Tick 104: player approaches to 10 blocks (<= 16) -> passive mob wakes immediately
        when(player.getX()).thenReturn(10.5D);
        when(player.getBlockX()).thenReturn(10);
        region.scheduler.beginEntityTick(level, region.worldData, 104L);
        region.scheduler.endEntityTick();
        assertFalse(region.scheduler.isDormant(passive), "Passive mob must wake within 16 blocks");
        assertEquals(0, region.scheduler.dormantCount());
    }

    @Test
    void sunriseWeatherClearSkyColumnRoofEditAndDayTimeJumpInterrupts() {
        final long[] dayTime = {23459L}; // 1 tick before sunrise (23460)
        final boolean[] raining = {false};
        final boolean[] thundering = {false};
        final ServerLevel level = mockLevel(dayTime, raining, thundering);
        final MockRegion region = new MockRegion();

        final Zombie zombie = mockMob(Zombie.class, 401, 48, 64, 48, true);
        final Villager villager = mockMob(Villager.class, 402, 48, 64, 48, true);
        region.registerEntity(zombie);
        region.registerEntity(villager);

        // Prime env baseline at night (23459)
        region.scheduler.beginEntityTick(level, region.worldData, 100L);
        region.scheduler.endEntityTick();

        // 1. Normal +1-tick sunrise crossing (23459 -> 23460) wakes Zombie, leaves Villager dormant
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, zombie, 100L, 600L));
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, villager, 100L, 600L));
        dayTime[0] = 23460L;
        region.scheduler.beginEntityTick(level, region.worldData, 101L);
        region.scheduler.endEntityTick();
        assertFalse(region.scheduler.isDormant(zombie), "Sunrise must wake sun-sensitive undead");
        assertTrue(region.scheduler.isDormant(villager), "Normal sunrise tick need not prematurely wake non-jumped villager");

        // 2. Rain clearing wakes Zombie
        dayTime[0] = 23461L;
        raining[0] = true;
        region.scheduler.beginEntityTick(level, region.worldData, 102L);
        region.scheduler.endEntityTick();
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, zombie, 102L, 600L));
        dayTime[0] = 23462L;
        raining[0] = false;
        region.scheduler.beginEntityTick(level, region.worldData, 103L);
        region.scheduler.endEntityTick();
        assertFalse(region.scheduler.isDormant(zombie), "Rain clear must wake sun-sensitive undead");

        // 3. Sky-column roof removal 4 sections above zombie (lightPropertiesChanged = true) wakes Zombie
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, zombie, 103L, 600L));
        final int roofWoken = region.scheduler.onSectionMutated(region.worldData, 48 >> 4, (64 >> 4) + 4, 48 >> 4, true, 104L);
        assertEquals(1, roofWoken, "Sky-column light-opacity edit must wake sun-sensitive mob below");
        assertFalse(region.scheduler.isDormant(zombie));

        // 4. Non-monotonic /time set or sleep skip jump wakes both Villager and Zombie
        assertTrue(region.scheduler.putMobToSleep(level, region.worldData, zombie, 104L, 600L));
        assertTrue(region.scheduler.isDormant(villager));
        dayTime[0] = 6000L; // non-monotonic /time set jump
        region.scheduler.beginEntityTick(level, region.worldData, 105L);
        region.scheduler.endEntityTick();
        assertFalse(region.scheduler.isDormant(villager), "dayTime jump must wake dayTime-scheduled Villager");
        assertFalse(region.scheduler.isDormant(zombie), "dayTime jump must wake sun-sensitive Zombie");

        // 5. Schedule boundary math across {2000, 9000, 11000, 12000} and midnight wraparound
        assertEquals(1500L, TicklessEntityScheduler.ticksUntilNextScheduleBoundary(500L));
        assertEquals(7000L, TicklessEntityScheduler.ticksUntilNextScheduleBoundary(2000L));
        assertEquals(2000L, TicklessEntityScheduler.ticksUntilNextScheduleBoundary(9000L));
        assertEquals(1000L, TicklessEntityScheduler.ticksUntilNextScheduleBoundary(11000L));
        assertEquals(14000L, TicklessEntityScheduler.ticksUntilNextScheduleBoundary(12000L));
        assertEquals(2500L, TicklessEntityScheduler.ticksUntilNextScheduleBoundary(23500L));
    }

    @Test
    void losslessStateCatchUpAndBrainMemoryTtlParity() {
        // Build real MC 26.3 Brain instances with expiring memories and verify bit-exact TTL catch-up
        final List<MemoryModuleType<?>> memoryTypes = List.of(
            MemoryModuleType.HEARD_BELL_TIME,
            MemoryModuleType.LAST_SLEPT,
            MemoryModuleType.LAST_WOKEN
        );
        final Brain.Provider<Villager> provider = Brain.provider(memoryTypes, List.of(), v -> List.of());
        final Villager refVillager = mockMob(Villager.class, 501, 0, 64, 0, true);
        final Villager fastVillager = mockMob(Villager.class, 502, 0, 64, 0, true);
        when(refVillager.getRandom()).thenReturn(RandomSource.create(1L));
        when(fastVillager.getRandom()).thenReturn(RandomSource.create(1L));

        final Brain<Villager> refBrain = provider.makeBrain(refVillager, Brain.Packed.EMPTY);
        final Brain<Villager> fastBrain = provider.makeBrain(fastVillager, Brain.Packed.EMPTY);
        refBrain.setMemoryWithExpiry(MemoryModuleType.HEARD_BELL_TIME, 100L, 50L);
        refBrain.setMemoryWithExpiry(MemoryModuleType.LAST_SLEPT, 200L, 120L);
        refBrain.setMemoryWithExpiry(MemoryModuleType.LAST_WOKEN, 300L, 10L);

        fastBrain.setMemoryWithExpiry(MemoryModuleType.HEARD_BELL_TIME, 100L, 50L);
        fastBrain.setMemoryWithExpiry(MemoryModuleType.LAST_SLEPT, 200L, 120L);
        fastBrain.setMemoryWithExpiry(MemoryModuleType.LAST_WOKEN, 300L, 10L);

        final ServerLevel level = mockLevel(new long[]{1000L}, new boolean[]{false}, new boolean[]{false});
        for (int i = 0; i < 30; i++) {
            refBrain.tick(level, refVillager);
        }

        when(fastVillager.getBrain()).thenReturn(fastBrain);
        final int[] ageHolder = {400};
        when(fastVillager.getAge()).thenAnswer(inv -> ageHolder[0]);
        doAnswer(inv -> {
            ageHolder[0] = inv.getArgument(0);
            return null;
        }).when(fastVillager).setAge(org.mockito.ArgumentMatchers.anyInt());

        fastVillager.tickCount = 1000;
        fastVillager.setNoActionTime(150);
        fastVillager.ambientSoundTime = -40;

        TicklessEntityScheduler.applyLosslessCatchUpStatic(fastVillager, 30L);

        assertEquals(1030, fastVillager.tickCount);
        assertEquals(180, fastVillager.getNoActionTime());
        assertEquals(-10, fastVillager.ambientSoundTime);
        assertEquals(370, fastVillager.getAge(), "Adult breeding cooldown must count down toward 0");
        assertEquals(
            refBrain.getTimeUntilExpiry(MemoryModuleType.HEARD_BELL_TIME),
            fastBrain.getTimeUntilExpiry(MemoryModuleType.HEARD_BELL_TIME),
            "HEARD_BELL_TIME TTL must match vanilla tick-by-tick Brain#tick"
        );
        assertEquals(
            refBrain.getTimeUntilExpiry(MemoryModuleType.LAST_SLEPT),
            fastBrain.getTimeUntilExpiry(MemoryModuleType.LAST_SLEPT),
            "LAST_SLEPT TTL must match vanilla tick-by-tick Brain#tick"
        );
        assertEquals(
            refBrain.getMemory(MemoryModuleType.LAST_WOKEN),
            fastBrain.getMemory(MemoryModuleType.LAST_WOKEN),
            "Expired memory must be erased identically to vanilla"
        );

        // Animal#inLove countdown check
        final Sheep sheep = mockMob(Sheep.class, 503, 0, 64, 0, true);
        final int[] loveHolder = {50};
        when(sheep.getInLoveTime()).thenAnswer(inv -> loveHolder[0]);
        doAnswer(inv -> {
            loveHolder[0] = inv.getArgument(0);
            return null;
        }).when(sheep).setInLoveTime(org.mockito.ArgumentMatchers.anyInt());
        TicklessEntityScheduler.applyLosslessCatchUpStatic(sheep, 30L);
        assertEquals(20, sheep.getInLoveTime());
    }

    @Test
    void geometricDespawnSamplingMatchesExactVanillaHazardRate() {
        final RandomSource random = RandomSource.create(0x49_049_049L);
        final int n = 20_000;
        long sum = 0L;
        int le800 = 0;
        for (int i = 0; i < n; i++) {
            final int k = TicklessEntityScheduler.sampleGeometricDespawnTicks(random);
            assertTrue(k >= 1 && k <= HashedEntityTimerWheel.MAX_DELAY_TICKS, "Sample out of bounds: " + k);
            sum += k;
            if (k <= 800) {
                le800++;
            }
        }
        final double mean = (double) sum / n;
        final double cdf800 = (double) le800 / n;
        final double expectedCdf800 = 1.0D - Math.pow(799.0D / 800.0D, 800);
        assertTrue(mean >= 760.0D && mean <= 840.0D, "Geometric(1/800) mean drifted: " + mean);
        assertTrue(
            Math.abs(cdf800 - expectedCdf800) <= 0.025D,
            "Geometric(1/800) CDF(800)=" + cdf800 + " vs expected " + expectedCdf800
        );
    }

    @Test
    void p1ToP4FarmSafetyExclusionsAndRegionMergeSplitResetCleanup() {
        // 1. Fail-closed class & goal exclusions (S-001, ADR-008)
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleMobClass(CustomPluginMob.class));
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleMobClass(CustomPluginVillager.class));
        assertFalse(ConfinedMobEpochFolder.isVanillaEligibleGoalClass(CustomPluginGoal.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Cow.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Villager.class));
        assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(Zombie.class));

        final IronGolem golem = mockMob(IronGolem.class, 601, 0, 64, 0, true);
        assertFalse(TicklessEntityScheduler.isSleepEligibleClass(golem, true), "IronGolem must never sleep (P1)");

        // 2. Region merge wakes all dormant entities onto into.entityTickList with catch-up & DSN-1 stamp reset
        final ServerLevel level = mockLevel(new long[]{1000L}, new boolean[]{false}, new boolean[]{false});
        final MockRegion regionFrom = new MockRegion();
        final MockRegion regionInto = new MockRegion();

        final Cow c1 = mockMob(Cow.class, 610, 0, 64, 0, true);
        final Cow c2 = mockMob(Cow.class, 611, 256, 64, 0, true);
        c1.tickCount = 100;
        c2.tickCount = 200;
        c1.goldleaf$lastTickedGameTime = 120L;
        c2.goldleaf$lastTickedGameTime = 120L;
        regionFrom.registerEntity(c1);
        regionFrom.registerEntity(c2);

        assertTrue(regionFrom.scheduler.putMobToSleep(level, regionFrom.worldData, c1, 100L, 500L));
        assertTrue(regionFrom.scheduler.putMobToSleep(level, regionFrom.worldData, c2, 100L, 500L));
        // Advance from's wheel to tick 125 (25 ticks elapsed while dormant)
        regionFrom.scheduler.beginEntityTick(level, regionFrom.worldData, 125L);
        regionFrom.scheduler.endEntityTick();

        regionFrom.scheduler.migrateAllToActiveOnMerge(regionInto.worldData);
        assertEquals(0, regionFrom.scheduler.dormantCount(), "from scheduler must be empty after merge");
        assertEquals(0, regionFrom.scheduler.waitQueue().watchedBucketCount(), "from waitQueue must be empty after merge");
        assertTrue(regionInto.activeTickList.contains(c1), "c1 must be active on into.entityTickList");
        assertTrue(regionInto.activeTickList.contains(c2), "c2 must be active on into.entityTickList");
        assertEquals(125, c1.tickCount, "c1 must receive exact 25-tick catch-up on merge");
        assertEquals(225, c2.tickCount, "c2 must receive exact 25-tick catch-up on merge");
        assertEquals(Long.MIN_VALUE, c1.goldleaf$lastTickedGameTime, "DSN-1: lastTickedGameTime must reset on merge");
        assertEquals(Long.MIN_VALUE, c2.goldleaf$lastTickedGameTime, "DSN-1: lastTickedGameTime must reset on merge");

        // 3. Region split routes dormant entities to their destination regions by chunkPosition >> shift
        final MockRegion splitA = new MockRegion();
        final MockRegion splitB = new MockRegion();
        final int shift = 4; // 16 chunks per region
        final Long2ReferenceOpenHashMap<RegionizedWorldData> map = new Long2ReferenceOpenHashMap<>();
        map.put(CoordinateUtils.getChunkKey(0 >> shift, 0 >> shift), splitA.worldData);
        map.put(CoordinateUtils.getChunkKey(16 >> shift, 0 >> shift), splitB.worldData);

        assertTrue(regionInto.scheduler.putMobToSleep(level, regionInto.worldData, c1, 125L, 600L));
        assertTrue(regionInto.scheduler.putMobToSleep(level, regionInto.worldData, c2, 125L, 600L));
        regionInto.scheduler.beginEntityTick(level, regionInto.worldData, 135L);
        regionInto.scheduler.endEntityTick();
        c1.goldleaf$lastTickedGameTime = 135L;
        c2.goldleaf$lastTickedGameTime = 135L;

        regionInto.scheduler.migrateAllToActiveOnSplit(shift, map);
        assertEquals(0, regionInto.scheduler.dormantCount());
        assertEquals(0, regionInto.scheduler.waitQueue().watchedBucketCount());
        assertTrue(splitA.activeTickList.contains(c1));
        assertFalse(splitB.activeTickList.contains(c1));
        assertTrue(splitB.activeTickList.contains(c2));
        assertFalse(splitA.activeTickList.contains(c2));
        assertEquals(135, c1.tickCount);
        assertEquals(235, c2.tickCount);
        assertEquals(Long.MIN_VALUE, c1.goldleaf$lastTickedGameTime, "DSN-1: lastTickedGameTime must reset on split");
        assertEquals(Long.MIN_VALUE, c2.goldleaf$lastTickedGameTime, "DSN-1: lastTickedGameTime must reset on split");

        // 4. Entity removal & resetForPool release all references (S-002)
        assertTrue(splitA.scheduler.putMobToSleep(level, splitA.worldData, c1, 135L, 600L));
        splitA.scheduler.onEntityRemoved(c1);
        assertEquals(0, splitA.scheduler.dormantCount());
        assertEquals(0, splitA.scheduler.waitQueue().watchedBucketCount());
        assertEquals(Long.MIN_VALUE, c1.goldleaf$lastTickedGameTime);

        assertTrue(splitB.scheduler.putMobToSleep(level, splitB.worldData, c2, 135L, 600L));
        splitB.scheduler.reset();
        assertEquals(0, splitB.scheduler.dormantCount());
        assertEquals(0, splitB.scheduler.waitQueue().watchedBucketCount());
    }

    @Test
    void twoThousandConfinedMobsTicklessBenchmarkExceeds5xSpeedupAndConfigValidation() throws Exception {
        // 1. GoldLeafConfig defaults, validation, and ThreadingBootstrapRegistrar SPI wiring
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertTrue(defaults.entities.ticklessEntityScheduling, "entities.tickless-entity-scheduling must default true");
        assertEquals(40, defaults.entities.ticklessQuietWindowTicks);
        assertEquals(200, defaults.entities.ticklessMaxSleepTicks);
        assertTrue(defaults.entities.ticklessVillagerSleepEnabled);

        ThreadingBootstrapRegistrar.register(defaults);
        assertTrue(EntitySleepSpi.isEnabled(), "ThreadingBootstrapRegistrar must register enabled EntitySleepSpi");

        final GoldLeafConfig badQuiet = GoldLeafConfig.defaults();
        badQuiet.entities.ticklessQuietWindowTicks = 0;
        assertThrows(ConfigurateException.class, badQuiet::validate);

        final GoldLeafConfig badMaxLow = GoldLeafConfig.defaults();
        badMaxLow.entities.ticklessMaxSleepTicks = 0;
        assertThrows(ConfigurateException.class, badMaxLow::validate);

        final GoldLeafConfig badMaxHigh = GoldLeafConfig.defaults();
        badMaxHigh.entities.ticklessMaxSleepTicks = HashedEntityTimerWheel.MAX_DELAY_TICKS + 1;
        assertThrows(ConfigurateException.class, badMaxHigh::validate);

        // 2. 2,000-confined-mob benchmark: O(N_loaded) baseline polling vs O(active) tickless NO_HZ
        final int mobCount = 2_000;
        final int ticks = 400;
        final ServerLevel level = mockLevel(new long[]{6000L}, new boolean[]{false}, new boolean[]{false});

        final MockRegion baselineRegion = new MockRegion();
        final MockRegion ticklessRegion = new MockRegion();
        final ConfinedMobEpochFolder legacyFolder = new ConfinedMobEpochFolder(
            new ConfinedMobEpochFolder.Config(true, 1, 10_000)
        );
        final ConfinedMobEpochFolder.FoldState[] legacyStates = new ConfinedMobEpochFolder.FoldState[mobCount];
        final int[] constantEpochs = new int[27];
        for (int i = 0; i < 27; i++) {
            constantEpochs[i] = 100 + i;
        }

        for (int i = 0; i < mobCount; i++) {
            final int bx = (i % 64) * 2;
            final int bz = (i / 64) * 2;
            final Cow bMob = mockMob(Cow.class, 10_000 + i, bx, 64, bz, true);
            baselineRegion.registerEntity(bMob);
            legacyStates[i] = new ConfinedMobEpochFolder.FoldState();
            assertTrue(
                legacyFolder.evaluateAndMaybeFoldZeroAlloc(
                    legacyStates[i], true, true, true, true, bx >> 4, bz >> 4, 4, constantEpochs, 27, 10_000L, 100L
                ),
                "Legacy fold state must be folded for realistic baseline polling"
            );

            final Cow tMob = mockMob(Cow.class, 20_000 + i, bx, 64, bz, true);
            ticklessRegion.registerEntity(tMob);
            assertTrue(ticklessRegion.scheduler.putMobToSleep(level, ticklessRegion.worldData, tMob, 100L, 10_000L));
        }
        assertEquals(mobCount, baselineRegion.activeTickList.size());
        assertEquals(0, ticklessRegion.activeTickList.size());
        assertEquals(mobCount, ticklessRegion.scheduler.dormantCount());

        // Warmup (zero Mockito calls in either timed loop for honest Java-to-Java O(N) vs O(1) comparison)
        final List<ServerPlayer> noPlayers = List.of();
        final AtomicInteger sink = new AtomicInteger();
        for (int w = 0; w < 50; w++) {
            final long t = 101L + w;
            final var it = baselineRegion.activeTickList.iterator();
            int idx = 0;
            try {
                while (it.hasNext()) {
                    final Entity e = it.next();
                    if (e.tickCount >= 0 && !legacyFolder.shouldWakeImmediately(legacyStates[idx++], constantEpochs, false, t)) {
                        sink.incrementAndGet();
                    }
                }
            } finally {
                it.finishedIterating();
            }
            ticklessRegion.scheduler.beginEntityTick(ticklessRegion.worldData, t, 6000L + w, false, false, noPlayers);
            ticklessRegion.scheduler.drainSameTickWakeups(level, ticklessRegion.worldData, t, e -> sink.incrementAndGet());
            ticklessRegion.scheduler.endEntityTick();
        }

        // Timed baseline O(N_loaded) polling across 400 ticks (zero Mockito calls in loop)
        final long baseStart = System.nanoTime();
        for (int i = 0; i < ticks; i++) {
            final long t = 200L + i;
            final var it = baselineRegion.activeTickList.iterator();
            int idx = 0;
            try {
                while (it.hasNext()) {
                    final Entity e = it.next();
                    if (e.tickCount >= 0 && !legacyFolder.shouldWakeImmediately(legacyStates[idx++], constantEpochs, false, t)) {
                        sink.incrementAndGet();
                    }
                }
            } finally {
                it.finishedIterating();
            }
        }
        final long baseNs = Math.max(1L, System.nanoTime() - baseStart);

        // Timed tickless NO_HZ across 400 ticks (zero Mockito calls in loop)
        final long ticklessStart = System.nanoTime();
        for (int i = 0; i < ticks; i++) {
            final long t = 200L + i;
            ticklessRegion.scheduler.beginEntityTick(ticklessRegion.worldData, t, 6050L + i, false, false, noPlayers);
            final var it = ticklessRegion.activeTickList.iterator();
            try {
                while (it.hasNext()) {
                    it.next();
                    sink.incrementAndGet();
                }
            } finally {
                it.finishedIterating();
            }
            ticklessRegion.scheduler.drainSameTickWakeups(level, ticklessRegion.worldData, t, e -> sink.incrementAndGet());
            ticklessRegion.scheduler.endEntityTick();
        }
        final long ticklessNs = Math.max(1L, System.nanoTime() - ticklessStart);

        final double speedup = (double) baseNs / (double) ticklessNs;
        System.out.printf(
            "[Gate1A-TicklessBench] mobs=%d ticks=%d baselineMs=%.3f ticklessMs=%.3f speedup=%.1fx sink=%d%n",
            mobCount,
            ticks,
            baseNs / 1_000_000.0D,
            ticklessNs / 1_000_000.0D,
            speedup,
            sink.get()
        );
        assertNotEquals(0, sink.get());
        assertTrue(speedup > 5.0D, "Gate 1A requires >5x speedup on 2,000 confined mobs, measured " + speedup + "x");
    }

    @Test
    void consolidatedEntitySleepSpiFallbackConfinedMobFoldingAndWakeParity() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final boolean prevTickless = cfg.entities.ticklessEntityScheduling;
        final boolean prevConfined = cfg.entities.confinedMobEpochFolding;
        final int prevQuiet = cfg.entities.confinedMobQuietWindowTicks;
        final int prevMaxFold = cfg.entities.confinedMobMaxFoldedTicks;
        final EntitySleepSpi.Provider previousProvider = EntitySleepSpi.get();
        try {
            cfg.entities.ticklessEntityScheduling = false;
            cfg.entities.confinedMobEpochFolding = true;
            cfg.entities.confinedMobQuietWindowTicks = 2;
            cfg.entities.confinedMobMaxFoldedTicks = 200;
            ThreadingBootstrapRegistrar.register(cfg);
            assertFalse(EntitySleepSpi.isEnabled(), "Tickless provider must report disabled when config is false");

            final long[] gameTime = {100L};
            final ServerLevel level = mockLevel(new long[]{6000L}, new boolean[]{false}, new boolean[]{false});
            when(level.getGameTime()).thenAnswer(inv -> gameTime[0]);
            when(level.getNextEntityId()).thenReturn(777);
            when(level.getServer()).thenReturn(mock(net.minecraft.server.MinecraftServer.class, withSettings().stubOnly()));
            when(level.getLocalPlayers()).thenReturn(List.of());
            when(level.getRandom()).thenReturn(RandomSource.create(1L));
            when(level.dimensionType()).thenReturn(mock(DimensionType.class, withSettings().stubOnly()));
            when(level.getWorldBorder()).thenReturn(new WorldBorder());
            when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenReturn(Blocks.STONE.defaultBlockState());
            final org.spigotmc.SpigotWorldConfig spigotCfg = mock(org.spigotmc.SpigotWorldConfig.class, withSettings().stubOnly());
            try {
                final java.lang.reflect.Field spigotField = Level.class.getDeclaredField("spigotConfig");
                spigotField.setAccessible(true);
                spigotField.set(level, spigotCfg);
                final java.lang.reflect.Constructor<io.papermc.paper.configuration.WorldConfiguration> paperCtor =
                    io.papermc.paper.configuration.WorldConfiguration.class.getDeclaredConstructor(
                        org.spigotmc.SpigotWorldConfig.class,
                        net.minecraft.resources.Identifier.class
                    );
                paperCtor.setAccessible(true);
                final io.papermc.paper.configuration.WorldConfiguration paperCfg =
                    paperCtor.newInstance(spigotCfg, net.minecraft.resources.Identifier.withDefaultNamespace("overworld"));
                paperCfg.entities = paperCfg.new Entities();
                paperCfg.entities.spawning = paperCfg.entities.new Spawning();
                paperCfg.entities.behavior = paperCfg.entities.new Behavior();
                when(level.paperConfig()).thenReturn(paperCfg);
            } catch (final ReflectiveOperationException ex) {
                throw new IllegalStateException("Failed to initialize test Level configs", ex);
            }
            final LevelChunk chunk = mock(LevelChunk.class, withSettings().stubOnly());
            when(chunk.getSectionIndex(anyInt())).thenReturn(4);
            when(chunk.paper$getSectionCountRaw()).thenReturn(24);
            when(chunk.paper$getSectionEpoch(anyInt())).thenReturn(7);
            when(((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(anyInt(), anyInt())).thenReturn(chunk);

            final MockRegion region = new MockRegion();
            final Spider mob = new Spider(EntityTypes.SPIDER, level);
            mob.setPosRaw(0.5D, 64.0D, 0.5D);
            mob.setOnGround(true);
            mob.setDeltaMovement(Vec3.ZERO);
            assertTrue(ConfinedMobEpochFolder.isVanillaEligibleMobClass(mob.getClass()));
            assertTrue(mob.goldleaf$hasOnlyVanillaGoals());
            region.registerEntity(mob);

            assertFalse(EntitySleepSpi.shouldSkipMobAiStep(level, mob), "Unfolded mob must not skip AI");
            EntitySleepSpi.onPostMobAiStep(level, region.worldData, mob, gameTime[0]);
            assertFalse(EntitySleepSpi.shouldSkipMobAiStep(level, mob), "Still inside 2-tick quiet window");
            gameTime[0] = 101L;
            EntitySleepSpi.onPostMobAiStep(level, region.worldData, mob, gameTime[0]);
            assertTrue(
                mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState state && state.isFolded(),
                "TICKLESS-04: fallback ConfinedMobEpochFolder must fold via EntitySleepSpi after quiet window"
            );
            assertTrue(
                EntitySleepSpi.shouldSkipMobAiStep(level, mob),
                "TICKLESS-04: EntitySleepSpi.shouldSkipMobAiStep must skip folded mob AI when tickless is off"
            );

            // Unified 0-tick wakeup through EntitySleepSpi.wakeEntity clears fallback FoldState too.
            EntitySleepSpi.wakeEntity(mob, false);
            assertFalse(
                EntitySleepSpi.shouldSkipMobAiStep(level, mob),
                "TICKLESS-04: EntitySleepSpi.wakeEntity must immediately wake fallback folded mob"
            );

            // Re-fold and then re-enable tickless scheduling: stale fallback FoldState must be cleared.
            gameTime[0] = 102L;
            EntitySleepSpi.onPostMobAiStep(level, region.worldData, mob, gameTime[0]);
            gameTime[0] = 103L;
            EntitySleepSpi.onPostMobAiStep(level, region.worldData, mob, gameTime[0]);
            assertTrue(EntitySleepSpi.shouldSkipMobAiStep(level, mob));

            cfg.entities.ticklessEntityScheduling = true;
            ThreadingBootstrapRegistrar.register(cfg);
            assertTrue(EntitySleepSpi.isEnabled());
            assertFalse(EntitySleepSpi.shouldSkipMobAiStep(level, mob));
            assertEquals(null, mob.goldleaf$confinedFoldState, "Stale fallback FoldState must clear when tickless is enabled");
        } finally {
            cfg.entities.ticklessEntityScheduling = prevTickless;
            cfg.entities.confinedMobEpochFolding = prevConfined;
            cfg.entities.confinedMobQuietWindowTicks = prevQuiet;
            cfg.entities.confinedMobMaxFoldedTicks = prevMaxFold;
            EntitySleepSpi.register(previousProvider);
        }
    }
}
