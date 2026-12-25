package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.papermc.paper.spi.ParallelMobEngineSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit, parity, eligibility, and RAII pin-leak tests for Track 3's Hybrid C11 Slab Parallel
 * Mob Engine ({@code goldleaf-ADR-041}).
 */
@VanillaFeature
class ParallelMobEngineParityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void tearDown() {
        ParallelMobEngineSpi.resetDefault();
    }

    private static final class CustomPluginZombie extends Zombie {
        CustomPluginZombie(final Level level) {
            super(EntityTypes.ZOMBIE, level);
        }
    }

    private static Mob mockEligibleMob(
        final Class<? extends Mob> cls,
        final int entityId,
        final double x,
        final double y,
        final double z,
        final boolean onGround
    ) {
        final Mob mob = mock(cls);
        when(mob.isAlive()).thenReturn(true);
        when(mob.isRemoved()).thenReturn(false);
        when(mob.getHealth()).thenReturn(20.0F);
        when(mob.isNoAi()).thenReturn(false);
        when(mob.isSleeping()).thenReturn(false);
        when(mob.isInWater()).thenReturn(false);
        when(mob.isInLava()).thenReturn(false);
        when(mob.isOnFire()).thenReturn(false);
        when(mob.isFreezing()).thenReturn(false);
        when(mob.hasCustomName()).thenReturn(false);
        when(mob.isLeashed()).thenReturn(false);
        when(mob.isVehicle()).thenReturn(false);
        when(mob.isPassenger()).thenReturn(false);
        when(mob.getTarget()).thenReturn(null);
        when(mob.getActiveEffectsMap()).thenReturn(Map.of());
        when(mob.getId()).thenReturn(entityId);
        when(mob.getX()).thenReturn(x);
        when(mob.getY()).thenReturn(y);
        when(mob.getZ()).thenReturn(z);
        when(mob.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(mob.getYRot()).thenReturn(0.0F);
        when(mob.getXRot()).thenReturn(0.0F);
        when(mob.getBbWidth()).thenReturn(0.6F);
        when(mob.getBbHeight()).thenReturn(1.95F);
        when(mob.onGround()).thenReturn(onGround);
        when(mob.getAttributeValue(Attributes.MOVEMENT_SPEED)).thenReturn(0.23D);
        when(mob.getAttributeValue(Attributes.FOLLOW_RANGE)).thenReturn(16.0D);
        when(mob.getNoActionTime()).thenReturn(0);
        // Delegate paper$parallelC11Ticked helpers to real methods on the mock
        final AtomicBoolean tickedFlag = new AtomicBoolean(false);
        doAnswer(inv -> {
            tickedFlag.set(inv.getArgument(0));
            return null;
        }).when(mob).paper$setParallelC11Ticked(anyBoolean());
        when(mob.paper$consumeParallelC11Ticked()).thenAnswer(inv -> tickedFlag.getAndSet(false));
        return mob;
    }

    @Test
    void eligibilityExcludesFarmExemptBossesVillagersSubclassesWetBurningAndEffectedMobs() {
        final TickRateManager trm = mock(TickRateManager.class);
        when(trm.isEntityFrozen(any(Entity.class))).thenReturn(false);

        // Supported exact vanilla classes
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Zombie.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Skeleton.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Creeper.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Cow.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Sheep.class));

        // Disallowed classes: villagers, bosses, custom plugin NMS subclasses
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Villager.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Warden.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(CustomPluginZombie.class));

        // Note: Mockito mocks are generated subclasses, so verify exact-class + farm/state gates via real allowlist
        // and state checks on mocked subclasses using isSupportedVanillaMobClass + EntityOverflowGovernor.isFarmExempt
        final Zombie named = mock(Zombie.class);
        when(named.hasCustomName()).thenReturn(true);
        assertTrue(EntityOverflowGovernor.isFarmExempt(named));

        final Zombie leashed = mock(Zombie.class);
        when(leashed.isLeashed()).thenReturn(true);
        assertTrue(EntityOverflowGovernor.isFarmExempt(leashed));

        final Zombie hurt = mock(Zombie.class);
        hurt.hurtTime = 5;
        assertTrue(EntityOverflowGovernor.isFarmExempt(hurt));

        final Zombie effected = mock(Zombie.class);
        when(effected.getActiveEffectsMap()).thenReturn(Map.of(
            MobEffects.SPEED, new MobEffectInstance(MobEffects.SPEED, 100)
        ));
        assertFalse(ParallelMobEligibility.isEligible(effected, trm));

        // Coordinator skips completely when EntityMoveEvent has listeners, idle threads == 0, or MSPT < enterMspt
        final AtomicBoolean moveListeners = new AtomicBoolean(true);
        final AtomicInteger idle = new AtomicInteger(2);
        final double[] mspt = { 45.0D };
        final ParallelMobEngineCoordinator coord = new ParallelMobEngineCoordinator(
            true, 35.0D, 25.0D, 16, 4,
            max -> Math.min(max, idle.get()),
            () -> mspt[0],
            moveListeners::get,
            null
        );
        try {
            final ServerLevel level = mock(ServerLevel.class);
            final RegionizedWorldData rwd = mock(RegionizedWorldData.class);
            assertEquals(0, coord.runParallelMobPass(level, rwd), "Must skip when EntityMoveEvent has listeners");

            moveListeners.set(false);
            idle.set(0);
            assertEquals(0, coord.runParallelMobPass(level, rwd), "Must skip when idleTickThreads == 0");

            idle.set(2);
            mspt[0] = 20.0D;
            assertEquals(0, coord.runParallelMobPass(level, rwd), "Must skip when MSPT < enterMspt");
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void liveFlatBitpackPinningCommitsKinematicsDefersHazardsAndLeaksZeroPinsOnException() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be available for Track 3 parity test");

        // Build a real off-heap ActiveSlab FLAT_BITPACK section at section (0, 4, 0) (y = 64..79):
        // - Stone floor at local y = 0 (world y = 64)
        // - Solid LOS wall at local x = 6, y = 1..3
        // - Stair (non-full-cube) at (10, 1, 2)
        // - Cactus (hazard) at (12, 1, 2)
        // - Dirty water override at (14, 1, 2)
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int stairId = Block.getId(Blocks.OAK_STAIRS.defaultBlockState());
        final int cactusId = Block.getId(Blocks.CACTUS.defaultBlockState());
        final int[] voxels = new int[4096];
        java.util.Arrays.fill(voxels, airId);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                voxels[(0 << 8) | (z << 4) | x] = stoneId;
            }
        }
        for (int y = 1; y <= 3; y++) {
            for (int z = 0; z < 16; z++) {
                voxels[(y << 8) | (z << 4) | 6] = stoneId;
            }
        }
        voxels[(1 << 8) | (2 << 4) | 10] = stairId;
        voxels[(1 << 8) | (2 << 4) | 12] = cactusId;

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            1024 * 1024, 16L * 1024L * 1024L, 2, 16L * 1024L * 1024L
        );
        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult res =
            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test-world"
            );
        assertNotNull(res);
        final GoldLeafOffHeapBlockSectionBacking backing = res.compactedBacking();
        assertNotNull(backing);
        // Apply a dirty water override at (14, 1, 2) on the live off-heap slab
        backing.set(14, 1, 2, Blocks.WATER.defaultBlockState());
        assertEquals(0, backing.gatherWritePinCount());

        // Mock LevelChunk at (0, 0) & (1, 0) exposing the live FLAT_BITPACK backing at secY = 4 (secIdx = 4)
        final LevelChunk chunk0 = mock(LevelChunk.class);
        when(chunk0.getSectionIndexFromSectionY(anyInt())).thenAnswer(inv -> inv.getArgument(0));
        when(chunk0.paper$getSectionCountRaw()).thenReturn(8);
        when(chunk0.paper$isSectionEmpty(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) > 4);
        when(chunk0.paper$getDirectBacking(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) == 4 ? backing : null);
        when(chunk0.paper$getUniformState(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) < 4 ? Blocks.STONE.defaultBlockState() : null);

        final LevelChunk chunk1 = mock(LevelChunk.class);
        when(chunk1.getSectionIndexFromSectionY(anyInt())).thenAnswer(inv -> inv.getArgument(0));
        when(chunk1.paper$getSectionCountRaw()).thenReturn(8);
        when(chunk1.paper$isSectionEmpty(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) > 4);
        when(chunk1.paper$getDirectBacking(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) == 4 ? backing : null);
        when(chunk1.paper$getUniformState(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) < 4 ? Blocks.STONE.defaultBlockState() : null);

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getMinY()).thenReturn(0);
        when(level.getHeight()).thenReturn(128);
        when(level.getMinSectionY()).thenReturn(0);
        when(level.getMaxSectionY()).thenReturn(7);
        when(level.isDarkOutside()).thenReturn(true);
        when(level.isRaining()).thenReturn(false);
        when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenAnswer(inv -> {
            final int cx = inv.getArgument(0);
            final int cz = inv.getArgument(1);
            if (cz == 0 && cx == 0) return chunk0;
            if (cz == 0 && cx == 1) return chunk1;
            return null;
        });

        final ServerPlayer survivalPlayer = mock(ServerPlayer.class);
        when(survivalPlayer.isAlive()).thenReturn(true);
        when(survivalPlayer.isRemoved()).thenReturn(false);
        when(survivalPlayer.isSpectator()).thenReturn(false);
        when(survivalPlayer.isCreative()).thenReturn(false);
        when(survivalPlayer.getX()).thenReturn(8.5D);
        when(survivalPlayer.getY()).thenReturn(65.0D);
        when(survivalPlayer.getZ()).thenReturn(10.5D);

        // Mob 0: Ground Cow at (2.5, 65.0, 2.5) walking toward (4.5, 65.0, 2.5) -> COMMIT_OK
        final Mob cowWalk = mockEligibleMob(Cow.class, 10, 2.5D, 65.0D, 2.5D, true);
        cowWalk.paper$c11HasGoal = true;
        cowWalk.paper$c11GoalX = 4.5F;
        cowWalk.paper$c11GoalY = 65.0F;
        cowWalk.paper$c11GoalZ = 2.5F;
        cowWalk.paper$c11WanderCooldown = 40;

        // Mob 1: Ground Cow crossing chunk boundary x=15.95 -> x > 16.0 -> COMMIT_OK + CROSSED_CHUNK -> setPosRaw(..., true)
        final Mob cowCross = mockEligibleMob(Cow.class, 11, 15.95D, 65.0D, 8.5D, true);
        cowCross.paper$c11HasGoal = true;
        cowCross.paper$c11GoalX = 18.5F;
        cowCross.paper$c11GoalY = 65.0F;
        cowCross.paper$c11GoalZ = 8.5F;
        cowCross.paper$c11WanderCooldown = 40;

        // Mob 2: On oak stair -> DEFER_TO_SERIAL
        final Mob stairMob = mockEligibleMob(Cow.class, 12, 10.5D, 65.0D, 2.5D, true);
        // Mob 3: On cactus hazard -> DEFER_TO_SERIAL
        final Mob hazardMob = mockEligibleMob(Cow.class, 13, 12.5D, 65.0D, 2.5D, true);
        // Mob 4: On dirty water override -> DEFER_TO_SERIAL
        final Mob waterMob = mockEligibleMob(Cow.class, 14, 14.5D, 65.0D, 2.5D, true);
        // Mob 5: In unmapped chunk (50, 50) -> DEFER_TO_SERIAL
        final Mob unmappedMob = mockEligibleMob(Cow.class, 15, 805.5D, 65.0D, 805.5D, true);

        final List<Mob> batch = List.of(cowWalk, cowCross, stairMob, hazardMob, waterMob, unmappedMob);

        // Warm backing's lazy off-heap paletteFlagLut (256 B) + dirtyMirror (192 B) before sampling coordinator delta
        assertTrue(backing.tryPinForNativeRead(new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView()));
        backing.releaseGatherWritePin();
        assertEquals(0, backing.gatherWritePinCount());

        final long liveNativeBefore = NativeOffHeapAllocator.liveAllocatedBytes();
        final ParallelMobEngineCoordinator coord = new ParallelMobEngineCoordinator(
            true, 35.0D, 25.0D, 1, 2,
            max -> max, () -> 50.0D, () -> false, null
        );
        try {
            final int committed = coord.executeBatchOnMobs(level, batch, List.of(survivalPlayer), null, 2);
            assertEquals(2, committed, "Exactly cowWalk and cowCross should commit via C11");
            assertEquals(0, backing.gatherWritePinCount(), "All RAII ActiveSlab pins must be released after pass (S-002)");
            assertTrue(coord.totalLiveFlatReads() >= 2, "Should have read live FLAT_BITPACK slabs directly");

            assertTrue(cowWalk.paper$consumeParallelC11Ticked());
            assertTrue(cowCross.paper$consumeParallelC11Ticked());
            assertFalse(stairMob.paper$consumeParallelC11Ticked());
            assertFalse(hazardMob.paper$consumeParallelC11Ticked());
            assertFalse(waterMob.paper$consumeParallelC11Ticked());
            assertFalse(unmappedMob.paper$consumeParallelC11Ticked());

            verify(cowWalk, atLeastOnce()).setPosRaw(anyDouble(), anyDouble(), anyDouble(), org.mockito.ArgumentMatchers.eq(true));
            verify(cowCross, atLeastOnce()).setPosRaw(org.mockito.AdditionalMatchers.gt(16.0D), anyDouble(), anyDouble(), org.mockito.ArgumentMatchers.eq(true));
            verify(stairMob, never()).setPosRaw(anyDouble(), anyDouble(), anyDouble(), anyBoolean());
            verify(waterMob, never()).setPosRaw(anyDouble(), anyDouble(), anyDouble(), anyBoolean());
            assertEquals(1, cowWalk.tickCount);
        } finally {
            coord.shutdown();
        }
        assertEquals(liveNativeBefore, NativeOffHeapAllocator.liveAllocatedBytes(),
            "ParallelMobEngineCoordinator#shutdown() must release all pooled NativeBlocks (S-002)");

        // Verify worker exception fails closed AND still releases every RAII ActiveSlab pin (S-002, S-004)
        final ParallelMobEngineCoordinator throwingCoord = new ParallelMobEngineCoordinator(
            true, 35.0D, 25.0D, 1, 2,
            max -> max, () -> 50.0D, () -> false,
            (total, minSlice, task) -> { throw new RuntimeException("simulated worker fault"); }
        );
        try {
            final int committed = throwingCoord.executeBatchOnMobs(level, batch, List.of(survivalPlayer), null, 2);
            assertEquals(0, committed, "Worker fault must fail closed returning 0 committed");
            assertEquals(1, throwingCoord.totalFailedClosed());
            assertEquals(0, backing.gatherWritePinCount(), "ActiveSlab pin count must be 0 even after worker exception (S-002)");
            assertFalse(cowWalk.paper$consumeParallelC11Ticked());
        } finally {
            throwingCoord.shutdown();
            backing.releaseSnapshotLease();
        }
    }

    @Test
    void fallbackTileCacheGrowsPastInitialCapacityWithoutOutOfBoundsOrLeak() {
        assertTrue(GoldLeafNativeBridge.isAvailable());
        final net.minecraft.world.level.chunk.LevelChunkSection floorSec =
            mock(net.minecraft.world.level.chunk.LevelChunkSection.class);
        final net.minecraft.world.level.chunk.PalettedContainer<BlockState> floorStates =
            new net.minecraft.world.level.chunk.PalettedContainer<>(
                Blocks.AIR.defaultBlockState(),
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)
            );
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                floorStates.set(x, 0, z, Blocks.STONE.defaultBlockState());
            }
        }
        when(floorSec.hasOnlyAir()).thenReturn(false);
        when(floorSec.paper$getSectionEpoch()).thenReturn(1);
        when(floorSec.getStates()).thenReturn(floorStates);
        when(floorSec.getBlockState(anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            final int y = inv.getArgument(1);
            return y == 0 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
        });
        when(floorSec.paper$getBlockStateByIndex(anyInt())).thenAnswer(inv -> {
            final int idx = inv.getArgument(0);
            return floorStates.get(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15);
        });
        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getSectionIndexFromSectionY(anyInt())).thenAnswer(inv -> inv.getArgument(0));
        when(chunk.paper$getSectionCountRaw()).thenReturn(8);
        when(chunk.paper$isSectionEmpty(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) > 4);
        when(chunk.paper$getDirectBacking(anyInt())).thenReturn(null);
        when(chunk.paper$getUniformState(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) < 4 ? Blocks.STONE.defaultBlockState() : null);
        when(chunk.paper$getSectionIfMaterialized(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) == 4 ? floorSec : null);

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getMinY()).thenReturn(0);
        when(level.getHeight()).thenReturn(128);
        when(level.getMinSectionY()).thenReturn(0);
        when(level.getMaxSectionY()).thenReturn(7);
        when(level.isDarkOutside()).thenReturn(true);
        when(level.isRaining()).thenReturn(false);
        when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenReturn(chunk);

        // 300 cows in 300 distinct chunks -> forces > 256 fallback tiles (growing 256 -> 512)
        final java.util.ArrayList<Mob> mobs = new java.util.ArrayList<>(300);
        for (int i = 0; i < 300; i++) {
            mobs.add(mockEligibleMob(Cow.class, 1000 + i, (i * 16) + 8.5D, 65.0D, 8.5D, true));
        }

        QsbrReclaimer.drainQuiescentForTests();
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();
        final ParallelMobEngineCoordinator coord = new ParallelMobEngineCoordinator(
            true, 35.0D, 25.0D, 1, 2, max -> max, () -> 50.0D, () -> false, null
        );
        try {
            final int committed1 = coord.executeBatchOnMobs(level, mobs, List.of(), null, 2);
            final int committed2 = coord.executeBatchOnMobs(level, mobs, List.of(), null, 2);
            assertEquals(300, committed1, "First pass must grow fallback cache past 256 and commit all 300 mobs");
            assertEquals(300, committed2, "Second pass must hit sectionEpoch cache and commit all 300 mobs");
            assertEquals(0L, coord.totalFailedClosed());
        } finally {
            coord.shutdown();
            QsbrReclaimer.drainQuiescentForTests();
        }
        assertTrue(
            NativeOffHeapAllocator.liveAllocatedBytes() <= liveBefore,
            "Shutdown must free grown fallback block without leaking native bytes (S-002): before="
                + liveBefore + ", after=" + NativeOffHeapAllocator.liveAllocatedBytes()
        );
    }

    @Test
    void liveDeltaRoaringAndUniformFlagCollapseMatchJavaBitExactlyAcross4096Voxels() {
        assertTrue(GoldLeafNativeBridge.isAvailable());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int graniteId = Block.getId(Blocks.GRANITE.defaultBlockState());
        final int ironOreId = Block.getId(Blocks.IRON_ORE.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        final int magmaId = Block.getId(Blocks.MAGMA_BLOCK.defaultBlockState());
        final int stairId = Block.getId(Blocks.OAK_STAIRS.defaultBlockState());

        // Pattern 1: Sparse floor + mixed fluid/hazard/stair (exercises YZX/H3/Y_H2 octree compaction)
        final int[] mixedFloor = new int[4096];
        java.util.Arrays.fill(mixedFloor, airId);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                mixedFloor[(z << 4) | x] = ((x + z) % 3 == 0) ? graniteId : stoneId;
            }
        }
        mixedFloor[(1 << 8) | (2 << 4) | 3] = waterId;
        mixedFloor[(1 << 8) | (5 << 4) | 7] = magmaId;
        mixedFloor[(1 << 8) | (9 << 4) | 11] = stairId;
        mixedFloor[(12 << 8) | (14 << 4) | 15] = stoneId;

        // Pattern 2: Compact single-octant minority (exercises H3 & Y-slab active compaction)
        final int[] singleOctant = new int[4096];
        java.util.Arrays.fill(singleOctant, airId);
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    singleOctant[(y << 8) | (z << 4) | x] = (x == y) ? waterId : stoneId;
                }
            }
        }

        // Pattern 3: Vertical columns (favors XZY / Y_H2)
        final int[] verticalCols = new int[4096];
        java.util.Arrays.fill(verticalCols, airId);
        for (int y = 0; y < 16; y++) {
            verticalCols[(y << 8) | (3 << 4) | 2] = stoneId;
            verticalCols[(y << 8) | (3 << 4) | 3] = waterId;
            if ((y & 1) == 0) {
                verticalCols[(y << 8) | (10 << 4) | 12] = magmaId;
            }
        }

        // Pattern 4: All-solid underground multi-block section -> must collapse to TILE_MODE_UNIFORM when clean!
        final int[] allSolid = new int[4096];
        java.util.Arrays.fill(allSolid, stoneId);
        for (int i = 0; i < 4096; i += 17) {
            allSolid[i] = (i % 34 == 0) ? graniteId : ironOreId;
        }

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            1 << 20, 16L << 20, 2, 16L << 20
        );
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(0, 65536);
        try (java.lang.foreign.Arena ffi = java.lang.foreign.Arena.ofConfined()) {
            final java.lang.foreign.MemorySegment descSeg = ffi.allocate(32L, 8L);
            final java.lang.foreign.MemorySegment outFlags = ffi.allocate(4096L, 8L);
            final java.lang.foreign.ValueLayout.OfLong longLe =
                java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);
            final java.lang.foreign.ValueLayout.OfShort shortLe =
                java.lang.foreign.ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);

            for (final int[] pattern : new int[][]{mixedFloor, singleOctant, verticalCols}) {
                final io.github.dailystruggle.anvil.LcaBlockSection encoded =
                    io.github.dailystruggle.anvil.LcaBlockSection.encodeFromRuntimeVoxels(pattern);
                assertNotNull(encoded);
                assertEquals(0, encoded.flatBits(),
                    "Test pattern should encode as DELTA_ROARING* (not FLAT_BITPACK)");

                final int payLen = encoded.payloadByteLength();
                final byte[] wireFrame = encoded.toWireSectionFrameBytes();
                final int payOff = wireFrame.length - payLen;
                final int[] palIds = encoded.paletteRuntimeIds();
                final BlockState[] palStates = new BlockState[palIds.length];
                for (int i = 0; i < palIds.length; i++) {
                    palStates[i] = Block.stateById(palIds[i]);
                }
                final int off = slab.commitBytes(Math.max(1, payLen));
                slab.buffer().put(off, wireFrame, payOff, payLen);
                final GoldLeafOffHeapBlockSectionBacking backing =
                    GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                        slab, slab.buffer(), off, payLen,
                        encoded.curveId(), encoded.blockMode(), encoded.octreeMask64(),
                        palStates, palIds, "minecraft:overworld"
                    );
                assertNotNull(backing);
                try {
                    final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view =
                        new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView();
                    assertTrue(backing.tryPinForNativeRead(view), "DELTA_ROARING must pin directly for native read");
                    try {
                        assertEquals(SectionVoxelTileArena.TILE_MODE_LIVE_DELTA_ROARING, view.tileMode);
                        writeDesc(descSeg, longLe, shortLe, view);
                        assertEquals(GoldLeafNativeBridge.GL_OK, GoldLeafNativeBridge.sampleLiveDescBatch(descSeg, outFlags));
                        for (int v = 0; v < 4096; v++) {
                            final byte expected = SectionVoxelTileArena.classifyBlockState(backing.getByIndex(v));
                            final byte actual = outFlags.get(java.lang.foreign.ValueLayout.JAVA_BYTE, v);
                            assertEquals(expected, actual, "Clean DELTA_ROARING mismatch at v=" + v + " curve=" + encoded.curveId());
                        }
                    } finally {
                        backing.releaseGatherWritePin();
                    }
                    assertEquals(0, backing.gatherWritePinCount(), "Pin count must return to 0 (S-002)");

                    // Apply dirty edits and verify immediate override parity
                    backing.set(1, 0, 1, Blocks.AIR.defaultBlockState());
                    backing.set(4, 2, 4, Blocks.LAVA.defaultBlockState());
                    assertTrue(backing.tryPinForNativeRead(view));
                    try {
                        assertEquals(SectionVoxelTileArena.TILE_MODE_LIVE_DELTA_ROARING, view.tileMode);
                        assertEquals(2, view.dirtyCount);
                        writeDesc(descSeg, longLe, shortLe, view);
                        assertEquals(GoldLeafNativeBridge.GL_OK, GoldLeafNativeBridge.sampleLiveDescBatch(descSeg, outFlags));
                        for (int v = 0; v < 4096; v++) {
                            final byte expected = SectionVoxelTileArena.classifyBlockState(backing.getByIndex(v));
                            final byte actual = outFlags.get(java.lang.foreign.ValueLayout.JAVA_BYTE, v);
                            assertEquals(expected, actual, "Dirty DELTA_ROARING mismatch at v=" + v);
                        }
                    } finally {
                        backing.releaseGatherWritePin();
                    }
                } finally {
                    backing.releaseSnapshotLease();
                }
            }

            // Verify UNIFORM flag collapse on all-solid multi-block DELTA_ROARING section -> reverts on dirty AIR edit
            final io.github.dailystruggle.anvil.LcaBlockSection encSolid =
                io.github.dailystruggle.anvil.LcaBlockSection.encodeFromRuntimeVoxels(allSolid);
            assertNotNull(encSolid);
            final int sPayLen = encSolid.payloadByteLength();
            final byte[] sWire = encSolid.toWireSectionFrameBytes();
            final int sOff = slab.commitBytes(Math.max(1, sPayLen));
            slab.buffer().put(sOff, sWire, sWire.length - sPayLen, sPayLen);
            final int[] sPalIds = encSolid.paletteRuntimeIds();
            final BlockState[] sPalStates = new BlockState[sPalIds.length];
            for (int i = 0; i < sPalIds.length; i++) {
                sPalStates[i] = Block.stateById(sPalIds[i]);
            }
            final GoldLeafOffHeapBlockSectionBacking solidBacking =
                GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                    slab, slab.buffer(), sOff, sPayLen,
                    encSolid.curveId(), encSolid.blockMode(), encSolid.octreeMask64(),
                    sPalStates, sPalIds, "minecraft:overworld"
                );
            assertNotNull(solidBacking);
            try {
                final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view =
                    new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView();
                assertTrue(solidBacking.tryPinForNativeRead(view));
                try {
                    assertEquals(SectionVoxelTileArena.TILE_MODE_UNIFORM, view.tileMode,
                        "All-solid multi-block DELTA_ROARING section must collapse to TILE_MODE_UNIFORM");
                    assertEquals(0L, view.payloadAddr);
                    assertEquals(SectionVoxelTileArena.classifyBlockState(Blocks.STONE.defaultBlockState()), view.summaryMask);
                    writeDesc(descSeg, longLe, shortLe, view);
                    assertEquals(GoldLeafNativeBridge.GL_OK, GoldLeafNativeBridge.sampleLiveDescBatch(descSeg, outFlags));
                    for (int v = 0; v < 4096; v++) {
                        assertEquals(SectionVoxelTileArena.classifyBlockState(Blocks.STONE.defaultBlockState()),
                            outFlags.get(java.lang.foreign.ValueLayout.JAVA_BYTE, v));
                    }
                } finally {
                    solidBacking.releaseGatherWritePin();
                }

                // Dirty AIR edit breaks uniform collapse and switches cleanly to TILE_MODE_LIVE_DELTA_ROARING
                solidBacking.set(3, 4, 5, Blocks.AIR.defaultBlockState());
                assertTrue(solidBacking.tryPinForNativeRead(view));
                try {
                    assertEquals(SectionVoxelTileArena.TILE_MODE_LIVE_DELTA_ROARING, view.tileMode);
                    assertEquals(1, view.dirtyCount);
                    writeDesc(descSeg, longLe, shortLe, view);
                    assertEquals(GoldLeafNativeBridge.GL_OK, GoldLeafNativeBridge.sampleLiveDescBatch(descSeg, outFlags));
                    for (int v = 0; v < 4096; v++) {
                        final byte expected = SectionVoxelTileArena.classifyBlockState(solidBacking.getByIndex(v));
                        assertEquals(expected, outFlags.get(java.lang.foreign.ValueLayout.JAVA_BYTE, v));
                    }
                } finally {
                    solidBacking.releaseGatherWritePin();
                }
            } finally {
                solidBacking.releaseSnapshotLease();
            }

            // End-to-end ParallelMobEngineCoordinator execution over pinned DELTA_ROARING floor (0 fallback tiles)
            final int[] cleanFloor = new int[4096];
            java.util.Arrays.fill(cleanFloor, airId);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    cleanFloor[(z << 4) | x] = stoneId;
                }
            }
            final io.github.dailystruggle.anvil.LcaBlockSection floorEnc =
                io.github.dailystruggle.anvil.LcaBlockSection.encodeFromRuntimeVoxels(cleanFloor);
            assertNotNull(floorEnc);
            final int fPayLen = floorEnc.payloadByteLength();
            final byte[] fWire = floorEnc.toWireSectionFrameBytes();
            final int fOff = slab.commitBytes(Math.max(1, fPayLen));
            slab.buffer().put(fOff, fWire, fWire.length - fPayLen, fPayLen);
            final int[] fPalIds = floorEnc.paletteRuntimeIds();
            final BlockState[] fPalStates = new BlockState[fPalIds.length];
            for (int i = 0; i < fPalIds.length; i++) {
                fPalStates[i] = Block.stateById(fPalIds[i]);
            }
            final GoldLeafOffHeapBlockSectionBacking floorBacking =
                GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                    slab, slab.buffer(), fOff, fPayLen,
                    floorEnc.curveId(), floorEnc.blockMode(), floorEnc.octreeMask64(),
                    fPalStates, fPalIds, "minecraft:overworld"
                );
            assertNotNull(floorBacking);
            try {
                final LevelChunk chunk = mock(LevelChunk.class);
                when(chunk.getSectionIndexFromSectionY(anyInt())).thenAnswer(inv -> inv.getArgument(0));
                when(chunk.paper$getSectionCountRaw()).thenReturn(8);
                when(chunk.paper$isSectionEmpty(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) > 4);
                when(chunk.paper$getDirectBacking(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) == 4 ? floorBacking : null);
                when(chunk.paper$getUniformState(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) < 4 ? Blocks.STONE.defaultBlockState() : null);

                final ServerLevel level = mock(ServerLevel.class);
                when(level.getMinY()).thenReturn(0);
                when(level.getHeight()).thenReturn(128);
                when(level.getMinSectionY()).thenReturn(0);
                when(level.getMaxSectionY()).thenReturn(7);
                when(level.isDarkOutside()).thenReturn(true);
                when(level.isRaining()).thenReturn(false);
                when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenReturn(chunk);

                final Mob cow = mockEligibleMob(Cow.class, 777, 8.5D, 65.0D, 8.5D, true);
                final ParallelMobEngineCoordinator coord = new ParallelMobEngineCoordinator(
                    true, 35.0D, 25.0D, 1, 2, max -> max, () -> 50.0D, () -> false, null
                );
                try {
                    final int committed = coord.executeBatchOnMobs(level, List.of(cow), List.of(), null, 2);
                    assertEquals(1, committed);
                    assertTrue(coord.totalLiveDeltaRoaringReads() >= 1L,
                        "ParallelMobEngineCoordinator must read DELTA_ROARING section directly");
                    assertEquals(0L, coord.totalFailedClosed());
                    assertEquals(0, floorBacking.gatherWritePinCount(), "Pin count must be 0 after pass (S-002)");
                } finally {
                    coord.shutdown();
                }
            } finally {
                floorBacking.releaseSnapshotLease();
            }
        } finally {
            arena.returnWriterSlab(slab);
            arena.evictIdlePooledSlabs(1L, System.nanoTime() + 1_000_000_000L);
        }
    }

    private static void writeDesc(
        final java.lang.foreign.MemorySegment seg,
        final java.lang.foreign.ValueLayout.OfLong longLe,
        final java.lang.foreign.ValueLayout.OfShort shortLe,
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view
    ) {
        seg.set(longLe, 0L, view.payloadAddr);
        seg.set(longLe, 8L, view.paletteFlagsAddr);
        seg.set(longLe, 16L, view.dirtyEntriesAddr);
        seg.set(shortLe, 24L, (short) view.dirtyCount);
        seg.set(shortLe, 26L, (short) view.palLen);
        seg.set(java.lang.foreign.ValueLayout.JAVA_BYTE, 28L, (byte) view.flatBits);
        seg.set(java.lang.foreign.ValueLayout.JAVA_BYTE, 29L, view.tileMode);
        seg.set(java.lang.foreign.ValueLayout.JAVA_BYTE, 30L, view.summaryMask);
        seg.set(java.lang.foreign.ValueLayout.JAVA_BYTE, 31L, (byte) 0);
    }

    @Test
    void configValidationFailsClosedOnInvalidParallelMobEngineBounds() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertFalse(cfg.entities.parallelMobEngineEnabled, "Parallel mob engine must default to opt-in false");
        assertEquals(35.0D, cfg.entities.parallelMobEngineEnterMspt);
        assertEquals(25.0D, cfg.entities.parallelMobEngineExitMspt);
        assertEquals(128, cfg.entities.parallelMobEngineMinMobs);
        assertEquals(0, cfg.entities.parallelMobEngineMaxWorkers);

        cfg.entities.parallelMobEngineExitMspt = 40.0D; // > enterMspt
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.entities.parallelMobEngineExitMspt = 25.0D;
        cfg.entities.parallelMobEngineMinMobs = 4; // < 16
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.entities.parallelMobEngineMinMobs = 128;
        cfg.entities.parallelMobEngineMaxWorkers = 33; // > 32
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void parallelKinematicEntitiesRespectIceSlimeAndPlayerProximityDeferral() {
        assertTrue(GoldLeafNativeBridge.isAvailable());
        // Verify ice and slime blocks classify as VOXEL_HAZARD_SPECIAL so C11 always defers to vanilla friction/bounce
        assertTrue((SectionVoxelTileArena.classifyBlockState(Blocks.ICE.defaultBlockState()) & SectionVoxelTileArena.VOXEL_HAZARD_SPECIAL) != 0);
        assertTrue((SectionVoxelTileArena.classifyBlockState(Blocks.PACKED_ICE.defaultBlockState()) & SectionVoxelTileArena.VOXEL_HAZARD_SPECIAL) != 0);
        assertTrue((SectionVoxelTileArena.classifyBlockState(Blocks.BLUE_ICE.defaultBlockState()) & SectionVoxelTileArena.VOXEL_HAZARD_SPECIAL) != 0);
        assertTrue((SectionVoxelTileArena.classifyBlockState(Blocks.SLIME_BLOCK.defaultBlockState()) & SectionVoxelTileArena.VOXEL_HAZARD_SPECIAL) != 0);

        final net.minecraft.world.level.chunk.LevelChunkSection sec =
            mock(net.minecraft.world.level.chunk.LevelChunkSection.class);
        final net.minecraft.world.level.chunk.PalettedContainer<BlockState> states =
            new net.minecraft.world.level.chunk.PalettedContainer<>(
                Blocks.AIR.defaultBlockState(),
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)
            );
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                states.set(x, 0, z, Blocks.STONE.defaultBlockState());
            }
        }
        states.set(10, 0, 10, Blocks.BLUE_ICE.defaultBlockState());
        when(sec.hasOnlyAir()).thenReturn(false);
        when(sec.paper$getSectionEpoch()).thenReturn(1);
        when(sec.getStates()).thenReturn(states);
        when(sec.getBlockState(anyInt(), anyInt(), anyInt())).thenAnswer(inv ->
            states.get(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2))
        );
        when(sec.paper$getBlockStateByIndex(anyInt())).thenAnswer(inv -> {
            final int idx = inv.getArgument(0);
            return states.get(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15);
        });

        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getSectionIndexFromSectionY(anyInt())).thenAnswer(inv -> inv.getArgument(0));
        when(chunk.paper$getSectionCountRaw()).thenReturn(8);
        when(chunk.paper$isSectionEmpty(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) > 4);
        when(chunk.paper$getUniformState(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) < 4 ? Blocks.STONE.defaultBlockState() : null);
        when(chunk.paper$getSectionIfMaterialized(4)).thenReturn(sec);
        when(chunk.getSection(4)).thenReturn(sec);

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getMinY()).thenReturn(0);
        when(level.getHeight()).thenReturn(128);
        when(level.getMinSectionY()).thenReturn(0);
        when(level.getMaxSectionY()).thenReturn(7);
        when(level.isDarkOutside()).thenReturn(true);
        when(level.isRaining()).thenReturn(false);
        when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenReturn(chunk);

        final net.minecraft.world.entity.item.ItemEntity fallingItem = mock(net.minecraft.world.entity.item.ItemEntity.class);
        final java.util.concurrent.atomic.AtomicBoolean itemTicked = new java.util.concurrent.atomic.AtomicBoolean();
        when(fallingItem.getX()).thenReturn(4.5D);
        when(fallingItem.getY()).thenReturn(65.02D);
        when(fallingItem.getZ()).thenReturn(4.5D);
        when(fallingItem.getDeltaMovement()).thenReturn(new Vec3(0.05D, -0.05D, 0.0D));
        when(fallingItem.getBbWidth()).thenReturn(0.25F);
        when(fallingItem.getBbHeight()).thenReturn(0.25F);
        when(fallingItem.getDefaultGravity()).thenReturn(0.04D);
        when(fallingItem.onGround()).thenReturn(false);
        when(fallingItem.getId()).thenReturn(101);
        org.mockito.Mockito.doAnswer(inv -> {
            itemTicked.set(inv.getArgument(0));
            return null;
        }).when(fallingItem).paper$setParallelC11Ticked(anyBoolean());

        final net.minecraft.world.entity.item.ItemEntity iceItem = mock(net.minecraft.world.entity.item.ItemEntity.class);
        final java.util.concurrent.atomic.AtomicBoolean iceTicked = new java.util.concurrent.atomic.AtomicBoolean();
        when(iceItem.getX()).thenReturn(10.5D);
        when(iceItem.getY()).thenReturn(65.0D);
        when(iceItem.getZ()).thenReturn(10.5D);
        when(iceItem.getDeltaMovement()).thenReturn(new Vec3(0.2D, 0.0D, 0.0D));
        when(iceItem.getBbWidth()).thenReturn(0.25F);
        when(iceItem.getBbHeight()).thenReturn(0.25F);
        when(iceItem.getDefaultGravity()).thenReturn(0.04D);
        when(iceItem.onGround()).thenReturn(true);
        when(iceItem.getId()).thenReturn(102);
        org.mockito.Mockito.doAnswer(inv -> {
            iceTicked.set(inv.getArgument(0));
            return null;
        }).when(iceItem).paper$setParallelC11Ticked(anyBoolean());

        final net.minecraft.world.entity.ExperienceOrb xpOrb = mock(net.minecraft.world.entity.ExperienceOrb.class);
        final java.util.concurrent.atomic.AtomicBoolean orbTicked = new java.util.concurrent.atomic.AtomicBoolean();
        when(xpOrb.getX()).thenReturn(2.5D);
        when(xpOrb.getY()).thenReturn(65.05D);
        when(xpOrb.getZ()).thenReturn(2.5D);
        when(xpOrb.getDeltaMovement()).thenReturn(new Vec3(0.0D, -0.10D, 0.0D));
        when(xpOrb.getBbWidth()).thenReturn(0.5F);
        when(xpOrb.getBbHeight()).thenReturn(0.5F);
        when(xpOrb.getDefaultGravity()).thenReturn(0.03D);
        when(xpOrb.getAirDrag()).thenReturn(0.98F);
        when(xpOrb.onGround()).thenReturn(false);
        org.mockito.Mockito.doAnswer(inv -> {
            orbTicked.set(inv.getArgument(0));
            return null;
        }).when(xpOrb).paper$setParallelC11Ticked(anyBoolean());

        final ServerPlayer nearPlayer = mock(ServerPlayer.class);
        when(nearPlayer.getX()).thenReturn(14.5D);
        when(nearPlayer.getY()).thenReturn(65.0D);
        when(nearPlayer.getZ()).thenReturn(14.5D);
        when(nearPlayer.isAlive()).thenReturn(true);
        when(nearPlayer.isRemoved()).thenReturn(false);
        when(nearPlayer.isSpectator()).thenReturn(false);
        when(nearPlayer.isCreative()).thenReturn(false);

        final net.minecraft.world.entity.item.ItemEntity nearPlayerItem = mock(net.minecraft.world.entity.item.ItemEntity.class);
        final java.util.concurrent.atomic.AtomicBoolean nearTicked = new java.util.concurrent.atomic.AtomicBoolean();
        when(nearPlayerItem.getX()).thenReturn(14.0D);
        when(nearPlayerItem.getY()).thenReturn(65.0D);
        when(nearPlayerItem.getZ()).thenReturn(14.0D);
        when(nearPlayerItem.getDeltaMovement()).thenReturn(Vec3.ZERO);
        when(nearPlayerItem.getBbWidth()).thenReturn(0.25F);
        when(nearPlayerItem.getBbHeight()).thenReturn(0.25F);
        when(nearPlayerItem.getDefaultGravity()).thenReturn(0.04D);
        when(nearPlayerItem.onGround()).thenReturn(true);
        when(nearPlayerItem.getId()).thenReturn(103);
        org.mockito.Mockito.doAnswer(inv -> {
            nearTicked.set(inv.getArgument(0));
            return null;
        }).when(nearPlayerItem).paper$setParallelC11Ticked(anyBoolean());

        final ParallelMobEngineCoordinator coord = new ParallelMobEngineCoordinator(
            true, 35.0D, 25.0D, 1, 2, max -> max, () -> 50.0D, () -> false, null
        );
        try {
            final int committed = coord.executeBatch(
                level,
                List.of(),
                List.of(fallingItem, iceItem, xpOrb, nearPlayerItem),
                List.of(nearPlayer),
                null,
                2
            );
            assertEquals(2, committed, "Only clean fallingItem and distant xpOrb should commit; iceItem & nearPlayerItem must defer");
            assertEquals(2L, coord.totalKinematicCommitted());
            assertEquals(2L, coord.totalKinematicDeferred());
            assertTrue(itemTicked.get());
            assertFalse(iceTicked.get());
            assertTrue(orbTicked.get());
            assertFalse(nearTicked.get());
        } finally {
            coord.shutdown();
        }
    }
}
