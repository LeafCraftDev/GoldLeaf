package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.IdMap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-{@code snapshotCopy()}, zero-{@code Cleaner} off-tick chunk wire lease captured
 * transactionally on the owning Folia region {@code TickThread} under a single chunk-level
 * {@link QsbrReclaimer.EpochPinCounter} ({@code goldleaf-ADR-045} ZCR-04, {@code S-002},
 * {@code F-001}).
 *
 * <p>Each {@link GoldLeafOffHeapBlockSectionBacking} section holds a pinned
 * {@link GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot} (strong {@code SlabSliceView} reference
 * + {@code ActiveSlab} I/O pin + {@code frozenEpoch}-stamped {@code OffHeapDirtyOverlay} address),
 * while all section biomes are serialized once into a single compact immutable {@code byte[]}
 * (zero per-section {@code PalettedContainer<Holder<Biome>>} copies). {@link #release()} is
 * strictly idempotent via {@link AtomicBoolean}.</p>
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-031, goldleaf-ADR-040
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class ChunkWireLease implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkWireLease.class);

    private final QsbrReclaimer.EpochPinCounter epochPin;
    private final int sectionCount;
    private final short[] nonEmptyCounts;
    private final short[] fluidCounts;
    private final GoldLeafOffHeapBlockSectionBacking.@Nullable WireLeaseSlot[] offHeapSlots;
    private final @Nullable ColdSectionBackingSpi<BlockState>[] legacyColdSnapshots;
    private final @Nullable PalettedContainer<BlockState>[] hotStateSnapshots;
    private final int[] uniformStateIds;
    private final @Nullable IdMap<BlockState> blockGlobalMap;
    private final byte[] packedBiomeBytes;
    private final int[] biomeOffsets;
    private final int[] biomeLengths;
    private final AtomicBoolean released = new AtomicBoolean(false);

    ChunkWireLease(
        final QsbrReclaimer.EpochPinCounter epochPin,
        final int sectionCount,
        final short[] nonEmptyCounts,
        final short[] fluidCounts,
        final GoldLeafOffHeapBlockSectionBacking.@Nullable WireLeaseSlot[] offHeapSlots,
        final @Nullable ColdSectionBackingSpi<BlockState>[] legacyColdSnapshots,
        final @Nullable PalettedContainer<BlockState>[] hotStateSnapshots,
        final int[] uniformStateIds,
        final @Nullable IdMap<BlockState> blockGlobalMap,
        final byte[] packedBiomeBytes,
        final int[] biomeOffsets,
        final int[] biomeLengths
    ) {
        this.epochPin = epochPin;
        this.sectionCount = sectionCount;
        this.nonEmptyCounts = nonEmptyCounts;
        this.fluidCounts = fluidCounts;
        this.offHeapSlots = offHeapSlots;
        this.legacyColdSnapshots = legacyColdSnapshots;
        this.hotStateSnapshots = hotStateSnapshots;
        this.uniformStateIds = uniformStateIds;
        this.blockGlobalMap = blockGlobalMap;
        this.packedBiomeBytes = packedBiomeBytes;
        this.biomeOffsets = biomeOffsets;
        this.biomeLengths = biomeLengths;
    }

    public int sectionCount() {
        return this.sectionCount;
    }

    public long leaseEpoch() {
        return this.epochPin.epoch();
    }

    public boolean isReleased() {
        return this.released.get();
    }

    short nonEmptyCount(final int idx) {
        return this.nonEmptyCounts[idx];
    }

    short fluidCount(final int idx) {
        return this.fluidCounts[idx];
    }

    GoldLeafOffHeapBlockSectionBacking.@Nullable WireLeaseSlot offHeapSlot(final int idx) {
        return this.offHeapSlots[idx];
    }

    @Nullable ColdSectionBackingSpi<BlockState> legacyColdSnapshot(final int idx) {
        return this.legacyColdSnapshots[idx];
    }

    @Nullable PalettedContainer<BlockState> hotStateSnapshot(final int idx) {
        return this.hotStateSnapshots[idx];
    }

    int uniformStateId(final int idx) {
        return this.uniformStateIds[idx];
    }

    @Nullable IdMap<BlockState> blockGlobalMap() {
        return this.blockGlobalMap;
    }

    byte[] packedBiomeBytes() {
        return this.packedBiomeBytes;
    }

    int biomeOffset(final int idx) {
        return this.biomeOffsets[idx];
    }

    int biomeLength(final int idx) {
        return this.biomeLengths[idx];
    }

    /**
     * Releases all pinned {@code ActiveSlab} slices, any legacy cold snapshots, and the chunk-level
     * {@link QsbrReclaimer.EpochPinCounter} exactly once ({@code S-002}, {@code S-004}).
     */
    public void release() {
        if (!this.released.compareAndSet(false, true)) {
            return;
        }
        unwindAll(this.offHeapSlots, this.legacyColdSnapshots, this.sectionCount, this.epochPin);
    }

    @Override
    public void close() {
        this.release();
    }

    /**
     * Transactional unwind helper shared by partial-capture rollback and {@link #release()} so
     * an exception in one slot release can never leak subsequent slab pins or the QSBR epoch pin
     * ({@code S-002}, {@code S-004}).
     */
    static void unwindAll(
        final GoldLeafOffHeapBlockSectionBacking.@Nullable WireLeaseSlot[] offHeapSlots,
        final @Nullable ColdSectionBackingSpi<BlockState>[] legacyColdSnapshots,
        final int count,
        final QsbrReclaimer.@Nullable EpochPinCounter epochPin
    ) {
        for (int i = 0; i < count; i++) {
            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = offHeapSlots[i];
            if (slot != null) {
                offHeapSlots[i] = null;
                try {
                    slot.release();
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-ChunkWireLease S-002] Failed to release off-heap wire slot {}", i, t);
                }
            }
            final ColdSectionBackingSpi<BlockState> legacy = legacyColdSnapshots[i];
            if (legacy != null) {
                legacyColdSnapshots[i] = null;
                try {
                    legacy.releaseSnapshotLease();
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-ChunkWireLease S-002] Failed to release legacy cold snapshot {}", i, t);
                }
            }
        }
        if (epochPin != null) {
            try {
                QsbrReclaimer.releaseAsyncLease(epochPin);
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-ChunkWireLease S-002] Failed to release QSBR EpochPinCounter", t);
            }
        }
    }
}
