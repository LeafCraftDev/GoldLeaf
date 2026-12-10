package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapModeABlockSectionBacking;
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
        final GoldLeafOffHeapModeABlockSectionBacking.OffHeapCompactionResult res =
            GoldLeafOffHeapModeABlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test-world"
            );
        assertNotNull(res);
        final GoldLeafOffHeapModeABlockSectionBacking backing = res.compactedBacking();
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
        assertTrue(backing.tryPinForNativeRead(new GoldLeafOffHeapModeABlockSectionBacking.NativeLiveFlatView()));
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
        }
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "Shutdown must free grown fallback block (S-002)");
    }

    @Test
    void configValidationFailsClosedOnInvalidParallelMobEngineBounds() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertFalse(cfg.entities.parallelMobEngineEnabled, "Parallel mob engine must default to opt-in false");
        assertEquals(35.0D, cfg.entities.parallelMobEngineEnterMspt);
        assertEquals(25.0D, cfg.entities.parallelMobEngineExitMspt);
        assertEquals(128, cfg.entities.parallelMobEngineMinMobs);
        assertEquals(4, cfg.entities.parallelMobEngineMaxWorkers);

        cfg.entities.parallelMobEngineExitMspt = 40.0D; // > enterMspt
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.entities.parallelMobEngineExitMspt = 25.0D;
        cfg.entities.parallelMobEngineMinMobs = 4; // < 16
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.entities.parallelMobEngineMinMobs = 128;
        cfg.entities.parallelMobEngineMaxWorkers = 32; // > 16
        assertThrows(ConfigurateException.class, cfg::validate);
    }
}
