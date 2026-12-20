package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.EnumSet;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.bukkit.block.BlockType;
import org.bukkit.craftbukkit.CraftRegistry;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 parity tests for O(1) cached heightmap block-tag bitmasks in {@link Holder.Reference} /
 * {@link BlockBehaviour.BlockStateBase}, empty-section-skipping {@link Heightmap} predicates, and
 * {@link CraftBlockData#fromString} default-data caching ({@code goldleaf-ADR-044}, {@code S-001}).
 */
final class HeightmapAndBlockDataFastPathTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (CraftRegistry.getMinecraftRegistry() == null) {
            CraftRegistry.setMinecraftRegistry(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)
            );
        }
    }

    @SuppressWarnings("unchecked")
    private static void invokeBindTags(final Holder.Reference<Block> ref, final List<?> tags) throws Exception {
        final Method bindTags = Holder.Reference.class.getDeclaredMethod("bindTags", java.util.Collection.class);
        bindTags.setAccessible(true);
        bindTags.invoke(ref, tags);
    }

    @Test
    void cachedHeightmapMaskMatchesVanillaTagAndFluidPredicatesAndRefreshesOnRebind() throws Exception {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        final BlockState water = Blocks.WATER.defaultBlockState();
        final BlockState torch = Blocks.TORCH.defaultBlockState();

        // Bind realistic vanilla heightmap tags on test holders
        invokeBindTags(Blocks.AIR.builtInRegistryHolder(), List.of());
        invokeBindTags(
            Blocks.STONE.builtInRegistryHolder(),
            List.of(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP, BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES)
        );
        invokeBindTags(
            Blocks.OAK_LEAVES.builtInRegistryHolder(),
            List.of(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP, BlockTags.LEAVES)
        );
        invokeBindTags(Blocks.WATER.builtInRegistryHolder(), List.of());
        invokeBindTags(Blocks.TORCH.builtInRegistryHolder(), List.of());

        assertEquals(0, air.goldleaf$getHeightmapMask());
        assertEquals(
            BlockBehaviour.BlockStateBase.GOLDLEAF_HM_WORLD_SURFACE
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_OCEAN_FLOOR
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING_NO_LEAVES,
            stone.goldleaf$getHeightmapMask()
        );
        // Leaves block WORLD_SURFACE, OCEAN_FLOOR, MOTION_BLOCKING, but NOT MOTION_BLOCKING_NO_LEAVES
        assertEquals(
            BlockBehaviour.BlockStateBase.GOLDLEAF_HM_WORLD_SURFACE
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_OCEAN_FLOOR
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING,
            leaves.goldleaf$getHeightmapMask()
        );
        // Water has non-empty fluid: WORLD_SURFACE, MOTION_BLOCKING, MOTION_BLOCKING_NO_LEAVES, NOT OCEAN_FLOOR
        assertEquals(
            BlockBehaviour.BlockStateBase.GOLDLEAF_HM_WORLD_SURFACE
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING
                | BlockBehaviour.BlockStateBase.GOLDLEAF_HM_MOTION_BLOCKING_NO_LEAVES,
            water.goldleaf$getHeightmapMask()
        );
        // Torch is non-air, non-motion-blocking, no fluid: WORLD_SURFACE only
        assertEquals(BlockBehaviour.BlockStateBase.GOLDLEAF_HM_WORLD_SURFACE, torch.goldleaf$getHeightmapMask());

        // Verify Heightmap.Types predicates match exact vanilla rules
        for (final BlockState state : List.of(air, stone, leaves, water, torch)) {
            assertEquals(!state.isAir(), Heightmap.Types.WORLD_SURFACE.isOpaque().test(state));
            assertEquals(
                state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP),
                Heightmap.Types.OCEAN_FLOOR.isOpaque().test(state)
            );
            assertEquals(
                state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP) || !state.getFluidState().isEmpty(),
                Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state)
            );
            assertEquals(
                state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES) || !state.getFluidState().isEmpty(),
                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque().test(state)
            );
        }

        // Verify datapack reload re-bind refreshes cached bits immediately
        invokeBindTags(
            Blocks.TORCH.builtInRegistryHolder(),
            List.of(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP, BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES)
        );
        assertTrue(Heightmap.Types.OCEAN_FLOOR.isOpaque().test(torch));
        assertTrue(Heightmap.Types.MOTION_BLOCKING.isOpaque().test(torch));
        // Restore torch to empty tags
        invokeBindTags(Blocks.TORCH.builtInRegistryHolder(), List.of());
        assertFalse(Heightmap.Types.OCEAN_FLOOR.isOpaque().test(torch));
    }

    @Test
    void craftBlockDataFromStringFastPathPreservesCloneIsolationAndMatchesParity() {
        final CraftBlockData stoneA = CraftBlockData.fromString(BlockType.STONE, null);
        final CraftBlockData stoneB = CraftBlockData.fromString(BlockType.STONE, "");
        assertNotSame(stoneA, stoneB);
        assertEquals(Blocks.STONE.defaultBlockState(), stoneA.getState());
        assertEquals(stoneA, stoneB);

        // Default stairs created via fromString(BlockType.OAK_STAIRS, null) must keep empty parsedStates
        // so BlockData#matches matches any orientation of OAK_STAIRS (exact vanilla Bukkit contract).
        final CraftBlockData defaultStairs = CraftBlockData.fromString(BlockType.OAK_STAIRS, null);
        final CraftBlockData southStairs = CraftBlockData.createData(
            Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, net.minecraft.core.Direction.SOUTH)
        );
        assertTrue(southStairs.matches(defaultStairs));

        // Explicit string with facing=north must NOT match facing=south
        final CraftBlockData northStairs = CraftBlockData.fromString(
            null, "minecraft:oak_stairs[facing=north]"
        );
        assertFalse(southStairs.matches(northStairs));

        // reloadCache clears DEFAULT_DATA_CACHE and still serves fresh valid clones
        CraftBlockData.reloadCache();
        final CraftBlockData afterReload = CraftBlockData.fromString(BlockType.OAK_STAIRS, null);
        assertNotSame(defaultStairs, afterReload);
        assertTrue(southStairs.matches(afterReload));
    }

    @Test
    void heightmapUpdateSkipsEmptySectionsWithExactParityAcrossRollbackToAir() throws Exception {
        invokeBindTags(Blocks.AIR.builtInRegistryHolder(), List.of());
        invokeBindTags(
            Blocks.STONE.builtInRegistryHolder(),
            List.of(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP, BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES)
        );
        invokeBindTags(
            Blocks.OAK_LEAVES.builtInRegistryHolder(),
            List.of(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP, BlockTags.LEAVES)
        );

        final LevelHeightAccessor height = LevelHeightAccessor.create(-64, 384);
        final Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        final LevelChunkSection[] sections = new LevelChunkSection[height.getSectionsCount()];
        for (int i = 0; i < sections.length; i++) {
            sections[i] = new LevelChunkSection(
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null),
                null
            );
        }
        final ProtoChunk chunk = new ProtoChunk(
            new ChunkPos(0, 0),
            UpgradeData.EMPTY,
            sections,
            new ProtoChunkTicks<>(),
            new ProtoChunkTicks<>(),
            height,
            null,
            null
        );
        final EnumSet<Heightmap.Types> types = EnumSet.of(
            Heightmap.Types.WORLD_SURFACE,
            Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
        );

        // Place stone at y=-60, oak_leaves at y=20, and stone at y=100 (with 5 empty sections between y=20 and y=100,
        // and 4 empty sections between y=-60 and y=20)
        final BlockPos lowStone = new BlockPos(3, -60, 5);
        final BlockPos midLeaves = new BlockPos(3, 20, 5);
        final BlockPos highStone = new BlockPos(3, 100, 5);
        chunk.setBlockState(lowStone, Blocks.STONE.defaultBlockState(), 0);
        chunk.setBlockState(midLeaves, Blocks.OAK_LEAVES.defaultBlockState(), 0);
        chunk.setBlockState(highStone, Blocks.STONE.defaultBlockState(), 0);
        Heightmap.primeHeightmaps(chunk, types);

        for (final Heightmap.Types t : types) {
            assertEquals(101, chunk.getHeight(t, 3, 5) + 1);
        }

        // Roll back y=100 to AIR: downward scan must skip empty sections y=80..95, y=64..79, y=48..63, y=32..47
        // and land on midLeaves (y=20) for WS/OF/MB and lowStone (y=-60) for MBNL!
        chunk.setBlockState(highStone, Blocks.AIR.defaultBlockState(), 0);
        for (final Heightmap.Types t : types) {
            chunk.getOrCreateHeightmapUnprimed(t).update(3, 100, 5, Blocks.AIR.defaultBlockState());
        }

        assertEquals(21, chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE).getFirstAvailable(3, 5));
        assertEquals(21, chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR).getFirstAvailable(3, 5));
        assertEquals(21, chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING).getFirstAvailable(3, 5));
        assertEquals(
            -59,
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).getFirstAvailable(3, 5)
        );

        // Roll back y=20 leaves and y=-60 stone to AIR: all 4 heightmaps must settle to minY (-64)
        chunk.setBlockState(midLeaves, Blocks.AIR.defaultBlockState(), 0);
        chunk.setBlockState(lowStone, Blocks.AIR.defaultBlockState(), 0);
        for (final Heightmap.Types t : types) {
            final Heightmap hm = chunk.getOrCreateHeightmapUnprimed(t);
            hm.update(3, 20, 5, Blocks.AIR.defaultBlockState());
            hm.update(3, -60, 5, Blocks.AIR.defaultBlockState());
            assertEquals(-64, hm.getFirstAvailable(3, 5));
        }
    }
}
