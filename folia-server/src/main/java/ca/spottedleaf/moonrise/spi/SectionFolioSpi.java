package ca.spottedleaf.moonrise.spi;

import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 canonical per-section folio descriptor contract unifying off-heap {@code ActiveSlab}
 * backing, uniform state, section epoch, packed block counts, compact flags, and version-neutral
 * {@link SectionBiomeView} ({@code goldleaf-ADR-048} {@code FOLIO-01}, {@code FOLIO-02},
 * {@code FOLIO-07}).
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-045, goldleaf-ADR-025, goldleaf-ADR-001
 * @trace S-001, S-002, S-004, S-005
 */
public interface SectionFolioSpi {

    int TIER_UNIFORM = 0;
    int TIER_COLD_OFFHEAP = 1;
    int TIER_HOT_MUTABLE = 2;

    @Nullable ColdSectionBackingSpi<BlockState> directBacking();

    @Nullable BlockState uniformState();

    int sectionEpoch();

    short nonEmptyBlockCount();

    short tickingBlockCount();

    short tickingFluidCount();

    short specialCollidingBlockCount();

    byte lightOpacityHint();

    int residencyTier();

    boolean hasSidecar();

    @Nullable SectionBiomeView biomeView();
}
