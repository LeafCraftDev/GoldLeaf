package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionBiomeView;
import ca.spottedleaf.moonrise.spi.SectionFolioSpi;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * Linux {@code struct folio}-inspired canonical per-section descriptor unifying section backing,
 * uniform state, mutation epoch, packed 4x16-bit block counts, compact inline flags, and
 * version-neutral {@link SectionBiomeView} ({@code goldleaf-ADR-048} {@code FOLIO-01},
 * {@code FOLIO-02}, {@code FOLIO-07}).
 *
 * <p>Packs {@code nonEmptyBlockCount}, {@code tickingBlockCount}, {@code tickingFluidCount}, and
 * {@code specialCollidingBlockCount} into one 64-bit word and packs {@code lightOpacityHint}
 * (2 bits), {@code residencyTier} (2 bits), and {@code hasSidecar} (1 bit) into one {@code byte},
 * preventing shadow-count drift across wrapper layers.</p>
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-045, goldleaf-ADR-040, goldleaf-ADR-025
 * @trace S-001, S-002, S-004, S-005
 */
public final class SectionFolio implements SectionFolioSpi {

    private static final int OPACITY_MASK = 0x03;
    private static final int TIER_SHIFT = 2;
    private static final int TIER_MASK = 0x03;
    private static final int FLAG_HAS_SIDECAR = 1 << 4;
    private static final AtomicIntegerFieldUpdater<SectionFolio> SECTION_EPOCH_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(SectionFolio.class, "sectionEpoch");

    private volatile @Nullable ColdSectionBackingSpi<BlockState> directBacking;
    private volatile @Nullable BlockState uniformState;
    private volatile int sectionEpoch;
    private volatile long packedCounts;
    private volatile byte flags;
    private volatile @Nullable SectionBiomeView biomeView;

    public SectionFolio() {
        this.uniformState = Blocks.AIR.defaultBlockState();
        this.flags = packFlags(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, TIER_UNIFORM, false);
    }

    public static long packCounts(
        final short nonEmpty,
        final short tickingBlock,
        final short tickingFluid,
        final short specialColliding
    ) {
        return ((long) (nonEmpty & 0xFFFF))
            | (((long) (tickingBlock & 0xFFFF)) << 16)
            | (((long) (tickingFluid & 0xFFFF)) << 32)
            | (((long) (specialColliding & 0xFFFF)) << 48);
    }

    public static byte packFlags(final byte lightOpacityHint, final int residencyTier, final boolean hasSidecar) {
        final int bits = (lightOpacityHint & OPACITY_MASK)
            | ((residencyTier & TIER_MASK) << TIER_SHIFT)
            | (hasSidecar ? FLAG_HAS_SIDECAR : 0);
        return (byte) bits;
    }

    /**
     * Captures a canonical {@link SectionFolio} snapshot synchronized with an existing
     * {@link LevelChunkSection} ({@code FOLIO-01}, {@code FOLIO-02}).
     */
    public static SectionFolio fromSection(final LevelChunkSection section) {
        Objects.requireNonNull(section, "section");
        final SectionFolio folio = new SectionFolio();
        folio.syncFromSection(section);
        return folio;
    }

    public void syncFromSection(final LevelChunkSection section) {
        Objects.requireNonNull(section, "section");
        final ColdSectionBackingSpi<BlockState> backing = section.paper$getDirectBacking();
        final BlockState uniform = section.paper$getUniformState();
        final int tier;
        if (backing != null) {
            tier = TIER_COLD_OFFHEAP;
        } else if (uniform != null) {
            tier = TIER_UNIFORM;
        } else {
            tier = TIER_HOT_MUTABLE;
        }
        this.directBacking = backing;
        this.uniformState = uniform;
        this.sectionEpoch = section.paper$getSectionEpoch();
        final short nonEmpty = section.hasOnlyAir() ? (short) 0 : (short) 1;
        final short tickingBlocks = section.isRandomlyTickingBlocks() ? (short) 1 : (short) 0;
        final short tickingFluids = section.isRandomlyTickingFluids() ? (short) 1 : (short) 0;
        final short specialColliding = section.moonrise$hasSpecialCollidingBlocks() ? (short) 1 : (short) 0;
        this.packedCounts = packCounts(nonEmpty, tickingBlocks, tickingFluids, specialColliding);
        this.flags = packFlags(section.goldleaf$lightOpacityHint(), tier, hasSidecar());
        if (section.getBiomes() != null) {
            this.biomeView = SectionBiomeView.ofQuartContainer(section.getBiomes());
        }
    }

    public void setUniform(
        final BlockState state,
        final short nonEmptyCount,
        final short tickingBlockCount,
        final short tickingFluidCount,
        final short specialCollidingCount,
        final byte lightOpacityHint
    ) {
        this.directBacking = null;
        this.uniformState = Objects.requireNonNull(state, "state");
        this.packedCounts = packCounts(nonEmptyCount, tickingBlockCount, tickingFluidCount, specialCollidingCount);
        this.flags = packFlags(lightOpacityHint, TIER_UNIFORM, hasSidecar());
        SECTION_EPOCH_UPDATER.incrementAndGet(this);
    }

    public void setColdBacking(
        final ColdSectionBackingSpi<BlockState> backing,
        final short nonEmptyCount,
        final short tickingBlockCount,
        final short tickingFluidCount,
        final short specialCollidingCount,
        final byte lightOpacityHint
    ) {
        this.uniformState = null;
        this.directBacking = Objects.requireNonNull(backing, "backing");
        this.packedCounts = packCounts(nonEmptyCount, tickingBlockCount, tickingFluidCount, specialCollidingCount);
        this.flags = packFlags(lightOpacityHint, TIER_COLD_OFFHEAP, hasSidecar());
        SECTION_EPOCH_UPDATER.incrementAndGet(this);
    }

    public void promoteHotMutable(
        final short nonEmptyCount,
        final short tickingBlockCount,
        final short tickingFluidCount,
        final short specialCollidingCount
    ) {
        this.directBacking = null;
        this.uniformState = null;
        this.packedCounts = packCounts(nonEmptyCount, tickingBlockCount, tickingFluidCount, specialCollidingCount);
        this.flags = packFlags(LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, TIER_HOT_MUTABLE, hasSidecar());
        SECTION_EPOCH_UPDATER.incrementAndGet(this);
    }

    public void setHasSidecar(final boolean hasSidecar) {
        this.flags = packFlags(lightOpacityHint(), residencyTier(), hasSidecar);
    }

    public void setBiomeView(final @Nullable SectionBiomeView biomeView) {
        this.biomeView = biomeView;
    }

    public BlockState getBlockStateByIndex(final int localIndex) {
        final BlockState uniform = this.uniformState;
        if (uniform != null) {
            return uniform;
        }
        final ColdSectionBackingSpi<BlockState> backing = this.directBacking;
        if (backing != null) {
            return backing.getByIndex(localIndex);
        }
        return Blocks.AIR.defaultBlockState();
    }

    @Override
    public @Nullable ColdSectionBackingSpi<BlockState> directBacking() {
        return this.directBacking;
    }

    @Override
    public @Nullable BlockState uniformState() {
        return this.uniformState;
    }

    @Override
    public int sectionEpoch() {
        return this.sectionEpoch;
    }

    @Override
    public short nonEmptyBlockCount() {
        return (short) (this.packedCounts & 0xFFFFL);
    }

    @Override
    public short tickingBlockCount() {
        return (short) ((this.packedCounts >>> 16) & 0xFFFFL);
    }

    @Override
    public short tickingFluidCount() {
        return (short) ((this.packedCounts >>> 32) & 0xFFFFL);
    }

    @Override
    public short specialCollidingBlockCount() {
        return (short) ((this.packedCounts >>> 48) & 0xFFFFL);
    }

    @Override
    public byte lightOpacityHint() {
        return (byte) (this.flags & OPACITY_MASK);
    }

    @Override
    public int residencyTier() {
        return (this.flags >>> TIER_SHIFT) & TIER_MASK;
    }

    @Override
    public boolean hasSidecar() {
        return (this.flags & FLAG_HAS_SIDECAR) != 0;
    }

    @Override
    public @Nullable SectionBiomeView biomeView() {
        return this.biomeView;
    }
}
