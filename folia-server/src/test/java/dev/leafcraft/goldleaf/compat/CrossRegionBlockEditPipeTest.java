package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PaperCompatLocalitySpi;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.bukkit.Material;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.craftbukkit.CraftRegistry;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link LevelChunkSection} O(1) uniform overwrite / partial box fill,
 * {@link CrossRegionBlockEditPipe} sparse-to-dense promotion, uniform detection, gap-free RYOW,
 * and strict-locality isolation ({@code goldleaf-ADR-044} §3, §8.3, {@code S-002}, {@code S-005},
 * {@code F-001}).
 */
final class CrossRegionBlockEditPipeTest {

    private static Strategy<BlockState> blockStrategy;

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        CompatBootstrapRegistrar.resetDefaultForTest();
        CrossRegionBlockEditPipe.global().resetForTest();
    }

    private static LevelChunkSection createAirSection() {
        final PalettedContainer<BlockState> states = new PalettedContainer<>(
            Blocks.AIR.defaultBlockState(), blockStrategy, null
        );
        @SuppressWarnings("unchecked")
        final PalettedContainer<Holder<Biome>> biomes = null;
        return new LevelChunkSection(states, biomes);
    }

    @Test
    void uniformSectionReplaceHandlesAirAndNonAirAndLightDeltaAccurately() {
        final LevelChunkSection section = createAirSection();
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState sandstone = Blocks.SANDSTONE.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState glowstone = Blocks.GLOWSTONE.defaultBlockState();
        final BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();

        // Air -> Air is a no-op
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_NOOP,
            section.paper$replaceUniformBlockSection(air, (short) 0, (short) 0, (short) 0)
        );

        // Air -> Sandstone changes opacity -> LIGHT_DIRTY, bumps epoch once
        final int epoch0 = section.paper$getSectionEpoch();
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_LIGHT_DIRTY,
            section.paper$replaceUniformBlockSection(sandstone, (short) 4096, (short) 0, (short) 0)
        );
        assertEquals(epoch0 + 1, section.paper$getSectionEpoch());
        assertFalse(section.hasOnlyAir());
        assertSame(sandstone, section.getBlockState(7, 8, 9));

        // Sandstone -> Stone overwrites non-air in O(1) with identical opacity & 0 emission -> LIGHT_CLEAN!
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_LIGHT_CLEAN,
            section.paper$replaceUniformBlockSection(stone, (short) 4096, (short) 0, (short) 0)
        );
        assertEquals(epoch0 + 2, section.paper$getSectionEpoch());
        assertSame(stone, section.getBlockState(0, 0, 0));
        assertSame(stone, section.getBlockState(15, 15, 15));

        // Stone -> Stone is a no-op (epoch unchanged)
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_NOOP,
            section.paper$replaceUniformBlockSection(stone, (short) 4096, (short) 0, (short) 0)
        );
        assertEquals(epoch0 + 2, section.paper$getSectionEpoch());

        // Stone -> Glowstone changes light emission -> LIGHT_DIRTY
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_LIGHT_DIRTY,
            section.paper$replaceUniformBlockSection(glowstone, (short) 4096, (short) 0, (short) 0)
        );
        assertSame(glowstone, section.getBlockState(3, 4, 5));

        // Randomly-ticking grass_block is ineligible for O(1) uniform replace
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_INELIGIBLE,
            section.paper$replaceUniformBlockSection(grass, (short) 4096, (short) 0, (short) 0)
        );
        assertSame(glowstone, section.getBlockState(3, 4, 5));

        // Glowstone -> Air clears section back to empty -> LIGHT_DIRTY
        assertEquals(
            LevelChunkSection.UNIFORM_REPLACE_LIGHT_DIRTY,
            section.paper$replaceUniformBlockSection(air, (short) 0, (short) 0, (short) 0)
        );
        assertTrue(section.hasOnlyAir());
    }

    @Test
    void fillBoxUpdatesPartialBoxCountsEpochOnceAndLightDeltaFlag() {
        final LevelChunkSection section = createAirSection();
        final BlockState sandstone = Blocks.SANDSTONE.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();

        final int epoch0 = section.paper$getSectionEpoch();
        // Fill 4x4x4 = 64 sandstone blocks into air -> lightDirty = true, epoch bumps ONCE
        final long r1 = section.paper$fillBox(2, 2, 2, 5, 5, 5, sandstone, null, 0, 0, 0);
        assertEquals(64, (int) r1);
        assertTrue((r1 & LevelChunkSection.FILL_BOX_LIGHT_DIRTY_MASK) != 0L);
        assertEquals(epoch0 + 1, section.paper$getSectionEpoch());
        assertSame(sandstone, section.getBlockState(2, 2, 2));
        assertSame(Blocks.AIR.defaultBlockState(), section.getBlockState(1, 2, 2));

        // Overwrite exact same 4x4x4 box with stone -> 64 applied, lightDirty = false!
        final long r2 = section.paper$fillBox(2, 2, 2, 5, 5, 5, stone, null, 0, 0, 0);
        assertEquals(64, (int) r2);
        assertEquals(0L, r2 & LevelChunkSection.FILL_BOX_LIGHT_DIRTY_MASK);
        assertEquals(epoch0 + 2, section.paper$getSectionEpoch());
        assertSame(stone, section.getBlockState(5, 5, 5));

        // Re-filling with stone -> 0 applied, epoch unchanged
        final long r3 = section.paper$fillBox(2, 2, 2, 5, 5, 5, stone, null, 0, 0, 0);
        assertEquals(0, (int) r3);
        assertEquals(epoch0 + 2, section.paper$getSectionEpoch());
    }

    @Test
    void sectionEditBufferPromotesSparseToDenseAndDetectsUniformSections() {
        final CrossRegionBlockEditPipe.SectionEditBuffer buf = new CrossRegionBlockEditPipe.SectionEditBuffer();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState oak = Blocks.OAK_PLANKS.defaultBlockState();

        // Fill first 64 distinct positions -> still sparse
        for (int i = 0; i < CrossRegionBlockEditPipe.DENSE_PROMOTION_THRESHOLD; i++) {
            assertTrue(buf.put(i, stone));
        }
        assertFalse(buf.isDense());
        assertFalse(buf.isFullUniform());
        // Overwriting existing coordinate returns false (not a new cell)
        assertFalse(buf.put(10, stone));
        assertSame(stone, buf.get(10));
        assertNull(buf.get(4095));

        // 65th distinct write promotes to dense array
        assertTrue(buf.put(CrossRegionBlockEditPipe.DENSE_PROMOTION_THRESHOLD, stone));
        assertTrue(buf.isDense());
        assertSame(stone, buf.get(0));
        assertSame(stone, buf.get(CrossRegionBlockEditPipe.DENSE_PROMOTION_THRESHOLD));

        // Fill remaining positions up to 4096 with same state -> O(1) uniform detected!
        for (int i = CrossRegionBlockEditPipe.DENSE_PROMOTION_THRESHOLD + 1; i < 4096; i++) {
            assertTrue(buf.put(i, stone));
        }
        assertTrue(buf.isFullUniform());
        assertSame(stone, buf.uniformState());

        // Writing a different block breaks uniform detection immediately
        assertFalse(buf.put(100, oak));
        assertFalse(buf.isFullUniform());
        assertNull(buf.uniformState());
        assertSame(oak, buf.get(100));
    }

    @Test
    void chunkPipeSlotProvidesGapFreeRyowAcrossActiveAndDrainingBatches() {
        final CrossRegionBlockEditPipe.ChunkPipeSlot slot = new CrossRegionBlockEditPipe.ChunkPipeSlot(24);
        final BlockState sandstone = Blocks.SANDSTONE.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();

        final CrossRegionBlockEditPipe.ChunkBatch batch1 = new CrossRegionBlockEditPipe.ChunkBatch(24);
        batch1.put(4, 123, sandstone, Block.UPDATE_CLIENTS);
        batch1.put(4, 456, sandstone, Block.UPDATE_CLIENTS);

        // Simulate atomic handoff from activeBatch -> drainingBatch while owning region applies batch1
        slot.activeBatch = null;
        slot.drainingBatch = batch1;

        assertTrue(slot.hasPendingOrDraining());
        assertSame(sandstone, slot.readPending(4, 123));
        assertSame(sandstone, slot.readPending(4, 456));

        // Concurrent new write arrives in activeBatch overriding pos 123 while pos 456 still drains
        final CrossRegionBlockEditPipe.ChunkBatch batch2 = new CrossRegionBlockEditPipe.ChunkBatch(24);
        batch2.put(4, 123, stone, Block.UPDATE_CLIENTS);
        slot.activeBatch = batch2;

        // RYOW returns newest active write for 123 and draining write for 456 with zero gap
        assertSame(stone, slot.readPending(4, 123));
        assertSame(sandstone, slot.readPending(4, 456));

        // Drain completes -> drainingBatch cleared, activeBatch still visible
        slot.drainingBatch = null;
        assertSame(stone, slot.readPending(4, 123));
        assertNull(slot.readPending(4, 456));
    }

    @Test
    void strictLocalityModeDisablesCrossRegionBlockPipeSpi() {
        CompatBootstrapRegistrar.register();
        assertTrue(PaperCompatLocalitySpi.isEngineManagedLocalityActive());
        assertSame(CrossRegionBlockEditPipe.global(), PaperCompatLocalitySpi.getCrossRegionBlockPipe());

        System.setProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY, "true");
        assertFalse(PaperCompatLocalitySpi.isEngineManagedLocalityActive());
        assertNull(PaperCompatLocalitySpi.enqueueCrossRegionBlockEdit(new Object(), 0, 64, 0, new Object(), 0));
        assertNull(PaperCompatLocalitySpi.readCrossRegionBlockState(new Object(), 0, 64, 0));
        assertNull(PaperCompatLocalitySpi.getOrCreateDeferredChunk(new Object(), 0, 0));
    }

    @Test
    void detachedBlockEntitySynthesisForPendingOffRegionSignSupportsSnapshotSignEdits() {
        if (CraftRegistry.getMinecraftRegistry() == null) {
            CraftRegistry.setMinecraftRegistry(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)
            );
        }
        final BlockPos pos = new BlockPos(-15, 143, -3);
        final BlockState oakSignState = Blocks.OAK_SIGN.defaultBlockState();
        final BlockEntityType<?> expectedType = CraftBlockStates.getBlockEntityType(Material.OAK_SIGN);
        assertSame(BlockEntityTypes.SIGN, expectedType);

        // Matches CraftBlockStates#getBlockState off-region synthesis when RYOW setType(OAK_SIGN) has not yet drained
        final BlockEntity detached = expectedType.create(pos, oakSignState);
        assertNotNull(detached);
        assertSame(BlockEntityTypes.SIGN, detached.getType());

        final org.bukkit.block.BlockState state = CraftBlockStates.getBlockState(null, pos, oakSignState, detached, true);
        final Sign sign = assertInstanceOf(Sign.class, state);
        sign.getSide(Side.FRONT).setLine(0, "OffRegionOK");
        assertEquals("OffRegionOK", sign.getSide(Side.FRONT).getLine(0));
    }
}
