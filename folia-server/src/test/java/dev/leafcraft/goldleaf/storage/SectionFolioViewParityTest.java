package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.spottedleaf.moonrise.spi.ChunkSidecarTable;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionBiomeView;
import ca.spottedleaf.moonrise.spi.SectionFolioSpi;
import io.papermc.paper.spi.PaperWorldgenSpi;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Gate 2A verification for {@link SectionFolio}, lazy {@link ChunkSidecarTable}, and
 * version-neutral {@link SectionBiomeView} ({@code goldleaf-ADR-048} {@code FOLIO-01..03},
 * {@code FOLIO-07}).
 */
final class SectionFolioViewParityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    @SuppressWarnings("unchecked")
    void sectionFolioPacksCountsFlagsBackingAndBiomeViewsWithoutDrift() {
        final SectionFolio folio = new SectionFolio();
        assertEquals(SectionFolioSpi.TIER_UNIFORM, folio.residencyTier());
        assertEquals(Blocks.AIR.defaultBlockState(), folio.getBlockStateByIndex(0));
        assertFalse(folio.hasSidecar());

        // Uniform stone installation
        folio.setUniform(
            Blocks.STONE.defaultBlockState(),
            (short) 4096,
            (short) 0,
            (short) 0,
            (short) 0,
            LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING
        );
        assertEquals(4096, folio.nonEmptyBlockCount());
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, folio.lightOpacityHint());
        assertEquals(Blocks.STONE.defaultBlockState(), folio.getBlockStateByIndex(1234));
        assertEquals(1, folio.sectionEpoch());

        // Cold off-heap backing transition
        final ColdSectionBackingSpi<BlockState> cold = mock(ColdSectionBackingSpi.class);
        when(cold.getByIndex(42)).thenReturn(Blocks.DIAMOND_ORE.defaultBlockState());
        folio.setColdBacking(cold, (short) 2048, (short) 12, (short) 3, (short) 5, LevelChunkSection.LIGHT_OPACITY_HINT_MIXED);
        assertEquals(SectionFolioSpi.TIER_COLD_OFFHEAP, folio.residencyTier());
        assertEquals(2048, folio.nonEmptyBlockCount());
        assertEquals(12, folio.tickingBlockCount());
        assertEquals(3, folio.tickingFluidCount());
        assertEquals(5, folio.specialCollidingBlockCount());
        assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), folio.getBlockStateByIndex(42));

        // Sidecar bit flag & HOT_MUTABLE promotion
        folio.setHasSidecar(true);
        assertTrue(folio.hasSidecar());
        folio.promoteHotMutable((short) 2049, (short) 13, (short) 3, (short) 5);
        assertEquals(SectionFolioSpi.TIER_HOT_MUTABLE, folio.residencyTier());
        assertTrue(folio.hasSidecar());
        assertNull(folio.directBacking());
        assertNull(folio.uniformState());

        // Version-neutral SectionBiomeView supports both 4x4x4 quart (26.3) and 16x16x16 per-block (26.4)
        final Holder<Biome> plains = Holder.direct(mock(Biome.class));
        final Holder<Biome> desert = Holder.direct(mock(Biome.class));
        final PalettedContainerRO<Holder<Biome>> quartContainer = mock(PalettedContainerRO.class);
        when(quartContainer.get(1, 2, 3)).thenReturn(plains);
        final SectionBiomeView quartView = SectionBiomeView.ofQuartContainer(quartContainer);
        assertEquals(SectionBiomeView.Resolution.QUART_4X4X4, quartView.resolution());
        assertSame(plains, quartView.getBiomeAtLocalBlock(5, 9, 13));
        assertSame(plains, quartView.getBiomeAtQuart(1, 2, 3));

        final Holder<Biome>[] blockBiomes = new Holder[4096];
        java.util.Arrays.fill(blockBiomes, plains);
        blockBiomes[(3 << 8) | (2 << 4) | 1] = desert;
        final SectionBiomeView perBlockView = SectionBiomeView.ofPerBlockArray(blockBiomes);
        assertEquals(SectionBiomeView.Resolution.BLOCK_16X16X16, perBlockView.resolution());
        assertSame(desert, perBlockView.getBiomeAtLocalBlock(1, 3, 2));
        assertSame(plains, perBlockView.getBiomeAtLocalBlock(0, 0, 0));
        assertFalse(perBlockView.isUniform());
        folio.setBiomeView(perBlockView);
        assertSame(perBlockView, folio.biomeView());
    }

    @Test
    void chunkSidecarTableAllocatesZeroObjectsOnColdChunksAndSupportsSparseMetadata() {
        final LevelHeightAccessor height = LevelHeightAccessor.create(-64, 384);
        final LevelChunkSection[] sections = new LevelChunkSection[height.getSectionsCount()];
        for (int i = 0; i < sections.length; i++) {
            sections[i] = mock(LevelChunkSection.class);
        }
        final ProtoChunk coldChunk = new ProtoChunk(
            new ChunkPos(0, 0),
            UpgradeData.EMPTY,
            sections,
            new ProtoChunkTicks<>(),
            new ProtoChunkTicks<>(),
            height,
            null,
            null
        );

        // Cold chunk allocates zero sidecar table on construction and reads (FOLIO-03)
        assertFalse(coldChunk.goldleaf$hasSidecarTable(), "Cold chunk must pay zero sidecar allocation");
        assertFalse(coldChunk.goldleaf$isGeneratedFresh());
        assertFalse(coldChunk.goldleaf$isPostGenModified());
        assertFalse(coldChunk.goldleaf$isGpuFeaturesApplied());
        assertFalse(coldChunk.goldleaf$hasVramPrecomputedLight());
        assertEquals(-1, coldChunk.goldleaf$getWaveSlotId());
        assertEquals(-1, coldChunk.goldleaf$takeWaveSlotId());
        assertNull(coldChunk.goldleaf$consumeVramPrecomputedLight());
        assertFalse(coldChunk.goldleaf$hasSidecarTable(), "Read-only queries must not allocate ChunkSidecarTable");

        // Writing metadata allocates lazily once
        coldChunk.goldleaf$markGeneratedFresh();
        assertTrue(coldChunk.goldleaf$hasSidecarTable());
        assertTrue(coldChunk.goldleaf$isGeneratedFresh());
        assertFalse(coldChunk.goldleaf$isPostGenModified());

        coldChunk.goldleaf$markPostGenModified();
        assertTrue(coldChunk.goldleaf$isPostGenModified());
        coldChunk.goldleaf$markGpuFeaturesApplied();
        assertTrue(coldChunk.goldleaf$isGpuFeaturesApplied());

        coldChunk.goldleaf$setWaveSlotId(17);
        assertEquals(17, coldChunk.goldleaf$getWaveSlotId());
        assertEquals(17, coldChunk.goldleaf$takeWaveSlotId());
        assertEquals(-1, coldChunk.goldleaf$getWaveSlotId());

        final PaperWorldgenSpi.PrecomputedChunkLight light = new PaperWorldgenSpi.PrecomputedChunkLight(
            1, false, new byte[1], 0, new byte[2048], 0, null, 0
        );
        coldChunk.goldleaf$setVramPrecomputedLight(light);
        assertTrue(coldChunk.goldleaf$hasVramPrecomputedLight());
        assertSame(light, coldChunk.goldleaf$consumeVramPrecomputedLight());
        assertFalse(coldChunk.goldleaf$hasVramPrecomputedLight());

        // Sparse per-section sidecar slots
        final ChunkSidecarTable table = coldChunk.goldleaf$getSidecarTableIfPresent();
        assertNotNull(table);
        assertEquals(0, table.allocatedSectionSidecarCount());
        table.setSectionSidecar(24, 5, "path-cache-sec5");
        assertEquals(1, table.allocatedSectionSidecarCount());
        assertEquals("path-cache-sec5", table.getSectionSidecar(5));
        assertNull(table.getSectionSidecar(6));
    }
}
