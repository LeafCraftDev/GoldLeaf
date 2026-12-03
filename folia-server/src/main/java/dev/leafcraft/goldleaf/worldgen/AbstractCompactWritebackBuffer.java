package dev.leafcraft.goldleaf.worldgen;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Shared off-heap direct {@link ByteBuffer} lifecycle, metadata accessors, and uniform-section
 * installation helpers for compact GPU writeback buffers ({@code goldleaf-ADR-017}).
 */
abstract class AbstractCompactWritebackBuffer {

    public static final int META_SHORTS_PER_SECTION = 4;
    public static final int META_BYTES_PER_SECTION = META_SHORTS_PER_SECTION * Short.BYTES;

    private final int wordBytesPerSection;
    private int capacitySections;
    protected ByteBuffer wordsDirectBuffer;
    protected ByteBuffer metaDirectBuffer;
    private ShortBuffer metaShortView;

    protected AbstractCompactWritebackBuffer(final int initialSectionCapacity, final int wordBytesPerSection) {
        if (initialSectionCapacity <= 0) {
            throw new IllegalArgumentException("initialSectionCapacity must be > 0");
        }
        this.wordBytesPerSection = wordBytesPerSection;
        allocate(initialSectionCapacity);
    }

    /**
     * Ensures off-heap capacity for {@code batchCount * sectionCount} sections, growing lazily
     * only when a larger wave is dispatched.
     */
    public void ensureCapacity(final int batchCount, final int sectionCount) {
        if (batchCount <= 0 || sectionCount <= 0) {
            throw new IllegalArgumentException("batchCount and sectionCount must be > 0");
        }
        final int requiredSections = Math.multiplyExact(batchCount, sectionCount);
        if (requiredSections > this.capacitySections) {
            allocate(requiredSections);
        }
    }

    private void allocate(final int sections) {
        final int wordBytes = Math.multiplyExact(sections, this.wordBytesPerSection);
        final int metaBytes = Math.multiplyExact(sections, META_BYTES_PER_SECTION);
        this.wordsDirectBuffer = ByteBuffer.allocateDirect(wordBytes).order(ByteOrder.LITTLE_ENDIAN);
        this.metaDirectBuffer = ByteBuffer.allocateDirect(metaBytes).order(ByteOrder.LITTLE_ENDIAN);
        this.metaShortView = this.metaDirectBuffer.asShortBuffer();
        this.capacitySections = sections;
        onAllocated(this.wordsDirectBuffer);
    }

    protected abstract void onAllocated(ByteBuffer wordsBuffer);

    public int capacitySections() {
        return this.capacitySections;
    }

    public ByteBuffer wordsDirectBuffer() {
        return this.wordsDirectBuffer;
    }

    public ByteBuffer metaDirectBuffer() {
        return this.metaDirectBuffer;
    }

    public int nonEmptyCount(final int globalSectionIndex) {
        return this.metaShortView.get(globalSectionIndex << 2) & 0xFFFF;
    }

    public int fluidCount(final int globalSectionIndex) {
        return this.metaShortView.get((globalSectionIndex << 2) + 1) & 0xFFFF;
    }

    protected final int rawCodeMask(final int globalSectionIndex) {
        return this.metaShortView.get((globalSectionIndex << 2) + 2) & 0xFFFF;
    }

    protected final int uniformCodeFromMask(final int mask) {
        if (Integer.bitCount(mask) == 1) {
            return Integer.numberOfTrailingZeros(mask);
        }
        return -1;
    }

    static void installUniformBlockSection(
        final LevelChunkSection section,
        final BlockState state,
        final boolean nonAir,
        final boolean fluid,
        final boolean tickingFluid
    ) {
        final short nonEmptyCount = nonAir ? (short) 4096 : (short) 0;
        final short fluidCount = fluid ? (short) 4096 : (short) 0;
        final short tickingFluidCount = tickingFluid ? (short) 4096 : (short) 0;
        if (!section.paper$installUniformBlockSection(state, nonEmptyCount, fluidCount, tickingFluidCount)) {
            for (int ly = 15; ly >= 0; ly--) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        section.setBlockState(lx, ly, lz, state, false);
                    }
                }
            }
        }
    }

    static boolean isDirectFlatColdBackingEnabled() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null || !cfg.storage.lcaNativeSectionBacking) {
            return false;
        }
        return !("mode-b".equalsIgnoreCase(cfg.storage.lcaMode)
            || "archival".equalsIgnoreCase(cfg.storage.lcaMode)
            || cfg.storage.lcaModeBLcd2);
    }

    static int resolveUniformHeightmap(
        final Heightmap heightmap,
        final int[] pendingRow,
        int remaining,
        final int topHeight
    ) {
        for (int lz = 0; lz < 16 && remaining > 0; lz++) {
            int rowMask = pendingRow[lz];
            if (rowMask == 0) {
                continue;
            }
            while (rowMask != 0) {
                final int lx = Integer.numberOfTrailingZeros(rowMask);
                rowMask &= rowMask - 1;
                heightmap.paper$setHeightBulk(lx, lz, topHeight);
                remaining--;
            }
            pendingRow[lz] = 0;
        }
        return remaining;
    }
}
