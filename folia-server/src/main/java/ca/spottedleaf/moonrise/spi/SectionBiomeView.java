package ca.spottedleaf.moonrise.spi;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.jspecify.annotations.Nullable;

/**
 * Version-neutral per-section biome view abstracting {@code 4x4x4} quart biomes ({@code MC 26.3})
 * and {@code 16x16x16} per-block biomes ({@code MC 26.4+}) behind one Layer 1 SPI contract
 * ({@code goldleaf-ADR-025}, {@code goldleaf-ADR-048} {@code FOLIO-07}).
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-025, goldleaf-ADR-001
 * @trace S-001, S-004, S-005
 */
public interface SectionBiomeView {

    enum Resolution {
        QUART_4X4X4(4, 2),
        BLOCK_16X16X16(16, 0);

        private final int axisSize;
        private final int blockToEntryShift;

        Resolution(final int axisSize, final int blockToEntryShift) {
            this.axisSize = axisSize;
            this.blockToEntryShift = blockToEntryShift;
        }

        public int axisSize() {
            return this.axisSize;
        }

        public int blockToEntryShift() {
            return this.blockToEntryShift;
        }
    }

    Resolution resolution();

    @Nullable Holder<Biome> getBiomeAtLocalBlock(int localX, int localY, int localZ);

    @Nullable Holder<Biome> getBiomeAtQuart(int qx, int qy, int qz);

    boolean isUniform();

    /**
     * Wraps a {@code MC 26.3} {@code 4x4x4} quart {@link PalettedContainerRO} with zero copies.
     *
     * @param container quart biome container backing the section
     * @return a quart-resolution {@link SectionBiomeView}
     */
    static SectionBiomeView ofQuartContainer(final PalettedContainerRO<Holder<Biome>> container) {
        return new QuartContainerView(container);
    }

    /**
     * Wraps a {@code MC 26.4+} {@code 16x16x16} per-block biome array ({@code y<<8 | z<<4 | x}).
     *
     * @param perBlockBiomes 4096-entry per-block biome array
     * @return a per-block-resolution {@link SectionBiomeView}
     * @throws IllegalArgumentException if {@code perBlockBiomes.length != 4096}
     */
    static SectionBiomeView ofPerBlockArray(final Holder<Biome>[] perBlockBiomes) {
        if (perBlockBiomes.length != 4096) {
            throw new IllegalArgumentException("Expected 4096 per-block biomes, got " + perBlockBiomes.length);
        }
        return new PerBlockArrayView(perBlockBiomes);
    }

    final class QuartContainerView implements SectionBiomeView {
        private final PalettedContainerRO<Holder<Biome>> container;

        QuartContainerView(final PalettedContainerRO<Holder<Biome>> container) {
            this.container = container;
        }

        @Override
        public Resolution resolution() {
            return Resolution.QUART_4X4X4;
        }

        @Override
        public Holder<Biome> getBiomeAtLocalBlock(final int localX, final int localY, final int localZ) {
            return this.container.get((localX & 15) >> 2, (localY & 15) >> 2, (localZ & 15) >> 2);
        }

        @Override
        public Holder<Biome> getBiomeAtQuart(final int qx, final int qy, final int qz) {
            return this.container.get(qx & 3, qy & 3, qz & 3);
        }

        @Override
        public boolean isUniform() {
            if (this.container instanceof PalettedContainer<Holder<Biome>> pc) {
                return pc.data.palette().getSize() <= 1;
            }
            return false;
        }
    }

    final class PerBlockArrayView implements SectionBiomeView {
        private final Holder<Biome>[] biomes;

        PerBlockArrayView(final Holder<Biome>[] biomes) {
            this.biomes = biomes;
        }

        @Override
        public Resolution resolution() {
            return Resolution.BLOCK_16X16X16;
        }

        @Override
        public Holder<Biome> getBiomeAtLocalBlock(final int localX, final int localY, final int localZ) {
            return this.biomes[((localY & 15) << 8) | ((localZ & 15) << 4) | (localX & 15)];
        }

        @Override
        public Holder<Biome> getBiomeAtQuart(final int qx, final int qy, final int qz) {
            return this.getBiomeAtLocalBlock((qx & 3) << 2, (qy & 3) << 2, (qz & 3) << 2);
        }

        @Override
        public boolean isUniform() {
            final Holder<Biome> first = this.biomes[0];
            for (int i = 1; i < this.biomes.length; i++) {
                if (this.biomes[i] != first) {
                    return false;
                }
            }
            return true;
        }
    }
}
