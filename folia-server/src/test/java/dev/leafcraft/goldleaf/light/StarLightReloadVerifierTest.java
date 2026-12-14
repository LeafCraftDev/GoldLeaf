package dev.leafcraft.goldleaf.light;

import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.server.Bootstrap;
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
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for {@link StarLightReloadVerifier} border-skirt light consistency verification
 * ({@code goldleaf-ADR-001}, {@code goldleaf-ADR-032}).
 */
class StarLightReloadVerifierTest {

    private static final int MIN_SECTION = 0;
    private static final int MIN_LIGHT_SECTION = -1;
    private static final int LIGHT_SECTIONS = 3; // light sections -1, 0, +1 (block section 0 is at light index 1)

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
        heightAccessor = LevelHeightAccessor.create(0, 16);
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

    private static ProtoChunk newChunk(final int cx, final int cz) {
        final ProtoChunk chunk = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, heightAccessor, containerFactory, null);
        final SWMRNibbleArray[] sky = new SWMRNibbleArray[LIGHT_SECTIONS];
        final SWMRNibbleArray[] block = new SWMRNibbleArray[LIGHT_SECTIONS];
        for (int i = 0; i < LIGHT_SECTIONS; i++) {
            sky[i] = new SWMRNibbleArray();
            block[i] = new SWMRNibbleArray();
        }
        ((StarlightChunk) chunk).starlight$setSkyNibbles(sky);
        ((StarlightChunk) chunk).starlight$setBlockNibbles(block);
        return chunk;
    }

    private static SWMRNibbleArray uniformNibble(final int level) {
        final byte[] raw = new byte[SWMRNibbleArray.ARRAY_SIZE];
        final byte packed = (byte) ((level & 0xF) | ((level & 0xF) << 4));
        Arrays.fill(raw, packed);
        return SWMRNibbleArray.fromLoadedBytes(raw, 2);
    }

    @Test
    void rejectsNonStarlightOrUndersizedNeighborArraysFailClosed() {
        final ProtoChunk center = newChunk(0, 0);
        final ChunkAccess nonStarlight = Mockito.mock(ChunkAccess.class);
        assertFalse(StarLightReloadVerifier.verifyBorderSkirt(
            true, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(),
            ((StarlightChunk) center).starlight$getSkyNibbles(),
            ((StarlightChunk) center).starlight$getBlockNibbles(),
            nonStarlight, 1, 0, LIGHT_SECTIONS
        ));

        final ProtoChunk neighbor = newChunk(1, 0);
        ((StarlightChunk) neighbor).starlight$setSkyNibbles(new SWMRNibbleArray[1]); // shorter than LIGHT_SECTIONS
        assertFalse(StarLightReloadVerifier.verifyBorderSkirt(
            true, false, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(),
            ((StarlightChunk) center).starlight$getSkyNibbles(),
            ((StarlightChunk) center).starlight$getBlockNibbles(),
            neighbor, 1, 0, LIGHT_SECTIONS
        ));
    }

    @Test
    void verifiesConsistentBorderRejectsTransparentDiscontinuityAndAcceptsOpaqueWall() {
        final ProtoChunk center = newChunk(0, 0);
        final ProtoChunk neighbor = newChunk(1, 0);

        final SWMRNibbleArray[] centerSky = ((StarlightChunk) center).starlight$getSkyNibbles();
        final SWMRNibbleArray[] neighSky = ((StarlightChunk) neighbor).starlight$getSkyNibbles();
        final SWMRNibbleArray[] centerBlock = ((StarlightChunk) center).starlight$getBlockNibbles();
        final SWMRNibbleArray[] neighBlock = ((StarlightChunk) neighbor).starlight$getBlockNibbles();

        // Uniform shared full skylight on both sides passes O(1) fast-path
        centerSky[1] = SWMRNibbleArray.createSharedFull(2);
        neighSky[1] = SWMRNibbleArray.createSharedFull(2);
        assertTrue(StarLightReloadVerifier.verifyBorderSkirt(
            true, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(), centerSky, centerBlock, neighbor, 1, 0, LIGHT_SECTIONS
        ));

        // Discontinuity across transparent air (center x=15 has level 10, neighbor x=0 has level 0) must fail
        centerBlock[1] = uniformNibble(0);
        neighBlock[1] = uniformNibble(0);
        centerBlock[1].set(15, 4, 4, 10);
        assertFalse(StarLightReloadVerifier.verifyBorderSkirt(
            false, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(), centerSky, centerBlock, neighbor, 1, 0, LIGHT_SECTIONS
        ));

        // Placing an opaque stone wall at neighbor (0, 4, 4) absorbs the light drop -> border passes
        final LevelChunkSection neighSection = neighbor.getSection(0);
        neighSection.setBlockState(0, 4, 4, Blocks.STONE.defaultBlockState(), false);
        assertTrue(StarLightReloadVerifier.verifyBorderSkirt(
            false, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(), centerSky, centerBlock, neighbor, 1, 0, LIGHT_SECTIONS
        ));
    }

    @Test
    void enforcesDimLightSupportAtLevel1To0Border() {
        final ProtoChunk center = newChunk(0, 0);
        final ProtoChunk neighbor = newChunk(0, 1);

        final SWMRNibbleArray[] centerBlock = ((StarlightChunk) center).starlight$getBlockNibbles();
        final SWMRNibbleArray[] neighBlock = ((StarlightChunk) neighbor).starlight$getBlockNibbles();
        centerBlock[1] = uniformNibble(0);
        neighBlock[1] = uniformNibble(0);

        // Isolated level 1 at center z=15 facing neighbor z=0 (level 0) without any >=2 support fails
        centerBlock[1].set(5, 5, 15, 1);
        assertFalse(StarLightReloadVerifier.verifyBorderSkirt(
            false, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(),
            ((StarlightChunk) center).starlight$getSkyNibbles(),
            centerBlock, neighbor, 0, 1, LIGHT_SECTIONS
        ));

        // Adding inward support level 2 at (5, 5, 14) validates the level-1 border cell
        centerBlock[1].set(5, 5, 14, 2);
        assertTrue(StarLightReloadVerifier.verifyBorderSkirt(
            false, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(),
            ((StarlightChunk) center).starlight$getSkyNibbles(),
            centerBlock, neighbor, 0, 1, LIGHT_SECTIONS
        ));

        // Remove inward support and place a light-emitting block (torch) at (5, 5, 15) -> also valid for block light
        centerBlock[1].set(5, 5, 14, 0);
        center.getSection(0).setBlockState(5, 5, 15, Blocks.TORCH.defaultBlockState(), false);
        assertTrue(StarLightReloadVerifier.verifyBorderSkirt(
            false, true, MIN_LIGHT_SECTION, MIN_SECTION,
            center.getSections(),
            ((StarlightChunk) center).starlight$getSkyNibbles(),
            centerBlock, neighbor, 0, 1, LIGHT_SECTIONS
        ));
    }
}
