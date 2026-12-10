package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.spi.PaperVoxelArenaSpi;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Verifies {@code goldleaf-ADR-039} Pillar 4 invariants:
 * {@link SectionVoxelTileArena} lazy {@code sectionEpoch} invalidation, LRU cap eviction,
 * deterministic {@code S-002} zero-leak teardown, C11 {@code gl_voxel_astar_walk} pathfinding
 * parity + {@code GL_ASTAR_FALLBACK_SPECIAL} fail-closed triggers, and fused {@code K5} pre-pass.
 */
@VanillaFeature
class SectionVoxelArenaParityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
    }

    @AfterEach
    void resetSpi() {
        PaperVoxelArenaSpi.resetDefault();
    }

    @SuppressWarnings("unchecked")
    private static LevelChunkSection newTestSection() {
        final PalettedContainer<BlockState> states = new PalettedContainer<>(
            Blocks.AIR.defaultBlockState(),
            net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY)
        );
        final PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
            Holder.direct(null),
            net.minecraft.world.level.chunk.Strategy.createForBiomes(new net.minecraft.core.IdMap<Holder<Biome>>() {
                @Override public int getId(final Holder<Biome> value) { return 0; }
                @Override public Holder<Biome> byId(final int index) { return Holder.direct(null); }
                @Override public int size() { return 1; }
                @Override public java.util.Iterator<Holder<Biome>> iterator() { return java.util.List.<Holder<Biome>>of(Holder.direct(null)).iterator(); }
            })
        );
        return new LevelChunkSection(states, biomes);
    }

    @Test
    void sectionEpochChangeTriggersLazyTileRebuildAndChunkEvictAndCloseFreeZeroLeaks() {
        final long baseAllocBytes = NativeOffHeapAllocator.liveAllocatedBytes();
        final Object worldKey = new Object();
        final LevelChunkSection sec = newTestSection();

        try (SectionVoxelTileArena arena = new SectionVoxelTileArena(true, 8)) {
            // 1. All-air section produces ALL_AIR summary
            final SectionVoxelTileArena.VoxelTileEntry tile1 = arena.getOrSyncTile(worldKey, 0, 0, 0, sec);
            assertNotNull(tile1);
            assertEquals(1, arena.liveTileCount());
            assertEquals(SectionVoxelTileArena.TILE_BYTES, arena.liveOffHeapBytes());
            assertTrue((tile1.summaryMask() & SectionVoxelTileArena.TILE_SUMMARY_ALL_AIR) != 0);

            // 2. Repeated query at unchanged epoch hits cache with zero rebuilds
            final long buildsBefore = arena.tileBuilds();
            final SectionVoxelTileArena.VoxelTileEntry hit = arena.getOrSyncTile(worldKey, 0, 0, 0, sec);
            assertEquals(buildsBefore, arena.tileBuilds(), "unchanged epoch must hit cached tile");
            assertTrue(arena.tileHits() >= 1L);

            // 3. Mutating a block advances sectionEpoch and triggers lazy rebuild
            sec.setBlockState(3, 1, 4, Blocks.STONE.defaultBlockState(), false);
            final SectionVoxelTileArena.VoxelTileEntry rebuilt = arena.getOrSyncTile(worldKey, 0, 0, 0, sec);
            assertNotNull(rebuilt);
            assertEquals(buildsBefore + 1L, arena.tileBuilds(), "epoch advance must trigger lazy rebuild");
            assertEquals(sec.paper$getSectionEpoch(), rebuilt.syncedEpoch());
            assertEquals(0, rebuilt.summaryMask() & SectionVoxelTileArena.TILE_SUMMARY_ALL_AIR);

            final int vIdx = (1 << 8) | (4 << 4) | 3;
            final byte packed = rebuilt.segment().get(ValueLayout.JAVA_BYTE, vIdx >> 1);
            final int nib = (vIdx & 1) == 0 ? (packed & 0x0F) : ((packed >>> 4) & 0x0F);
            assertEquals(
                (SectionVoxelTileArena.VOXEL_SOLID_FULL | SectionVoxelTileArena.VOXEL_NON_EMPTY_COL) & 0x0F,
                nib,
                "stone block must encode as SOLID_FULL | NON_EMPTY_COL"
            );

            // 4. Chunk unload frees tiles deterministically
            assertEquals(1, arena.evictChunkTiles(worldKey, 0, 0, -4, 19));
            assertEquals(0, arena.liveTileCount());
            assertTrue(rebuilt.isFreed());

            // 5. LRU cap eviction respects maxTiles hard bound
            arena.setMaxTilesForTesting(2);
            arena.getOrSyncTile(worldKey, 1, 0, 0, sec);
            arena.getOrSyncTile(worldKey, 2, 0, 0, sec);
            arena.getOrSyncTile(worldKey, 3, 0, 0, sec);
            assertEquals(2, arena.liveTileCount(), "LRU cap must hold live tiles <= 2");
            assertTrue(arena.tileEvictions() >= 1L);
        }

        // S-002: closing arena frees 100% of tile + scratch NativeBlocks
        assertEquals(baseAllocBytes, NativeOffHeapAllocator.liveAllocatedBytes(),
            "closing SectionVoxelTileArena must return NativeOffHeapAllocator liveBytes to baseline");
    }

    @Test
    void nativeVoxelAStarMatchesWalkabilityAndFailsClosedOnSpecialBlocksAndMissingTiles() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "native library must be available for C11 voxel A* test");
        final Object worldKey = new Object();
        final LevelChunkSection sec = newTestSection();
        // Flat stone floor at y=1, elevated step at x>=7 (y=2), wall at x=5, z=2..7
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                sec.setBlockState(x, 1, z, Blocks.STONE.defaultBlockState(), false);
                if (x >= 7) {
                    sec.setBlockState(x, 2, z, Blocks.STONE.defaultBlockState(), false);
                }
            }
        }
        for (int z = 2; z <= 7; z++) {
            sec.setBlockState(5, 2, z, Blocks.STONE.defaultBlockState(), false);
            sec.setBlockState(5, 3, z, Blocks.STONE.defaultBlockState(), false);
        }

        try (SectionVoxelTileArena arena = new SectionVoxelTileArena(true, 8)) {
            final SectionVoxelTileArena.VoxelTileEntry tile = arena.getOrSyncTile(worldKey, 0, 0, 0, sec);
            assertNotNull(tile);

            final int[] outXyz = new int[SectionVoxelTileArena.MAX_ASTAR_OUT_NODES * 3];
            final int[] outLen = new int[1];
            final int rc = arena.runNativeAStarOnGrid(
                0, 0, 0, 1, 1, 1,
                new SectionVoxelTileArena.VoxelTileEntry[] { tile },
                2, 2, 4,
                11, 3, 4,
                0.6f, 1.8f, 3, 512, 0,
                outXyz, outLen
            );
            assertEquals(GoldLeafNativeBridge.GL_ASTAR_OK, rc, "open terrain detour + step must succeed in C11 A*");
            assertTrue(outLen[0] >= 10);
            assertEquals(2, outXyz[0]);
            assertEquals(2, outXyz[1]);
            assertEquals(4, outXyz[2]);
            final int last = (outLen[0] - 1) * 3;
            assertEquals(11, outXyz[last]);
            assertEquals(3, outXyz[last + 1]);
            assertEquals(4, outXyz[last + 2]);

            // Place a vanilla door / fence / magma hazard -> sectionEpoch rebuilds tile & A* fails closed to GL_ASTAR_FALLBACK_SPECIAL
            sec.setBlockState(3, 2, 4, Blocks.OAK_FENCE.defaultBlockState(), false);
            final SectionVoxelTileArena.VoxelTileEntry specialTile = arena.getOrSyncTile(worldKey, 0, 0, 0, sec);
            assertNotNull(specialTile);
            assertTrue((specialTile.summaryMask() & SectionVoxelTileArena.TILE_SUMMARY_HAS_SPECIAL) != 0);

            final int specialRc = arena.runNativeAStarOnGrid(
                0, 0, 0, 1, 1, 1,
                new SectionVoxelTileArena.VoxelTileEntry[] { specialTile },
                2, 2, 4,
                4, 2, 4,
                0.6f, 1.8f, 3, 512, 0,
                outXyz, outLen
            );
            assertEquals(GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL, specialRc,
                "fence/door/hazard must trigger immediate GL_ASTAR_FALLBACK_SPECIAL to Java WalkNodeEvaluator");
        }
    }

    @Test
    void fusedK5PrePassInEntityComputeSlabMatchesVoxelFluidAndCollisionBits() {
        final Object worldKey = new Object();
        final LevelChunkSection sec = newTestSection();
        // Solid floor at y=1, water at (8, 8, 8), open air at (12, 10, 12)
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                sec.setBlockState(x, 1, z, Blocks.STONE.defaultBlockState(), false);
            }
        }
        sec.setBlockState(8, 8, 8, Blocks.WATER.defaultBlockState(), false);

        try (SectionVoxelTileArena arena = new SectionVoxelTileArena(true, 8);
             EntityComputeSlab slab = new EntityComputeSlab(64, false)) {
            final SectionVoxelTileArena.VoxelTileEntry tile = arena.getOrSyncTile(worldKey, 0, 0, 0, sec);
            assertNotNull(tile);
            assertTrue((tile.summaryMask() & SectionVoxelTileArena.TILE_SUMMARY_HAS_FLUID) != 0);

            final MemorySegment gridView = arena.buildLocalK5Grid(
                0, 0, 0, 1, 1, 1, new SectionVoxelTileArena.VoxelTileEntry[] { tile }
            );
            assertNotNull(gridView);

            final int flags = EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;
            // Entity 0: open air at (12.5, 10.5, 12.5)
            slab.writeEntity(0, 0, 12.5f, 10.5f, 12.5f, 0.25f, 0.25f, 0.25f, 4096.0f, flags);
            // Entity 1: touching water at (8.5, 8.5, 8.5)
            slab.writeEntity(0, 1, 8.5f, 8.5f, 8.5f, 0.25f, 0.25f, 0.25f, 4096.0f, flags);
            // Entity 2: standing on solid stone floor at (2.5, 2.5, 2.5) with half_y=0.9 (touches y=1)
            slab.writeEntity(0, 2, 2.5f, 2.5f, 2.5f, 0.25f, 0.9f, 0.25f, 4096.0f, flags);

            final int mode = EntityComputeSlab.packModeFlags(
                EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_K5_VOXEL, 8
            );
            assertTrue(slab.evalCpu(0, 3, 0, 0, mode, gridView, false));

            final int f0 = slab.readOutK5Flags(0, 0);
            final int f1 = slab.readOutK5Flags(0, 1);
            final int f2 = slab.readOutK5Flags(0, 2);

            assertEquals(
                EntityComputeSlab.K5_OUT_FLUID_FREE | EntityComputeSlab.K5_OUT_COLLISION_FREE | EntityComputeSlab.K5_OUT_SPECIAL_FREE,
                f0, "open-air entity must set FLUID_FREE | COLLISION_FREE | SPECIAL_FREE"
            );
            assertEquals(0, f1 & EntityComputeSlab.K5_OUT_FLUID_FREE, "water entity must NOT set FLUID_FREE");
            assertEquals(0, f2 & EntityComputeSlab.K5_OUT_COLLISION_FREE, "floor-touching entity must NOT set COLLISION_FREE");
            assertTrue((f2 & EntityComputeSlab.K5_OUT_FLUID_FREE) != 0, "dry floor entity must set FLUID_FREE");
        }
    }

    @Test
    void voxelArenaConfigDefaultsOffAndFailsClosedOutOfBounds() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertFalse(cfg.entities.voxelArenaEnabled);
        assertEquals(64, cfg.entities.voxelArenaMaxMib);

        cfg.entities.voxelArenaMaxMib = 4; // below [8, 512]
        boolean threw = false;
        try {
            cfg.validate();
        } catch (final ConfigurateException expected) {
            threw = true;
        }
        assertTrue(threw, "voxel-arena-max-mib < 8 must fail closed");
    }

    @Test
    void livePinnedFlatBitPackAndUniformSectionsRunAStarAndK5WithZeroMaterializationAndZeroPinLeaks() {
        final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena slabArena =
            new dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena(4 * 1024 * 1024, 16L * 1024L * 1024L, 2, 16L * 1024L * 1024L);
        final int airId = net.minecraft.world.level.block.Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = net.minecraft.world.level.block.Block.getId(Blocks.STONE.defaultBlockState());
        final int waterId = net.minecraft.world.level.block.Block.getId(Blocks.WATER.defaultBlockState());

        // Build identical terrain in (a) vanilla LevelChunkSection (reference 2 KiB tile) and
        // (b) off-heap ActiveSlab FLAT_BITPACK inside a Sparse LcaNativeChunk (zero LevelChunkSection)
        final LevelChunkSection refSec = newTestSection();
        final int[] voxels = new int[4096];
        java.util.Arrays.fill(voxels, airId);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                voxels[(1 << 8) | (z << 4) | x] = stoneId;
                refSec.setBlockState(x, 1, z, Blocks.STONE.defaultBlockState(), false);
                if (x >= 7) {
                    voxels[(2 << 8) | (z << 4) | x] = stoneId;
                    refSec.setBlockState(x, 2, z, Blocks.STONE.defaultBlockState(), false);
                }
            }
        }
        for (int z = 2; z <= 7; z++) {
            voxels[(2 << 8) | (z << 4) | 5] = stoneId;
            voxels[(3 << 8) | (z << 4) | 5] = stoneId;
            refSec.setBlockState(5, 2, z, Blocks.STONE.defaultBlockState(), false);
            refSec.setBlockState(5, 3, z, Blocks.STONE.defaultBlockState(), false);
        }
        voxels[(8 << 8) | (8 << 4) | 8] = waterId;
        refSec.setBlockState(8, 8, 8, Blocks.WATER.defaultBlockState(), false);

        final dev.leafcraft.goldleaf.storage.GoldLeafOffHeapModeABlockSectionBacking.OffHeapCompactionResult encoded =
            dev.leafcraft.goldleaf.storage.GoldLeafOffHeapModeABlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, slabArena, net.minecraft.world.level.block.Block::stateById, net.minecraft.world.level.block.Block::getId, "minecraft:overworld"
            );
        assertNotNull(encoded);
        final dev.leafcraft.goldleaf.storage.GoldLeafOffHeapModeABlockSectionBacking flatBacking = encoded.compactedBacking();
        assertNotNull(flatBacking);

        // Apply a live dirty-overlay edit at (5, 2, 8) (extending wall by 1 block) to both reference & live slab!
        refSec.setBlockState(5, 2, 8, Blocks.STONE.defaultBlockState(), false);
        flatBacking.set(5, 2, 8, Blocks.STONE.defaultBlockState());
        assertEquals(1, flatBacking.dirtyCount());

        final net.minecraft.core.MappedRegistry<net.minecraft.world.level.biome.Biome> bReg =
            new net.minecraft.core.MappedRegistry<>(net.minecraft.core.registries.Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
        final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> plains = bReg.register(
            net.minecraft.resources.ResourceKey.create(
                net.minecraft.core.registries.Registries.BIOME, net.minecraft.resources.Identifier.parse("minecraft:plains")
            ),
            new net.minecraft.world.level.biome.Biome.BiomeBuilder()
                .hasPrecipitation(true).temperature(0.8F).downfall(0.4F)
                .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
                .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY)
                .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
                .build(),
            net.minecraft.core.RegistrationInfo.BUILT_IN
        );
        bReg.freeze();
        final net.minecraft.world.level.chunk.PalettedContainerFactory factory =
            new net.minecraft.world.level.chunk.PalettedContainerFactory(
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY),
                Blocks.AIR.defaultBlockState(), null,
                net.minecraft.world.level.chunk.Strategy.createForBiomes(bReg.asHolderIdMap()),
                plains, null, null
            );

        final dev.leafcraft.goldleaf.storage.LcaNativeChunkDescriptor desc =
            dev.leafcraft.goldleaf.storage.LcaNativeChunkDescriptor.builder(24, 26, plains)
                .setColdSection(4, flatBacking, (short) 400, (short) 1, (short) 0, (short) 0, (short) 0)
                .build();
        final net.minecraft.world.level.chunk.ChunkAccess sparseChunk = new net.minecraft.world.level.chunk.ChunkAccess(
            new net.minecraft.world.level.ChunkPos(0, 0),
            net.minecraft.world.level.chunk.UpgradeData.EMPTY,
            net.minecraft.world.level.LevelHeightAccessor.create(-64, 384),
            factory, 0L, null, null, desc
        ) {
            @Override public net.minecraft.world.level.block.state.BlockState getBlockState(int x, int y, int z) { return Blocks.AIR.defaultBlockState(); }
            @Override public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos p) { return Blocks.AIR.defaultBlockState(); }
            @Override public net.minecraft.world.level.block.state.BlockState getBlockStateIfLoaded(net.minecraft.core.BlockPos p) { return Blocks.AIR.defaultBlockState(); }
            @Override public net.minecraft.world.level.material.FluidState getFluidIfLoaded(net.minecraft.core.BlockPos p) { return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState(); }
            @Override public net.minecraft.world.level.material.FluidState getFluidState(net.minecraft.core.BlockPos p) { return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState(); }
            @Override public net.minecraft.world.level.block.state.BlockState setBlockState(net.minecraft.core.BlockPos p, net.minecraft.world.level.block.state.BlockState s, int f) { return null; }
            @Override public void setBlockEntity(net.minecraft.world.level.block.entity.BlockEntity b) {}
            @Override public void addEntity(net.minecraft.world.entity.Entity e) {}
            @Override public net.minecraft.world.ticks.TickContainerAccess<net.minecraft.world.level.block.Block> getBlockTicks() { return new net.minecraft.world.ticks.LevelChunkTicks<>(); }
            @Override public net.minecraft.world.ticks.TickContainerAccess<net.minecraft.world.level.material.Fluid> getFluidTicks() { return new net.minecraft.world.ticks.LevelChunkTicks<>(); }
            @Override public PackedTicks getTicksForSerialization(long t) { return new PackedTicks(java.util.List.of(), java.util.List.of()); }
            @Override public net.minecraft.world.level.chunk.status.ChunkStatus getPersistedStatus() { return net.minecraft.world.level.chunk.status.ChunkStatus.FULL; }
            @Override public void removeBlockEntity(net.minecraft.core.BlockPos p) {}
            @Override public net.minecraft.nbt.CompoundTag getBlockEntityNbtForSaving(net.minecraft.core.BlockPos p, net.minecraft.core.HolderLookup.Provider r) { return null; }
            @Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(net.minecraft.core.BlockPos p) { return null; }
        };

        try (SectionVoxelTileArena refArena = new SectionVoxelTileArena(true, 8);
             SectionVoxelTileArena liveArena = new SectionVoxelTileArena(true, 8);
             EntityComputeSlab slabRef = new EntityComputeSlab(64, false);
             EntityComputeSlab slabLive = new EntityComputeSlab(64, false)) {

            // 1. A* parity: reference 2 KiB tile vs live RAII-pinned FLAT_BITPACK + uniform air section above
            final Object wk = new Object();
            final SectionVoxelTileArena.VoxelTileEntry refTile = refArena.getOrSyncTile(wk, 0, 0, 0, refSec);
            final SectionVoxelTileArena.VoxelTileEntry airTile = refArena.getOrSyncTile(wk, 0, 1, 0, newTestSection());
            final int[] refXyz = new int[SectionVoxelTileArena.MAX_ASTAR_OUT_NODES * 3];
            final int[] refLen = new int[1];
            final int refRc = refArena.runNativeAStarOnGrid(
                0, 0, 0, 1, 2, 1,
                new SectionVoxelTileArena.VoxelTileEntry[] { refTile, airTile },
                2, 2, 4, 11, 3, 4, 0.6f, 1.8f, 3, 512, 0, refXyz, refLen
            );
            assertEquals(GoldLeafNativeBridge.GL_ASTAR_OK, refRc);

            final int[] liveXyz = new int[SectionVoxelTileArena.MAX_ASTAR_OUT_NODES * 3];
            final int[] liveLen = new int[1];
            final int liveRc = liveArena.runNativeAStarOnSparseChunks(
                wk, (cx, cz) -> (cx == 0 && cz == 0) ? sparseChunk : null,
                0, 0, 0, 1, 2, 1,
                2, 2, 4, 11, 3, 4, 0.6f, 1.8f, 3, 512, 0, liveXyz, liveLen
            );
            assertEquals(refRc, liveRc);
            assertEquals(refLen[0], liveLen[0]);
            for (int i = 0; i < refLen[0] * 3; i++) {
                assertEquals(refXyz[i], liveXyz[i], "Live FLAT_BITPACK A* coordinate mismatch at " + i);
            }
            assertEquals(0, flatBacking.gatherWritePinCount(), "ActiveSlab pin must be released after A* (S-002)");
            assertEquals(0, liveArena.liveTileCount(), "Live FLAT_BITPACK + uniform sections must allocate 0 2 KiB shadow tiles");
            assertEquals(0L, liveArena.tileBuilds());
            assertTrue(liveArena.liveFlatSlabReads() >= 1L);
            assertTrue(liveArena.liveUniformReads() >= 1L);

            // 2. K5 parity: reference 2 KiB tile vs live RAII-pinned LiveGridPinScope
            final int flags = EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;
            for (final EntityComputeSlab s : new EntityComputeSlab[] { slabRef, slabLive }) {
                s.writeEntity(0, 0, 12.5f, 10.5f, 12.5f, 0.25f, 0.25f, 0.25f, 4096.0f, flags);
                s.writeEntity(0, 1, 8.5f, 8.5f, 8.5f, 0.25f, 0.25f, 0.25f, 4096.0f, flags);
                s.writeEntity(0, 2, 2.5f, 2.5f, 2.5f, 0.25f, 0.9f, 0.25f, 4096.0f, flags);
                s.writeEntity(0, 3, 5.5f, 2.5f, 8.5f, 0.25f, 0.25f, 0.25f, 4096.0f, flags); // touches dirty stone override!
            }
            final int mode = EntityComputeSlab.packModeFlags(EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_K5_VOXEL, 8);
            final MemorySegment refGrid = refArena.buildLocalK5Grid(0, 0, 0, 1, 2, 1, new SectionVoxelTileArena.VoxelTileEntry[] { refTile, airTile });
            assertTrue(slabRef.evalCpu(0, 4, 0, 0, mode, refGrid, false));

            try (SectionVoxelTileArena.LiveGridPinScope scope = liveArena.openLiveGridOnSparseChunks(
                wk, (cx, cz) -> (cx == 0 && cz == 0) ? sparseChunk : null, 0, 0, 0, 1, 2, 1
            )) {
                assertNotNull(scope.gridView());
                assertEquals(1, scope.pinnedCount());
                assertEquals(1, flatBacking.gatherWritePinCount(), "ActiveSlab must remain pinned during C11 K5 call");
                assertTrue(slabLive.evalCpu(0, 4, 0, 0, mode, scope.gridView(), false));
            }
            assertEquals(0, flatBacking.gatherWritePinCount(), "LiveGridPinScope#close must release all ActiveSlab pins (S-002)");

            for (int i = 0; i < 4; i++) {
                assertEquals(slabRef.readOutK5Flags(0, i), slabLive.readOutK5Flags(0, i), "K5 flag mismatch for entity " + i);
            }
            assertEquals(0, slabLive.readOutK5Flags(0, 3) & EntityComputeSlab.K5_OUT_COLLISION_FREE,
                "Dirty-overlay stone override must clear COLLISION_FREE in live K5");

            // 3. Zero LevelChunkSection materialization across all 24 sections!
            for (int i = 0; i < 24; i++) {
                org.junit.jupiter.api.Assertions.assertNull(sparseChunk.paper$getSectionIfMaterialized(i), "Live C11 compute must not materialize section " + i);
            }
        } finally {
            flatBacking.releaseSnapshotLease();
            desc.releaseOffHeapResources();
        }
    }
}
