package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
import net.minecraft.world.level.chunk.ChunkAccess;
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

    @Test
    void goldLeafHeightmapHelperFusedUpdateMatchesVanillaAcrossLoadedAndSparseSections() throws Exception {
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
        final Heightmap hmMb = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING);
        final Heightmap hmMbnl = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES);
        final Heightmap hmOf = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR);
        final Heightmap hmWs = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);

        // Loaded sections: stone at y=-60, oak_leaves at y=20, stone at y=100
        chunk.setBlockState(new BlockPos(4, -60, 6), Blocks.STONE.defaultBlockState(), 0);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, -60, 6, Blocks.STONE.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);
        chunk.setBlockState(new BlockPos(4, 20, 6), Blocks.OAK_LEAVES.defaultBlockState(), 0);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, 20, 6, Blocks.OAK_LEAVES.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);
        chunk.setBlockState(new BlockPos(4, 100, 6), Blocks.STONE.defaultBlockState(), 0);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, 100, 6, Blocks.STONE.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);

        assertEquals(101, hmMb.getFirstAvailable(4, 6));
        assertEquals(101, hmMbnl.getFirstAvailable(4, 6));
        assertEquals(101, hmOf.getFirstAvailable(4, 6));
        assertEquals(101, hmWs.getFirstAvailable(4, 6));

        // Remove top stone: downward fused scan skips empty sections and hits oak_leaves (y=20) + stone (y=-60)
        chunk.setBlockState(new BlockPos(4, 100, 6), Blocks.AIR.defaultBlockState(), 0);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, 100, 6, Blocks.AIR.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);

        assertEquals(21, hmMb.getFirstAvailable(4, 6));
        assertEquals(-59, hmMbnl.getFirstAvailable(4, 6));
        assertEquals(21, hmOf.getFirstAvailable(4, 6));
        assertEquals(21, hmWs.getFirstAvailable(4, 6));

        // Exercise sparse descriptor branches (empty section, uniform leaves section, voxel-indexed stone section)
        final LevelChunkSection[] chunkSections = chunk.getSections();
        final int sparseEmptySec = chunk.getSectionIndex(64);
        final int sparseUniformSec = chunk.getSectionIndex(32);
        final int sparseVoxelSec = chunk.getSectionIndex(0);
        chunkSections[sparseEmptySec] = null;
        chunkSections[sparseUniformSec] = null;
        chunkSections[sparseVoxelSec] = null;
        final int targetVoxelIdx = (7 << 8) | (6 << 4) | 4;
        final SparseLcaChunkDescriptorSpi fakeDesc = (SparseLcaChunkDescriptorSpi) Proxy.newProxyInstance(
            SparseLcaChunkDescriptorSpi.class.getClassLoader(),
            new Class<?>[]{SparseLcaChunkDescriptorSpi.class},
            (proxy, method, args) -> {
                final String name = method.getName();
                if ("isSectionEmpty".equals(name)) {
                    return ((Integer) args[0]) == sparseEmptySec;
                }
                if ("getUniformState".equals(name)) {
                    return ((Integer) args[0]) == sparseUniformSec ? Blocks.OAK_LEAVES.defaultBlockState() : null;
                }
                if ("getBlockStateByIndex".equals(name)) {
                    final int secIdx = (Integer) args[0];
                    final int idx = (Integer) args[1];
                    if (secIdx == sparseVoxelSec && idx == targetVoxelIdx) {
                        return Blocks.STONE.defaultBlockState();
                    }
                    return Blocks.AIR.defaultBlockState();
                }
                return null;
            }
        );
        final Field descField = ChunkAccess.class.getDeclaredField("paper$sparseDescriptor");
        descField.setAccessible(true);
        descField.set(chunk, fakeDesc);

        chunk.setBlockState(new BlockPos(4, 90, 6), Blocks.STONE.defaultBlockState(), 0);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, 90, 6, Blocks.STONE.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);
        chunk.setBlockState(new BlockPos(4, 90, 6), Blocks.AIR.defaultBlockState(), 0);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, 90, 6, Blocks.AIR.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);

        // Uniform oak_leaves at y=32..47 resolves MB/OF/WS at 48; voxel stone at y=7 resolves MBNL at 8
        assertEquals(48, hmMb.getFirstAvailable(4, 6));
        assertEquals(48, hmOf.getFirstAvailable(4, 6));
        assertEquals(48, hmWs.getFirstAvailable(4, 6));
        assertEquals(8, hmMbnl.getFirstAvailable(4, 6));

        // Clear sparse descriptor and remaining blocks so downward scan settles to minY (-64)
        descField.set(chunk, null);
        chunk.setBlockState(new BlockPos(4, 20, 6), Blocks.AIR.defaultBlockState(), 0);
        chunk.setBlockState(new BlockPos(4, -60, 6), Blocks.AIR.defaultBlockState(), 0);
        hmMb.goldleaf$setHeightByIndex(4 | (6 << 4), 21);
        hmMbnl.goldleaf$setHeightByIndex(4 | (6 << 4), 21);
        hmOf.goldleaf$setHeightByIndex(4 | (6 << 4), 21);
        hmWs.goldleaf$setHeightByIndex(4 | (6 << 4), 21);
        GoldLeafHeightmapHelper.updateHeightmaps(chunk, 4, 20, 6, Blocks.AIR.defaultBlockState(), hmMb, hmMbnl, hmOf, hmWs);
        assertEquals(-64, hmMb.getFirstAvailable(4, 6));
        assertEquals(-64, hmMbnl.getFirstAvailable(4, 6));
        assertEquals(-64, hmOf.getFirstAvailable(4, 6));
        assertEquals(-64, hmWs.getFirstAvailable(4, 6));
    }

    @Test
    void goldLeafHeightmapHelperCuboidUpdateRaisesAndClearsAcrossEmptySections() throws Exception {
        invokeBindTags(Blocks.AIR.builtInRegistryHolder(), List.of());
        invokeBindTags(
            Blocks.STONE.builtInRegistryHolder(),
            List.of(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP, BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES)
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
        final Heightmap hmMb = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING);
        final Heightmap hmMbnl = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES);
        final Heightmap hmOf = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR);
        final Heightmap hmWs = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);

        // Floor stone at y=0 for x in [1..2], z in [1..2]
        for (int lz = 1; lz <= 2; lz++) {
            for (int lx = 1; lx <= 2; lx++) {
                chunk.setBlockState(new BlockPos(lx, 0, lz), Blocks.STONE.defaultBlockState(), 0);
            }
        }
        GoldLeafHeightmapHelper.updateHeightmapsCuboid(
            chunk, hmMb, hmMbnl, hmOf, hmWs, 1, 2, 0, 0, 1, 2, Blocks.STONE.defaultBlockState()
        );
        assertEquals(1, hmWs.getFirstAvailable(1, 1));
        assertEquals(1, hmMb.getFirstAvailable(2, 2));

        // Opaque cuboid fill at y=40..45 raises all four heightmaps to 46
        for (int y = 40; y <= 45; y++) {
            for (int lz = 1; lz <= 2; lz++) {
                for (int lx = 1; lx <= 2; lx++) {
                    chunk.setBlockState(new BlockPos(lx, y, lz), Blocks.STONE.defaultBlockState(), 0);
                }
            }
        }
        GoldLeafHeightmapHelper.updateHeightmapsCuboid(
            chunk, hmMb, hmMbnl, hmOf, hmWs, 1, 2, 40, 45, 1, 2, Blocks.STONE.defaultBlockState()
        );
        assertEquals(46, hmWs.getFirstAvailable(1, 1));
        assertEquals(46, hmOf.getFirstAvailable(2, 2));

        // Clear y=40..45 back to AIR: downward cuboid scan skips empty sections and recovers floor y=0 -> height 1
        for (int y = 40; y <= 45; y++) {
            for (int lz = 1; lz <= 2; lz++) {
                for (int lx = 1; lx <= 2; lx++) {
                    chunk.setBlockState(new BlockPos(lx, y, lz), Blocks.AIR.defaultBlockState(), 0);
                }
            }
        }
        GoldLeafHeightmapHelper.updateHeightmapsCuboid(
            chunk, hmMb, hmMbnl, hmOf, hmWs, 1, 2, 40, 45, 1, 2, Blocks.AIR.defaultBlockState()
        );
        assertEquals(1, hmWs.getFirstAvailable(1, 1));
        assertEquals(1, hmMbnl.getFirstAvailable(2, 2));
        // Null heightmap tolerance
        GoldLeafHeightmapHelper.updateHeightmapsCuboid(
            chunk, null, null, null, null, 1, 2, 40, 45, 1, 2, Blocks.AIR.defaultBlockState()
        );
    }
}
