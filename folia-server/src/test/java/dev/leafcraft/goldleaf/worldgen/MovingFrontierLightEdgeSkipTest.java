package dev.leafcraft.goldleaf.worldgen;

import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies CPU-first moving-frontier {@link StarLightInterface#goldleaf$canSkipReloadEdgeCheck}
 * behavior (`goldleaf-ADR-032` Stage 2): partial-neighbor loaded-skirt verification, skylight
 * null-section uniformity, fail-closed cleanliness guards, and zero false skips relative to stock
 * {@link StarLightInterface#checkChunkEdges}.
 */
class MovingFrontierLightEdgeSkipTest {

    private static final int MIN_SECTION = -4;
    private static final int MAX_SECTION = 19;
    private static final int MIN_LIGHT_SECTION = -5;
    private static final int MAX_LIGHT_SECTION = 20;
    private static final int LIGHT_SECTION_COUNT = MAX_LIGHT_SECTION - MIN_LIGHT_SECTION + 1;

    private static LevelHeightAccessor heightAccessor;
    private static PalettedContainerFactory containerFactory;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        final Biome biome = new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8f)
            .downfall(0.4f)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        final Holder<Biome> biomeHolder = Holder.direct(biome);
        final Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(new IdMap<Holder<Biome>>() {
            @Override
            public int getId(final Holder<Biome> value) {
                return 0;
            }

            @Override
            public Holder<Biome> byId(final int id) {
                return biomeHolder;
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public Iterator<Holder<Biome>> iterator() {
                return List.of(biomeHolder).iterator();
            }
        });
        heightAccessor = LevelHeightAccessor.create(-64, 384);
        containerFactory = new PalettedContainerFactory(
            blockStrategy,
            Blocks.AIR.defaultBlockState(),
            null,
            biomeStrategy,
            biomeHolder,
            null,
            null
        );
    }

    private static long key(final int cx, final int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    private static ProtoChunk createCleanChunk(final int cx, final int cz) {
        final ProtoChunk pc = new ProtoChunk(
            new ChunkPos(cx, cz),
            UpgradeData.EMPTY,
            heightAccessor,
            containerFactory,
            null
        );
        final SWMRNibbleArray[] sky = StarLightEngine.getFilledEmptyLight(heightAccessor);
        final SWMRNibbleArray[] block = StarLightEngine.getFilledEmptyLight(heightAccessor);
        // Sections >= 4 (y >= 64) are open sunlit air using shared full skylight backing.
        for (int sectionY = 4; sectionY <= MAX_LIGHT_SECTION; sectionY++) {
            sky[sectionY - MIN_LIGHT_SECTION] = SWMRNibbleArray.createSharedFull(2);
        }
        // Sections <= 3 (y < 64) are solid stone with zero light (uninitialised nibbles).
        final LevelChunkSection[] sections = pc.getSections();
        for (int sectionY = MIN_SECTION; sectionY <= 3; sectionY++) {
            final LevelChunkSection sec = sections[sectionY - MIN_SECTION];
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        sec.setBlockState(x, y, z, Blocks.STONE.defaultBlockState(), false);
                    }
                }
            }
        }
        ((StarlightChunk) pc).starlight$setSkyNibbles(sky);
        ((StarlightChunk) pc).starlight$setBlockNibbles(block);
        pc.setPersistedStatus(ChunkStatus.FULL);
        pc.setLightCorrect(true);
        pc.tryMarkSaved();
        return pc;
    }

    private static StarLightInterface createStarLight(final Map<Long, ChunkAccess> grid, final boolean sky, final boolean block) {
        final LightChunkGetter getter = new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(final int cx, final int cz) {
                return grid.get(key(cx, cz));
            }

            @Override
            public BlockGetter getLevel() {
                return heightAccessor instanceof BlockGetter bg ? bg : null;
            }
        };
        return new StarLightInterface(getter, sky, block, null);
    }

    private static Map<Long, ChunkAccess> createFull3x3Grid() {
        final Map<Long, ChunkAccess> grid = new HashMap<>();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                grid.put(key(dx, dz), createCleanChunk(dx, dz));
            }
        }
        return grid;
    }

    private static int nibbleIndex(final int x, final int y, final int z) {
        return (x & 15) | ((z & 15) << 4) | ((y & 15) << 8);
    }

    private static SWMRNibbleArray initMutableNibble(final int fillValue) {
        final byte[] data = new byte[SWMRNibbleArray.ARRAY_SIZE];
        final byte packed = (byte) ((fillValue & 0xF) | ((fillValue & 0xF) << 4));
        Arrays.fill(data, packed);
        return new SWMRNibbleArray(data, false);
    }

    @Test
    void movingFrontierWithUnloadedAheadNeighborsSkipsWhenLoadedBordersMatch() {
        final Map<Long, ChunkAccess> grid = createFull3x3Grid();
        // Simulate moving frontier heading +Z: all dz = +1 neighbors ahead are unloaded (null).
        grid.remove(key(-1, 1));
        grid.remove(key(0, 1));
        grid.remove(key(1, 1));

        final StarLightInterface starLight = createStarLight(grid, true, true);
        final ChunkAccess center = grid.get(key(0, 0));
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Moving-frontier leading edge with unloaded ahead neighbors and matching loaded borders must skip"
        );

        // Corner of moving frontier: only West (-1, 0) and North (0, -1) + (-1, -1) loaded.
        grid.remove(key(1, 0));
        grid.remove(key(1, -1));
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Moving-frontier corner with 2 loaded cardinal neighbors and matching borders must skip"
        );

        // Isolated clean reloaded chunk: 0 loaded neighbors.
        grid.remove(key(-1, 0));
        grid.remove(key(0, -1));
        grid.remove(key(-1, -1));
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Isolated clean FULL reloaded chunk with no loaded neighbors has no edges to check"
        );
    }

    @Test
    void loadedNeighborCleanlinessAndStatusGuardsRemainFailClosed() {
        final Map<Long, ChunkAccess> grid = createFull3x3Grid();
        grid.remove(key(0, 1)); // leading edge unloaded
        final StarLightInterface starLight = createStarLight(grid, true, true);
        final ChunkAccess center = grid.get(key(0, 0));
        final ChunkAccess east = grid.get(key(1, 0));
        final ChunkAccess northWest = grid.get(key(-1, -1));

        assertTrue(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));

        // Unsaved cardinal neighbor -> must not skip
        east.markUnsaved();
        assertFalse(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));
        east.tryMarkSaved();

        // Unsaved diagonal neighbor -> must not skip
        northWest.markUnsaved();
        assertFalse(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));
        northWest.tryMarkSaved();

        // Unlit neighbor -> must not skip
        east.setLightCorrect(false);
        assertFalse(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));
        east.setLightCorrect(true);
        east.tryMarkSaved();

        // Sub-FULL loaded neighbor -> must not skip
        ((ProtoChunk) east).setPersistedStatus(ChunkStatus.FEATURES);
        assertFalse(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));
        ((ProtoChunk) east).setPersistedStatus(ChunkStatus.FULL);
        east.tryMarkSaved();

        // Dirty or unlit center -> must not skip
        center.markUnsaved();
        assertFalse(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));
        center.tryMarkSaved();

        assertTrue(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));
    }

    @Test
    void skyNullSectionMismatchAcrossLoadedNeighborsDisablesSkip() {
        final Map<Long, ChunkAccess> grid = createFull3x3Grid();
        grid.remove(key(0, 1));
        final StarLightInterface starLight = createStarLight(grid, true, true);
        final ChunkAccess center = grid.get(key(0, 0));
        final ChunkAccess east = grid.get(key(1, 0));

        // Make section 5 NULL on center while east remains non-null -> SkyStarLightEngine#checkNullSection would extrude.
        final int sIdx = 5 - MIN_LIGHT_SECTION;
        final SWMRNibbleArray[] centerSky = ((StarlightChunk) center).starlight$getSkyNibbles();
        final SWMRNibbleArray orig = centerSky[sIdx];
        centerSky[sIdx] = new SWMRNibbleArray(null, true);
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Sky null-section disagreement between center and loaded neighbor must disable skip"
        );
        centerSky[sIdx] = orig;

        // Reverse: east has null sky nibble while center is non-null.
        final SWMRNibbleArray[] eastSky = ((StarlightChunk) east).starlight$getSkyNibbles();
        eastSky[sIdx] = new SWMRNibbleArray(null, true);
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Sky null-section disagreement on loaded neighbor must disable skip"
        );
    }

    @Test
    void borderSkirtLightMismatchOnCleanSavedNeighborDisablesSkip() {
        final Map<Long, ChunkAccess> grid = createFull3x3Grid();
        grid.remove(key(0, 1));
        final StarLightInterface starLight = createStarLight(grid, true, true);
        final ChunkAccess center = grid.get(key(0, 0));
        final ChunkAccess east = grid.get(key(1, 0));

        final int secY = 4; // air section
        final int sIdx = secY - MIN_LIGHT_SECTION;

        // Subcase A: saved torch light (14) on east border (x=0) adjacent to dark air (0) on center border (x=15).
        final SWMRNibbleArray eastBlock = initMutableNibble(0);
        eastBlock.set(nibbleIndex(0, 5, 7), 14);
        eastBlock.updateVisible();
        ((StarlightChunk) east).starlight$getBlockNibbles()[sIdx] = eastBlock;
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Saved block-light discontinuity across transparent border must disable skip"
        );

        // Subcase B: placing opaque stone at center border (15, 5, 7) blocks propagation -> consistent again!
        center.getSections()[secY - MIN_SECTION].setBlockState(15, 5, 7, Blocks.STONE.defaultBlockState(), false);
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Opaque block absorbing cross-border light differential must remain skippable"
        );

        // Restore air and clear east block light
        center.getSections()[secY - MIN_SECTION].setBlockState(15, 5, 7, Blocks.AIR.defaultBlockState(), false);
        ((StarlightChunk) east).starlight$getBlockNibbles()[sIdx] = new SWMRNibbleArray();
        assertTrue(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));

        // Subcase C: skylight discontinuity (center=15, east=0 in air) -> must disable skip
        final SWMRNibbleArray eastSky = initMutableNibble(15);
        eastSky.set(nibbleIndex(0, 3, 4), 0);
        eastSky.updateVisible();
        ((StarlightChunk) east).starlight$getSkyNibbles()[sIdx] = eastSky;
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Saved skylight discontinuity across transparent border must disable skip"
        );
        ((StarlightChunk) east).starlight$getSkyNibbles()[sIdx] = SWMRNibbleArray.createSharedFull(2);

        // Subcase D: orphaned dim block light (center=1, east=0, no internal >=2 neighbor) -> must disable skip
        final SWMRNibbleArray centerBlock = initMutableNibble(0);
        centerBlock.set(nibbleIndex(15, 6, 8), 1);
        centerBlock.updateVisible();
        ((StarlightChunk) center).starlight$getBlockNibbles()[sIdx] = centerBlock;
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Orphaned dim light (1 vs 0) without internal support must disable skip"
        );

        // Subcase E: dim block light (1 vs 0) WITH internal >=2 neighbor support -> consistent and skippable
        centerBlock.set(nibbleIndex(14, 6, 8), 2);
        centerBlock.updateVisible();
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Internally supported dim light (1 vs 0) across border must remain skippable"
        );
    }

    @Test
    void movingFrontierParityZeroFalseSkipsAgainstStockCheckChunkEdges() {
        // Build two identical moving-frontier grids (dz = +1 unloaded) and verify that when
        // goldleaf$canSkipReloadEdgeCheck returns true, stock checkChunkEdges produces 0 nibble diffs.
        final Map<Long, ChunkAccess> gridSkipped = createFull3x3Grid();
        final Map<Long, ChunkAccess> gridStock = createFull3x3Grid();
        for (int dx = -1; dx <= 1; dx++) {
            gridSkipped.remove(key(dx, 1));
            gridStock.remove(key(dx, 1));
        }

        final StarLightInterface skippedLight = createStarLight(gridSkipped, true, true);
        final StarLightInterface stockLight = createStarLight(gridStock, true, true);
        final ChunkAccess centerSkipped = gridSkipped.get(key(0, 0));

        assertTrue(
            skippedLight.goldleaf$canSkipReloadEdgeCheck(centerSkipped, 0, 0),
            "Clean moving-frontier chunk should be skippable"
        );

        // Run stock checkChunkEdges on the twin grid
        stockLight.checkChunkEdges(0, 0);

        // Verify bit-exact parity across center and all loaded neighbors
        for (final Map.Entry<Long, ChunkAccess> entry : gridSkipped.entrySet()) {
            final ChunkAccess a = entry.getValue();
            final ChunkAccess b = gridStock.get(entry.getKey());
            final SWMRNibbleArray[] skyA = ((StarlightChunk) a).starlight$getSkyNibbles();
            final SWMRNibbleArray[] skyB = ((StarlightChunk) b).starlight$getSkyNibbles();
            final SWMRNibbleArray[] blkA = ((StarlightChunk) a).starlight$getBlockNibbles();
            final SWMRNibbleArray[] blkB = ((StarlightChunk) b).starlight$getBlockNibbles();
            for (int i = 0; i < LIGHT_SECTION_COUNT; i++) {
                assertArrayEquals(
                    snapshotNibble(skyA[i]),
                    snapshotNibble(skyB[i]),
                    "Sky light diff on chunk " + a.getPos() + " section index " + i
                );
                assertArrayEquals(
                    snapshotNibble(blkA[i]),
                    snapshotNibble(blkB[i]),
                    "Block light diff on chunk " + a.getPos() + " section index " + i
                );
            }
        }
    }

    @Test
    void movingFrontierMixedSkyAndBlockLightGradientSkipsWithZeroDiffs() {
        // Populate a realistic stone roof overhang and a consistent torch block-light gradient
        // across the (0,0)<->(1,0) border, then simulate moving-frontier reload with dz = +1
        // unloaded and verify skip == true with 0 nibble diffs vs stock checkChunkEdges.
        final Map<Long, ChunkAccess> gridSkipped = createFull3x3Grid();
        final Map<Long, ChunkAccess> gridStock = createFull3x3Grid();
        final int secY = 4;
        final int sIdx = secY - MIN_LIGHT_SECTION;

        for (final Map<Long, ChunkAccess> grid : List.of(gridSkipped, gridStock)) {
            final ChunkAccess center = grid.get(key(0, 0));
            final ChunkAccess east = grid.get(key(1, 0));
            // Place stone roof at y=10 across the east/center border (z=4..8)
            for (int z = 4; z <= 8; z++) {
                center.getSections()[secY - MIN_SECTION].setBlockState(15, 10, z, Blocks.STONE.defaultBlockState(), false);
                center.getSections()[secY - MIN_SECTION].setBlockState(14, 10, z, Blocks.STONE.defaultBlockState(), false);
                east.getSections()[secY - MIN_SECTION].setBlockState(0, 10, z, Blocks.STONE.defaultBlockState(), false);
            }
            // Place torch at world (16, 66, 6) -> east local (0, 2, 6) with emission 8 (radius 8 stays within section 4 below roof)
            east.getSections()[secY - MIN_SECTION].setBlockState(0, 2, 6, Blocks.TORCH.defaultBlockState(), false);
            final SWMRNibbleArray centerBlk = initMutableNibble(0);
            final SWMRNibbleArray eastBlk = initMutableNibble(0);
            for (int y = 0; y < 10; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final int distCenter = Math.abs(x - 16) + Math.abs(y - 2) + Math.abs(z - 6);
                        if (distCenter < 6) {
                            centerBlk.set(nibbleIndex(x, y, z), 6 - distCenter);
                        }
                        final int distEast = Math.abs(x) + Math.abs(y - 2) + Math.abs(z - 6);
                        if (distEast < 6) {
                            eastBlk.set(nibbleIndex(x, y, z), 6 - distEast);
                        }
                    }
                }
            }
            eastBlk.updateVisible();
            centerBlk.updateVisible();
            ((StarlightChunk) center).starlight$getBlockNibbles()[sIdx] = centerBlk;
            ((StarlightChunk) east).starlight$getBlockNibbles()[sIdx] = eastBlk;

            for (final ChunkAccess chunk : grid.values()) {
                chunk.setLightCorrect(true);
                chunk.tryMarkSaved();
            }
        }

        // Remove ahead frontier (dz = +1)
        for (int dx = -1; dx <= 1; dx++) {
            gridSkipped.remove(key(dx, 1));
            gridStock.remove(key(dx, 1));
        }

        final StarLightInterface skippedLight = createStarLight(gridSkipped, true, true);
        final StarLightInterface stockLight = createStarLight(gridStock, true, true);
        final ChunkAccess centerSkipped = gridSkipped.get(key(0, 0));

        assertTrue(
            skippedLight.goldleaf$canSkipReloadEdgeCheck(centerSkipped, 0, 0),
            "Consistent mixed roof+torch border on moving frontier must skip checkChunkEdges"
        );

        stockLight.checkChunkEdges(0, 0);

        for (final Map.Entry<Long, ChunkAccess> entry : gridSkipped.entrySet()) {
            final ChunkAccess a = entry.getValue();
            final ChunkAccess b = gridStock.get(entry.getKey());
            final SWMRNibbleArray[] skyA = ((StarlightChunk) a).starlight$getSkyNibbles();
            final SWMRNibbleArray[] skyB = ((StarlightChunk) b).starlight$getSkyNibbles();
            final SWMRNibbleArray[] blkA = ((StarlightChunk) a).starlight$getBlockNibbles();
            final SWMRNibbleArray[] blkB = ((StarlightChunk) b).starlight$getBlockNibbles();
            for (int i = 0; i < LIGHT_SECTION_COUNT; i++) {
                assertArrayEquals(
                    snapshotNibble(skyA[i]),
                    snapshotNibble(skyB[i]),
                    "Mixed sky light diff on chunk " + a.getPos() + " section index " + i
                );
                assertArrayEquals(
                    snapshotNibble(blkA[i]),
                    snapshotNibble(blkB[i]),
                    "Mixed block light diff on chunk " + a.getPos() + " section index " + i
                );
            }
        }
    }

    private static byte[] snapshotNibble(final SWMRNibbleArray nibble) {
        final byte[] out = new byte[4096];
        if (nibble == null || !nibble.isInitialisedUpdating()) {
            return out;
        }
        for (int i = 0; i < 4096; i++) {
            out[i] = (byte) nibble.getUpdating(i);
        }
        return out;
    }
}
