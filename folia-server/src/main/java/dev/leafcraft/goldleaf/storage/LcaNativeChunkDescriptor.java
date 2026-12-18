package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.list.ShortList;
import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Cleaner;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 compact chunk-level sparse residency descriptor implementing
 * {@link SparseLcaChunkDescriptorSpi} ({@code goldleaf-ADR-040}).
 *
 * <p>Stores per-section off-heap `.lca` backings, uniform block states, bitmasks, block/fluid/ticking
 * counts, lazy {@link ShortList} ticking lists, compact biomes (single {@link Holder} ref for
 * uniform sections; {@code 64 B} palette-index array + local palette for mixed sections), and a
 * single contiguous off-heap {@link NativeOffHeapAllocator.NativeBlock} holding all raw
 * {@code 2,048}-byte Starlight light layers. All off-heap light memory is reference-counted and
 * released deterministically on chunk unload or full Starlight materialization, with a
 * {@link Cleaner} safety net ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-040, goldleaf-ADR-001, goldleaf-ADR-030
 * @trace S-002, S-004, S-005, F-001
 */
public final class LcaNativeChunkDescriptor implements SparseLcaChunkDescriptorSpi {

    private static final Cleaner LIGHT_CLEANER = Cleaner.create();
    private static final VarHandle BACKINGS_VH =
        MethodHandles.arrayElementVarHandle(ColdSectionBackingSpi[].class);

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final FluidState EMPTY_FLUID = Fluids.EMPTY.defaultFluidState();

    // Starlight SWMRNibbleArray state constants (mirrored from SWMRNibbleArray)
    private static final int STARLIGHT_STATE_NULL = 0;
    private static final int STARLIGHT_STATE_UNINIT = 1;
    private static final int STARLIGHT_STATE_INIT = 2;
    private static final int STARLIGHT_STATE_HIDDEN = 3;

    // Compact per-section light encoding
    private static final byte LIGHT_CODE_NULL = 0;
    private static final byte LIGHT_CODE_UNINIT = 1;
    private static final byte LIGHT_CODE_UNIFORM_BASE = 2;          // 2..17  -> INIT uniform 0..15
    private static final byte LIGHT_CODE_HIDDEN_UNIFORM_BASE = 18;  // 18..33 -> HIDDEN uniform 0..15
    private static final byte LIGHT_CODE_RAW_INIT = 34;             // 2048 B in lightNativeBlock, INIT
    private static final byte LIGHT_CODE_RAW_HIDDEN = 35;           // 2048 B in lightNativeBlock, HIDDEN

    private final int sectionCount;
    private final ColdSectionBackingSpi<BlockState>[] directBackings;
    private final @Nullable BlockState[] uniformStates;
    private final short[] nonEmptyCounts;
    private final short[] fluidCounts;
    private final short[] tickingCounts;
    private final short[] tickingFluidCounts;
    private final short[] specialCounts;
    private final byte[] lightOpacityHints;
    private final int[] sectionEpochs;
    private final @Nullable ShortList[] tickingBlockLists;

    private int nonEmptySectionBitmask;
    private int fluidSectionBitmask;
    private int tickingSectionBitmask;
    private int specialCollidingSectionBitmask;

    // Compact biome storage: uniformBiomes[i] != null => uniform; otherwise mixedBiomePalettes[i] + mixedBiomeIndices64[i]
    private final Holder<Biome> defaultBiome;
    private final @Nullable Holder<Biome>[] uniformBiomes;
    private @Nullable Holder<Biome>[][] mixedBiomePalettes;
    private byte @Nullable [][] mixedBiomeIndices64;

    // Compact Starlight light storage (optional; active only when constructed with compact light)
    private final int lightSectionCount;
    private final byte @Nullable [] blockLightCodes;
    private final byte @Nullable [] skyLightCodes;
    private final int @Nullable [] blockLightOffsets;
    private final int @Nullable [] skyLightOffsets;
    private final @Nullable LightNativeHolder lightHolder;
    private final Cleaner.@Nullable Cleanable lightCleanable;
    private final Object lightMaterializeLock = new Object();
    private volatile boolean blockLightMaterialized;
    private volatile boolean skyLightMaterialized;
    private final AtomicBoolean resourcesReleased = new AtomicBoolean(false);

    private static final class LightNativeHolder implements Runnable {
        private final NativeOffHeapAllocator.NativeBlock block;
        private final AtomicInteger refCount = new AtomicInteger(1);
        private final AtomicBoolean ownerReleased = new AtomicBoolean(false);
        private final AtomicBoolean freed = new AtomicBoolean(false);

        LightNativeHolder(final NativeOffHeapAllocator.NativeBlock block) {
            this.block = block;
        }

        boolean tryPin() {
            while (true) {
                final int cur = this.refCount.get();
                if (cur <= 0) {
                    return false;
                }
                if (this.refCount.compareAndSet(cur, cur + 1)) {
                    return true;
                }
            }
        }

        void unpin() {
            if (this.refCount.decrementAndGet() == 0) {
                freeOnce();
            }
        }

        void releaseOwner() {
            if (this.ownerReleased.compareAndSet(false, true)) {
                unpin();
            }
        }

        MemorySegment segment() {
            return this.block.segment();
        }

        @Override
        public void run() {
            freeOnce();
        }

        private void freeOnce() {
            if (this.freed.compareAndSet(false, true)) {
                this.block.freeNow();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private LcaNativeChunkDescriptor(
        final int sectionCount,
        final ColdSectionBackingSpi<BlockState>[] directBackings,
        final @Nullable BlockState[] uniformStates,
        final short[] nonEmptyCounts,
        final short[] fluidCounts,
        final short[] tickingCounts,
        final short[] tickingFluidCounts,
        final short[] specialCounts,
        final byte[] lightOpacityHints,
        final @Nullable ShortList[] tickingBlockLists,
        final Holder<Biome> defaultBiome,
        final @Nullable Holder<Biome>[] uniformBiomes,
        final @Nullable Holder<Biome>[][] mixedBiomePalettes,
        final byte @Nullable [][] mixedBiomeIndices64,
        final int lightSectionCount,
        final byte @Nullable [] blockLightCodes,
        final byte @Nullable [] skyLightCodes,
        final int @Nullable [] blockLightOffsets,
        final int @Nullable [] skyLightOffsets,
        final NativeOffHeapAllocator.@Nullable NativeBlock lightNativeBlock,
        final boolean hasCompactBlockLight,
        final boolean hasCompactSkyLight
    ) {
        this.sectionCount = sectionCount;
        this.directBackings = directBackings;
        this.uniformStates = uniformStates;
        this.nonEmptyCounts = nonEmptyCounts;
        this.fluidCounts = fluidCounts;
        this.tickingCounts = tickingCounts;
        this.tickingFluidCounts = tickingFluidCounts;
        this.specialCounts = specialCounts;
        this.lightOpacityHints = lightOpacityHints;
        this.sectionEpochs = new int[sectionCount];
        this.tickingBlockLists = tickingBlockLists;
        this.defaultBiome = Objects.requireNonNull(defaultBiome, "defaultBiome");
        this.uniformBiomes = uniformBiomes;
        this.mixedBiomePalettes = mixedBiomePalettes;
        this.mixedBiomeIndices64 = mixedBiomeIndices64;
        this.lightSectionCount = lightSectionCount;
        this.blockLightCodes = blockLightCodes;
        this.skyLightCodes = skyLightCodes;
        this.blockLightOffsets = blockLightOffsets;
        this.skyLightOffsets = skyLightOffsets;
        this.blockLightMaterialized = !hasCompactBlockLight;
        this.skyLightMaterialized = !hasCompactSkyLight;

        if (lightNativeBlock != null) {
            this.lightHolder = new LightNativeHolder(lightNativeBlock);
            this.lightCleanable = LIGHT_CLEANER.register(this, this.lightHolder);
        } else {
            this.lightHolder = null;
            this.lightCleanable = null;
        }

        recomputeBitmasks();
    }

    private void recomputeBitmasks() {
        int ne = 0;
        int fl = 0;
        int tk = 0;
        int sp = 0;
        final int limit = Math.min(this.sectionCount, 32);
        for (int i = 0; i < limit; i++) {
            final int bit = 1 << i;
            if (this.nonEmptyCounts[i] != 0) {
                ne |= bit;
            }
            if (this.fluidCounts[i] != 0) {
                fl |= bit;
            }
            if (this.tickingCounts[i] != 0) {
                tk |= bit;
            }
            if (this.specialCounts[i] != 0) {
                sp |= bit;
            }
        }
        this.nonEmptySectionBitmask = ne;
        this.fluidSectionBitmask = fl;
        this.tickingSectionBitmask = tk;
        this.specialCollidingSectionBitmask = sp;
    }

    private void updateSectionBitmasks(final int sectionIdx) {
        if (sectionIdx < 0 || sectionIdx >= 32) {
            return;
        }
        final int bit = 1 << sectionIdx;
        if (this.nonEmptyCounts[sectionIdx] != 0) {
            this.nonEmptySectionBitmask |= bit;
        } else {
            this.nonEmptySectionBitmask &= ~bit;
        }
        if (this.fluidCounts[sectionIdx] != 0) {
            this.fluidSectionBitmask |= bit;
        } else {
            this.fluidSectionBitmask &= ~bit;
        }
        if (this.tickingCounts[sectionIdx] != 0) {
            this.tickingSectionBitmask |= bit;
        } else {
            this.tickingSectionBitmask &= ~bit;
        }
        if (this.specialCounts[sectionIdx] != 0) {
            this.specialCollidingSectionBitmask |= bit;
        } else {
            this.specialCollidingSectionBitmask &= ~bit;
        }
    }

    @Override
    public int sectionCount() {
        return this.sectionCount;
    }

    @Override
    public int nonEmptySectionBitmask() {
        return this.nonEmptySectionBitmask;
    }

    @Override
    public int fluidSectionBitmask() {
        return this.fluidSectionBitmask;
    }

    @Override
    public int tickingSectionBitmask() {
        return this.tickingSectionBitmask;
    }

    @Override
    public int specialCollidingSectionBitmask() {
        return this.specialCollidingSectionBitmask;
    }

    @Override
    public boolean isSectionEmpty(final int sectionIdx) {
        return this.nonEmptyCounts[sectionIdx] == 0;
    }

    @Override
    public boolean hasFluidInSection(final int sectionIdx) {
        return this.fluidCounts[sectionIdx] > 0;
    }

    @Override
    public boolean hasSpecialCollidingBlocks(final int sectionIdx) {
        return this.specialCounts[sectionIdx] != 0;
    }

    @Override
    public short getNonEmptyBlockCount(final int sectionIdx) {
        return this.nonEmptyCounts[sectionIdx];
    }

    @Override
    public short getFluidCount(final int sectionIdx) {
        return this.fluidCounts[sectionIdx];
    }

    @Override
    public short getTickingBlockCount(final int sectionIdx) {
        return this.tickingCounts[sectionIdx];
    }

    @Override
    public short getTickingFluidCount(final int sectionIdx) {
        return this.tickingFluidCounts[sectionIdx];
    }

    @Override
    public short getSpecialCollidingBlocks(final int sectionIdx) {
        return this.specialCounts[sectionIdx];
    }

    @Override
    public byte getLightOpacityHint(final int sectionIdx) {
        return this.lightOpacityHints[sectionIdx];
    }

    @Override
    @SuppressWarnings("unchecked")
    public @Nullable ColdSectionBackingSpi<BlockState> getDirectBacking(final int sectionIdx) {
        return (ColdSectionBackingSpi<BlockState>) BACKINGS_VH.getAcquire(this.directBackings, sectionIdx);
    }

    @Override
    public @Nullable BlockState getUniformState(final int sectionIdx) {
        return this.uniformStates[sectionIdx];
    }

    @Override
    public BlockState getBlockStateByIndex(final int sectionIdx, final int localIndex) {
        if (this.nonEmptyCounts[sectionIdx] == 0) {
            return AIR;
        }
        final ColdSectionBackingSpi<BlockState> backing = getDirectBacking(sectionIdx);
        if (backing != null) {
            return backing.getByIndex(localIndex);
        }
        final BlockState uniform = this.uniformStates[sectionIdx];
        return uniform != null ? uniform : AIR;
    }

    @Override
    public FluidState getFluidStateByIndex(final int sectionIdx, final int localIndex) {
        if (this.fluidCounts[sectionIdx] == 0) {
            return EMPTY_FLUID;
        }
        return getBlockStateByIndex(sectionIdx, localIndex).getFluidState();
    }

    @Override
    public @Nullable BlockState setBlockStateInPlace(
        final int sectionIdx,
        final int localX,
        final int localY,
        final int localZ,
        final BlockState state
    ) {
        final ColdSectionBackingSpi<BlockState> backing = getDirectBacking(sectionIdx);
        if (backing == null) {
            final BlockState uniform = this.uniformStates[sectionIdx];
            final BlockState current = uniform != null ? uniform : AIR;
            if (current == state) {
                return current;
            }
            // Mutating a uniform section to a different state materializes only this single section
            // (or Stage 2 off-heap promotion path). Return null so LevelChunk materializes sectionIdx.
            return null;
        }
        final int localIndex = (localY << 8) | (localZ << 4) | localX;
        final BlockState previous = backing.getByIndex(localIndex);
        if (previous == state) {
            return previous;
        }
        backing.set(localX, localY, localZ, state);
        applyStateCountDelta(sectionIdx, localX, localY, localZ, previous, state);
        this.lightOpacityHints[sectionIdx] = LevelChunkSection.LIGHT_OPACITY_HINT_MIXED;
        this.sectionEpochs[sectionIdx]++;
        return previous;
    }

    private void applyStateCountDelta(
        final int sectionIdx,
        final int localX,
        final int localY,
        final int localZ,
        final BlockState previous,
        final BlockState next
    ) {
        if (!previous.isAir()) {
            this.nonEmptyCounts[sectionIdx]--;
            if (previous.isRandomlyTicking()) {
                this.tickingCounts[sectionIdx]--;
            }
            final FluidState prevFluid = previous.getFluidState();
            if (!prevFluid.isEmpty()) {
                this.fluidCounts[sectionIdx]--;
                if (prevFluid.isRandomlyTicking()) {
                    this.tickingFluidCounts[sectionIdx]--;
                }
            }
        }
        if (!next.isAir()) {
            this.nonEmptyCounts[sectionIdx]++;
            if (next.isRandomlyTicking()) {
                this.tickingCounts[sectionIdx]++;
            }
            final FluidState nextFluid = next.getFluidState();
            if (!nextFluid.isEmpty()) {
                this.fluidCounts[sectionIdx]++;
                if (nextFluid.isRandomlyTicking()) {
                    this.tickingFluidCounts[sectionIdx]++;
                }
            }
        }
        final boolean oldSpecial = CollisionUtil.isSpecialCollidingBlock(previous);
        final boolean newSpecial = CollisionUtil.isSpecialCollidingBlock(next);
        if (oldSpecial != newSpecial) {
            if (oldSpecial) {
                this.specialCounts[sectionIdx]--;
            } else {
                this.specialCounts[sectionIdx]++;
            }
        }
        final boolean oldTick = previous.isRandomlyTicking();
        final boolean newTick = next.isRandomlyTicking();
        if (oldTick != newTick) {
            final short pos = (short) (localX | (localZ << 4) | (localY << 8));
            if (oldTick) {
                final ShortList list = this.tickingBlockLists[sectionIdx];
                if (list != null) {
                    list.remove(pos);
                }
            } else {
                ShortList list = this.tickingBlockLists[sectionIdx];
                if (list == null) {
                    list = new ShortList();
                    this.tickingBlockLists[sectionIdx] = list;
                }
                list.add(pos);
            }
        }
        updateSectionBitmasks(sectionIdx);
    }

    @Override
    public Holder<Biome> getNoiseBiome(final int sectionIdx, final int quartX, final int quartY, final int quartZ) {
        final Holder<Biome> uniform = this.uniformBiomes[sectionIdx];
        if (uniform != null) {
            return uniform;
        }
        final Holder<Biome>[] palette = this.mixedBiomePalettes != null ? this.mixedBiomePalettes[sectionIdx] : null;
        final byte[] indices = this.mixedBiomeIndices64 != null ? this.mixedBiomeIndices64[sectionIdx] : null;
        if (palette == null || indices == null) {
            return this.defaultBiome;
        }
        final int cell = ((quartY & 3) << 4) | ((quartZ & 3) << 2) | (quartX & 3);
        final int ord = Byte.toUnsignedInt(indices[cell]);
        return ord < palette.length && palette[ord] != null ? palette[ord] : this.defaultBiome;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void setNoiseBiome(
        final int sectionIdx,
        final int quartX,
        final int quartY,
        final int quartZ,
        final Holder<Biome> biome
    ) {
        Objects.requireNonNull(biome, "biome");
        final int cell = ((quartY & 3) << 4) | ((quartZ & 3) << 2) | (quartX & 3);
        final Holder<Biome> uniform = this.uniformBiomes[sectionIdx];
        if (uniform != null) {
            if (uniform.equals(biome)) {
                return;
            }
            if (this.mixedBiomePalettes == null) {
                this.mixedBiomePalettes = new Holder[this.sectionCount][];
                this.mixedBiomeIndices64 = new byte[this.sectionCount][];
            }
            final Holder<Biome>[] pal = new Holder[] { uniform, biome };
            final byte[] idx64 = new byte[64];
            idx64[cell] = 1;
            this.mixedBiomePalettes[sectionIdx] = pal;
            this.mixedBiomeIndices64[sectionIdx] = idx64;
            this.uniformBiomes[sectionIdx] = null;
            this.sectionEpochs[sectionIdx]++;
            return;
        }
        if (this.mixedBiomePalettes == null) {
            this.mixedBiomePalettes = new Holder[this.sectionCount][];
            this.mixedBiomeIndices64 = new byte[this.sectionCount][];
        }
        Holder<Biome>[] pal = this.mixedBiomePalettes[sectionIdx];
        byte[] idx64 = this.mixedBiomeIndices64[sectionIdx];
        if (pal == null || idx64 == null) {
            this.uniformBiomes[sectionIdx] = biome;
            this.sectionEpochs[sectionIdx]++;
            return;
        }
        int found = -1;
        for (int i = 0; i < pal.length; i++) {
            if (biome.equals(pal[i])) {
                found = i;
                break;
            }
        }
        if (found < 0) {
            found = pal.length;
            pal = Arrays.copyOf(pal, found + 1);
            pal[found] = biome;
            this.mixedBiomePalettes[sectionIdx] = pal;
        }
        idx64[cell] = (byte) found;
        this.sectionEpochs[sectionIdx]++;
    }

    @Override
    public @Nullable ShortList getTickingBlockList(final int sectionIdx) {
        return this.tickingBlockLists[sectionIdx];
    }

    @Override
    public int getSectionEpoch(final int sectionIdx) {
        return this.sectionEpochs[sectionIdx];
    }

    @Override
    public void incrementSectionEpoch(final int sectionIdx) {
        this.sectionEpochs[sectionIdx]++;
    }

    @Override
    public boolean swapSectionBacking(
        final int sectionIdx,
        final int expectedEpoch,
        final @Nullable ColdSectionBackingSpi<BlockState> next,
        final @Nullable BlockState uniformFallback
    ) {
        if (sectionIdx < 0 || sectionIdx >= this.sectionCount) {
            return false;
        }
        if (this.sectionEpochs[sectionIdx] != expectedEpoch) {
            return false;
        }
        final ColdSectionBackingSpi<BlockState> prev =
            (ColdSectionBackingSpi<BlockState>) BACKINGS_VH.getAndSet(this.directBackings, sectionIdx, next);
        if (prev != null && prev != next) {
            prev.onDetachedFromContainer();
        }
        if (next == null) {
            this.uniformStates[sectionIdx] = uniformFallback != null && !uniformFallback.isAir() ? uniformFallback : null;
        } else {
            this.uniformStates[sectionIdx] = null;
            this.lightOpacityHints[sectionIdx] = next.lightOpacityHint();
        }
        this.sectionEpochs[sectionIdx]++;
        return true;
    }

    @Override
    public int getSectionSerializedSize(
        final int sectionIdx,
        final IdMap<BlockState> blockGlobalMap,
        final IdMap<Holder<Biome>> biomeGlobalMap
    ) {
        final int statesSize;
        final ColdSectionBackingSpi<BlockState> backing = getDirectBacking(sectionIdx);
        if (backing != null) {
            statesSize = backing.getSerializedSize(blockGlobalMap);
        } else {
            final BlockState uniform = this.uniformStates[sectionIdx];
            final BlockState state = uniform != null ? uniform : AIR;
            statesSize = 1 + VarInt.getByteSize(blockGlobalMap.getId(state));
        }
        return 4 + statesSize + getBiomeSerializedSize(sectionIdx, biomeGlobalMap);
    }

    @Override
    public void writeSectionVanilla(
        final int sectionIdx,
        final FriendlyByteBuf buffer,
        final IdMap<BlockState> blockGlobalMap,
        final IdMap<Holder<Biome>> biomeGlobalMap,
        final io.papermc.paper.antixray.@Nullable ChunkPacketInfo<BlockState> chunkPacketInfo,
        final int chunkSectionIndex
    ) {
        buffer.writeShort(this.nonEmptyCounts[sectionIdx]);
        buffer.writeShort(this.fluidCounts[sectionIdx]);
        final ColdSectionBackingSpi<BlockState> backing = getDirectBacking(sectionIdx);
        if (backing != null) {
            if (chunkPacketInfo != null) {
                if (!backing.writeVanillaWithPresets(buffer, blockGlobalMap, chunkPacketInfo, chunkSectionIndex, null)) {
                    backing.writeVanilla(buffer, blockGlobalMap);
                }
            } else {
                backing.writeVanilla(buffer, blockGlobalMap);
            }
        } else {
            final BlockState uniform = this.uniformStates[sectionIdx];
            final BlockState state = uniform != null ? uniform : AIR;
            buffer.writeByte(0);
            buffer.writeVarInt(blockGlobalMap.getId(state));
        }
        writeBiomeVanilla(sectionIdx, buffer, biomeGlobalMap);
    }

    private int getBiomeSerializedSize(final int sectionIdx, final IdMap<Holder<Biome>> biomeGlobalMap) {
        final Holder<Biome> uniform = this.uniformBiomes[sectionIdx];
        if (uniform != null) {
            return 1 + VarInt.getByteSize(biomeGlobalMap.getId(uniform));
        }
        final Holder<Biome>[] pal = this.mixedBiomePalettes != null ? this.mixedBiomePalettes[sectionIdx] : null;
        if (pal == null || pal.length == 0) {
            return 1 + VarInt.getByteSize(biomeGlobalMap.getId(this.defaultBiome));
        }
        if (pal.length == 1) {
            return 1 + VarInt.getByteSize(biomeGlobalMap.getId(pal[0]));
        }
        final int bits = Mth.ceillog2(pal.length);
        if (bits <= 3) {
            int palBytes = VarInt.getByteSize(pal.length);
            for (final Holder<Biome> h : pal) {
                palBytes += VarInt.getByteSize(biomeGlobalMap.getId(h));
            }
            final int valuesPerLong = 64 / bits;
            final int longCount = (64 + valuesPerLong - 1) / valuesPerLong;
            return 1 + palBytes + longCount * 8;
        }
        final int globalBits = Math.max(1, Mth.ceillog2(biomeGlobalMap.size()));
        final int valuesPerLong = 64 / globalBits;
        final int longCount = (64 + valuesPerLong - 1) / valuesPerLong;
        return 1 + longCount * 8;
    }

    private void writeBiomeVanilla(
        final int sectionIdx,
        final FriendlyByteBuf buffer,
        final IdMap<Holder<Biome>> biomeGlobalMap
    ) {
        final Holder<Biome> uniform = this.uniformBiomes[sectionIdx];
        if (uniform != null) {
            buffer.writeByte(0);
            buffer.writeVarInt(biomeGlobalMap.getId(uniform));
            return;
        }
        final Holder<Biome>[] pal = this.mixedBiomePalettes != null ? this.mixedBiomePalettes[sectionIdx] : null;
        final byte[] idx64 = this.mixedBiomeIndices64 != null ? this.mixedBiomeIndices64[sectionIdx] : null;
        if (pal == null || idx64 == null || pal.length == 0) {
            buffer.writeByte(0);
            buffer.writeVarInt(biomeGlobalMap.getId(this.defaultBiome));
            return;
        }
        if (pal.length == 1) {
            buffer.writeByte(0);
            buffer.writeVarInt(biomeGlobalMap.getId(pal[0]));
            return;
        }
        final int bits = Mth.ceillog2(pal.length);
        if (bits <= 3) {
            buffer.writeByte(bits);
            buffer.writeVarInt(pal.length);
            for (final Holder<Biome> h : pal) {
                buffer.writeVarInt(biomeGlobalMap.getId(h));
            }
            writePacked64(buffer, bits, idx64, null, biomeGlobalMap);
            return;
        }
        final int globalBits = Math.max(1, Mth.ceillog2(biomeGlobalMap.size()));
        buffer.writeByte(globalBits);
        writePacked64(buffer, globalBits, idx64, pal, biomeGlobalMap);
    }

    private static void writePacked64(
        final FriendlyByteBuf buffer,
        final int bits,
        final byte[] idx64,
        final @Nullable Holder<Biome>[] globalLookupPalette,
        final IdMap<Holder<Biome>> biomeGlobalMap
    ) {
        final int valuesPerLong = 64 / bits;
        final long mask = (1L << bits) - 1L;
        int cell = 0;
        while (cell < 64) {
            long word = 0L;
            final int end = Math.min(64, cell + valuesPerLong);
            int shift = 0;
            for (int i = cell; i < end; i++) {
                final int raw = Byte.toUnsignedInt(idx64[i]);
                final long val = globalLookupPalette != null
                    ? biomeGlobalMap.getId(globalLookupPalette[raw])
                    : raw;
                word |= (val & mask) << shift;
                shift += bits;
            }
            buffer.writeLong(word);
            cell = end;
        }
    }

    @Override
    public PalettedContainer<Holder<Biome>> createBiomeContainer(
        final int sectionIdx,
        final PalettedContainerFactory factory
    ) {
        final Holder<Biome> uniform = this.uniformBiomes[sectionIdx];
        if (uniform != null) {
            final PalettedContainer<Holder<Biome>> biomes = factory.createForBiomes();
            biomes.paper$installUniform(uniform);
            return biomes;
        }
        final Holder<Biome>[] pal = this.mixedBiomePalettes != null ? this.mixedBiomePalettes[sectionIdx] : null;
        final byte[] idx64 = this.mixedBiomeIndices64 != null ? this.mixedBiomeIndices64[sectionIdx] : null;
        final PalettedContainer<Holder<Biome>> biomes = factory.createForBiomes();
        if (pal == null || idx64 == null || pal.length == 0) {
            biomes.paper$installUniform(this.defaultBiome);
            return biomes;
        }
        if (pal.length == 1) {
            biomes.paper$installUniform(pal[0]);
            return biomes;
        }
        for (int i = 0; i < 64; i++) {
            final int ord = Byte.toUnsignedInt(idx64[i]);
            biomes.set(i, ord < pal.length && pal[ord] != null ? pal[ord] : this.defaultBiome);
        }
        return biomes;
    }

    @Override
    public void collectBiomesInPalette(final int sectionIdx, final Set<Holder<Biome>> output) {
        final Holder<Biome> uniform = this.uniformBiomes[sectionIdx];
        if (uniform != null) {
            output.add(uniform);
            return;
        }
        final Holder<Biome>[] pal = this.mixedBiomePalettes != null ? this.mixedBiomePalettes[sectionIdx] : null;
        if (pal == null || pal.length == 0) {
            output.add(this.defaultBiome);
            return;
        }
        for (final Holder<Biome> h : pal) {
            if (h != null) {
                output.add(h);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Compact Starlight Light Operations
    // -------------------------------------------------------------------------

    @Override
    public boolean hasCompactLight() {
        return !this.blockLightMaterialized || !this.skyLightMaterialized;
    }

    @Override
    public boolean hasCompactSkyLight() {
        return !this.skyLightMaterialized && this.skyLightCodes != null;
    }

    @Override
    public boolean hasCompactBlockLight() {
        return !this.blockLightMaterialized && this.blockLightCodes != null;
    }

    @Override
    public int lightSectionCount() {
        return this.lightSectionCount;
    }

    @Override
    public int getSkyLightValue(final int lightSectionIdx, final int localX, final int localY, final int localZ) {
        if (this.skyLightMaterialized || this.skyLightCodes == null) {
            return LIGHT_MATERIALIZED;
        }
        if (lightSectionIdx < 0 || lightSectionIdx >= this.skyLightCodes.length) {
            return 15;
        }
        final byte code = this.skyLightCodes[lightSectionIdx];
        if (code == LIGHT_CODE_NULL) {
            return LIGHT_NULL_VISIBLE;
        }
        return readCompactLightValue(code, this.skyLightOffsets, lightSectionIdx, localX, localY, localZ);
    }

    @Override
    public int getBlockLightValue(final int lightSectionIdx, final int localX, final int localY, final int localZ) {
        if (this.blockLightMaterialized || this.blockLightCodes == null) {
            return LIGHT_MATERIALIZED;
        }
        if (lightSectionIdx < 0 || lightSectionIdx >= this.blockLightCodes.length) {
            return 0;
        }
        final byte code = this.blockLightCodes[lightSectionIdx];
        if (code == LIGHT_CODE_NULL) {
            return 0;
        }
        return readCompactLightValue(code, this.blockLightOffsets, lightSectionIdx, localX, localY, localZ);
    }

    private int readCompactLightValue(
        final byte code,
        final int @Nullable [] offsets,
        final int lightSectionIdx,
        final int localX,
        final int localY,
        final int localZ
    ) {
        if (code == LIGHT_CODE_UNINIT) {
            return 0;
        }
        if (code >= LIGHT_CODE_UNIFORM_BASE && code < LIGHT_CODE_UNIFORM_BASE + 16) {
            return code - LIGHT_CODE_UNIFORM_BASE;
        }
        if (code >= LIGHT_CODE_HIDDEN_UNIFORM_BASE && code < LIGHT_CODE_HIDDEN_UNIFORM_BASE + 16) {
            return code - LIGHT_CODE_HIDDEN_UNIFORM_BASE;
        }
        if (code == LIGHT_CODE_RAW_INIT || code == LIGHT_CODE_RAW_HIDDEN) {
            final LightNativeHolder holder = this.lightHolder;
            if (holder == null || offsets == null) {
                return 0;
            }
            final int baseOff = offsets[lightSectionIdx];
            if (baseOff < 0 || !holder.tryPin()) {
                return LIGHT_MATERIALIZED;
            }
            try {
                final int idx = (localX & 15) | ((localZ & 15) << 4) | ((localY & 15) << 8);
                final byte packed = holder.segment().get(ValueLayout.JAVA_BYTE, (long) baseOff + (idx >>> 1));
                return (packed >>> ((idx & 1) << 2)) & 0xF;
            } finally {
                holder.unpin();
            }
        }
        return 0;
    }

    @Override
    public boolean isSkyNibbleNullVisible(final int lightSectionIdx) {
        if (this.skyLightCodes == null || lightSectionIdx < 0 || lightSectionIdx >= this.skyLightCodes.length) {
            return true;
        }
        return this.skyLightCodes[lightSectionIdx] == LIGHT_CODE_NULL;
    }

    @Override
    public boolean isLightSectionInitialized(final boolean sky, final int lightSectionIdx) {
        final byte[] codes = sky ? this.skyLightCodes : this.blockLightCodes;
        if (codes == null || lightSectionIdx < 0 || lightSectionIdx >= codes.length) {
            return false;
        }
        final byte code = codes[lightSectionIdx];
        return (code >= LIGHT_CODE_UNIFORM_BASE && code < LIGHT_CODE_UNIFORM_BASE + 16)
            || code == LIGHT_CODE_RAW_INIT;
    }

    @Override
    public boolean isLightSectionUniformFull(final boolean sky, final int lightSectionIdx) {
        final byte[] codes = sky ? this.skyLightCodes : this.blockLightCodes;
        if (codes == null || lightSectionIdx < 0 || lightSectionIdx >= codes.length) {
            return false;
        }
        return codes[lightSectionIdx] == (byte) (LIGHT_CODE_UNIFORM_BASE + 15);
    }

    @Override
    public @Nullable DataLayer toVanillaLightLayer(final boolean sky, final int lightSectionIdx) {
        final byte[] codes = sky ? this.skyLightCodes : this.blockLightCodes;
        final int[] offsets = sky ? this.skyLightOffsets : this.blockLightOffsets;
        if (codes == null || lightSectionIdx < 0 || lightSectionIdx >= codes.length) {
            return null;
        }
        final byte code = codes[lightSectionIdx];
        if (code == LIGHT_CODE_NULL
            || code == LIGHT_CODE_RAW_HIDDEN
            || (code >= LIGHT_CODE_HIDDEN_UNIFORM_BASE && code < LIGHT_CODE_HIDDEN_UNIFORM_BASE + 16)) {
            return null;
        }
        if (code == LIGHT_CODE_UNINIT) {
            return new DataLayer();
        }
        if (code == (byte) (LIGHT_CODE_UNIFORM_BASE + 15)) {
            return SWMRNibbleArray.createSharedFullDataLayer();
        }
        if (code >= LIGHT_CODE_UNIFORM_BASE && code < LIGHT_CODE_UNIFORM_BASE + 15) {
            final int v = code - LIGHT_CODE_UNIFORM_BASE;
            final byte[] arr = new byte[SWMRNibbleArray.ARRAY_SIZE];
            if (v != 0) {
                Arrays.fill(arr, (byte) ((v << 4) | v));
            }
            return new DataLayer(arr);
        }
        if (code == LIGHT_CODE_RAW_INIT) {
            final byte[] arr = copyRawLightBytes(offsets, lightSectionIdx);
            return arr != null ? new DataLayer(arr) : null;
        }
        return null;
    }

    @Override
    public SWMRNibbleArray.@Nullable SaveState getLightSaveState(final boolean sky, final int lightSectionIdx) {
        final byte[] codes = sky ? this.skyLightCodes : this.blockLightCodes;
        final int[] offsets = sky ? this.skyLightOffsets : this.blockLightOffsets;
        if (codes == null || lightSectionIdx < 0 || lightSectionIdx >= codes.length) {
            return null;
        }
        final byte code = codes[lightSectionIdx];
        if (code == LIGHT_CODE_NULL) {
            return null;
        }
        if (code == LIGHT_CODE_UNINIT) {
            return new SWMRNibbleArray.SaveState(null, STARLIGHT_STATE_UNINIT);
        }
        if (code >= LIGHT_CODE_UNIFORM_BASE && code < LIGHT_CODE_UNIFORM_BASE + 16) {
            final int v = code - LIGHT_CODE_UNIFORM_BASE;
            if (v == 0) {
                return new SWMRNibbleArray.SaveState(null, STARLIGHT_STATE_UNINIT);
            }
            final byte[] arr = new byte[SWMRNibbleArray.ARRAY_SIZE];
            Arrays.fill(arr, (byte) ((v << 4) | v));
            return new SWMRNibbleArray.SaveState(arr, STARLIGHT_STATE_INIT);
        }
        if (code >= LIGHT_CODE_HIDDEN_UNIFORM_BASE && code < LIGHT_CODE_HIDDEN_UNIFORM_BASE + 16) {
            final int v = code - LIGHT_CODE_HIDDEN_UNIFORM_BASE;
            if (v == 0) {
                return null;
            }
            final byte[] arr = new byte[SWMRNibbleArray.ARRAY_SIZE];
            Arrays.fill(arr, (byte) ((v << 4) | v));
            return new SWMRNibbleArray.SaveState(arr, STARLIGHT_STATE_HIDDEN);
        }
        if (code == LIGHT_CODE_RAW_INIT || code == LIGHT_CODE_RAW_HIDDEN) {
            final byte[] arr = copyRawLightBytes(offsets, lightSectionIdx);
            if (arr == null) {
                return null;
            }
            boolean allZero = true;
            for (int i = 0; i < arr.length; i++) {
                if (arr[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                return code == LIGHT_CODE_RAW_INIT
                    ? new SWMRNibbleArray.SaveState(null, STARLIGHT_STATE_UNINIT)
                    : null;
            }
            return new SWMRNibbleArray.SaveState(
                arr,
                code == LIGHT_CODE_RAW_INIT ? STARLIGHT_STATE_INIT : STARLIGHT_STATE_HIDDEN
            );
        }
        return null;
    }

    @Override
    public SWMRNibbleArray[] materializeLightNibbles(final boolean sky) {
        synchronized (this.lightMaterializeLock) {
            final int count = this.lightSectionCount;
            final SWMRNibbleArray[] out = new SWMRNibbleArray[count];
            final byte[] codes = sky ? this.skyLightCodes : this.blockLightCodes;
            final int[] offsets = sky ? this.skyLightOffsets : this.blockLightOffsets;
            if (codes == null) {
                for (int i = 0; i < count; i++) {
                    out[i] = new SWMRNibbleArray(null, true);
                }
            } else {
                for (int i = 0; i < count; i++) {
                    out[i] = materializeSingleNibble(codes[i], offsets, i);
                }
            }
            if (sky) {
                this.skyLightMaterialized = true;
            } else {
                this.blockLightMaterialized = true;
            }
            if (this.skyLightMaterialized && this.blockLightMaterialized) {
                releaseLightHolderOnly();
            }
            return out;
        }
    }

    private SWMRNibbleArray materializeSingleNibble(
        final byte code,
        final int @Nullable [] offsets,
        final int lightSectionIdx
    ) {
        if (code == LIGHT_CODE_NULL) {
            return new SWMRNibbleArray(null, STARLIGHT_STATE_NULL);
        }
        if (code == LIGHT_CODE_UNINIT) {
            return new SWMRNibbleArray(null, STARLIGHT_STATE_UNINIT);
        }
        if (code >= LIGHT_CODE_UNIFORM_BASE && code < LIGHT_CODE_UNIFORM_BASE + 16) {
            final int v = code - LIGHT_CODE_UNIFORM_BASE;
            if (v == 15) {
                return SWMRNibbleArray.createSharedFull(STARLIGHT_STATE_INIT);
            }
            final byte[] arr = new byte[SWMRNibbleArray.ARRAY_SIZE];
            if (v != 0) {
                Arrays.fill(arr, (byte) ((v << 4) | v));
            }
            return new SWMRNibbleArray(arr, STARLIGHT_STATE_INIT);
        }
        if (code >= LIGHT_CODE_HIDDEN_UNIFORM_BASE && code < LIGHT_CODE_HIDDEN_UNIFORM_BASE + 16) {
            final int v = code - LIGHT_CODE_HIDDEN_UNIFORM_BASE;
            if (v == 15) {
                return SWMRNibbleArray.createSharedFull(STARLIGHT_STATE_HIDDEN);
            }
            final byte[] arr = new byte[SWMRNibbleArray.ARRAY_SIZE];
            if (v != 0) {
                Arrays.fill(arr, (byte) ((v << 4) | v));
            }
            return new SWMRNibbleArray(arr, STARLIGHT_STATE_HIDDEN);
        }
        if (code == LIGHT_CODE_RAW_INIT || code == LIGHT_CODE_RAW_HIDDEN) {
            final byte[] arr = copyRawLightBytes(offsets, lightSectionIdx);
            final int state = code == LIGHT_CODE_RAW_INIT ? STARLIGHT_STATE_INIT : STARLIGHT_STATE_HIDDEN;
            return arr != null ? new SWMRNibbleArray(arr, state) : new SWMRNibbleArray(null, STARLIGHT_STATE_NULL);
        }
        return new SWMRNibbleArray(null, STARLIGHT_STATE_NULL);
    }

    private byte @Nullable [] copyRawLightBytes(final int @Nullable [] offsets, final int lightSectionIdx) {
        final LightNativeHolder holder = this.lightHolder;
        if (holder == null || offsets == null) {
            return null;
        }
        final int baseOff = offsets[lightSectionIdx];
        if (baseOff < 0 || !holder.tryPin()) {
            return null;
        }
        try {
            final byte[] arr = new byte[SWMRNibbleArray.ARRAY_SIZE];
            MemorySegment.copy(holder.segment(), ValueLayout.JAVA_BYTE, baseOff, arr, 0, SWMRNibbleArray.ARRAY_SIZE);
            return arr;
        } finally {
            holder.unpin();
        }
    }

    // -------------------------------------------------------------------------
    // Lazy Single-Section Materialization & Deterministic Unload Teardown
    // -------------------------------------------------------------------------

    @Override
    public LevelChunkSection materializeSection(
        final int sectionIdx,
        final PalettedContainerFactory factory,
        final @Nullable Level level,
        final ChunkPos pos,
        final int sectionY
    ) {
        final PalettedContainer<Holder<Biome>> biomes = createBiomeContainer(sectionIdx, factory);
        final ColdSectionBackingSpi<BlockState> backing = getDirectBacking(sectionIdx);
        if (backing != null) {
            return LevelChunkSection.paper$createDirectBackedLazy(
                factory,
                level,
                pos,
                sectionY,
                biomes,
                backing,
                null,
                this.nonEmptyCounts[sectionIdx],
                this.fluidCounts[sectionIdx],
                this.tickingCounts[sectionIdx],
                this.tickingFluidCounts[sectionIdx],
                this.specialCounts[sectionIdx],
                this.lightOpacityHints[sectionIdx],
                this.tickingBlockLists[sectionIdx],
                this.sectionEpochs[sectionIdx]
            );
        }
        final BlockState uniform = this.uniformStates[sectionIdx];
        return LevelChunkSection.paper$createDirectBackedLazy(
            factory,
            level,
            pos,
            sectionY,
            biomes,
            null,
            uniform != null ? uniform : AIR,
            this.nonEmptyCounts[sectionIdx],
            this.fluidCounts[sectionIdx],
            this.tickingCounts[sectionIdx],
            this.tickingFluidCounts[sectionIdx],
            this.specialCounts[sectionIdx],
            this.lightOpacityHints[sectionIdx],
            this.tickingBlockLists[sectionIdx],
            this.sectionEpochs[sectionIdx]
        );
    }

    private void releaseLightHolderOnly() {
        if (this.lightHolder != null) {
            this.lightHolder.releaseOwner();
        }
        if (this.lightCleanable != null && this.lightHolder != null && this.lightHolder.freed.get()) {
            this.lightCleanable.clean();
        }
    }

    /** Returns {@code true} if an off-heap light {@code NativeBlock} is currently allocated and not yet freed. */
    public boolean isOffHeapLightBlockLive() {
        return this.lightHolder != null && !this.lightHolder.freed.get();
    }

    @Override
    public void releaseOffHeapResources() {
        if (!this.resourcesReleased.compareAndSet(false, true)) {
            return;
        }
        synchronized (this.lightMaterializeLock) {
            this.blockLightMaterialized = true;
            this.skyLightMaterialized = true;
            releaseLightHolderOnly();
        }
        // Deterministically retire all off-heap section backings via QSBR so slabs and dirty overlays
        // recycle in milliseconds instead of waiting for GC Cleaner discovery (goldleaf-ADR-053, S-002).
        for (int i = 0; i < this.sectionCount; i++) {
            final ColdSectionBackingSpi<BlockState> backing =
                (ColdSectionBackingSpi<BlockState>) BACKINGS_VH.getAndSet(this.directBackings, i, null);
            if (backing != null) {
                backing.onDetachedFromContainer();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Builder
    // -------------------------------------------------------------------------

    public static Builder builder(
        final int sectionCount,
        final int lightSectionCount,
        final Holder<Biome> defaultBiome
    ) {
        return new Builder(sectionCount, lightSectionCount, defaultBiome);
    }

    public static byte computeUniformLightOpacityHint(final @Nullable BlockState state) {
        if (state == null || state.isAir()) {
            return LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
        }
        if (state.getLightEmission() != 0
            || state.useShapeForLightOcclusion()
            || ((StarlightAbstractBlockState) state).starlight$isConditionallyFullOpaque()) {
            return LevelChunkSection.LIGHT_OPACITY_HINT_MIXED;
        }
        final int dampening = state.getLightDampening();
        if (dampening == 15) {
            return LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
        }
        if (dampening == 0) {
            return LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
        }
        return LevelChunkSection.LIGHT_OPACITY_HINT_MIXED;
    }

    public static final class Builder {
        private final int sectionCount;
        private final int lightSectionCount;
        private final Holder<Biome> defaultBiome;

        private final ColdSectionBackingSpi<BlockState>[] directBackings;
        private final @Nullable BlockState[] uniformStates;
        private final short[] nonEmptyCounts;
        private final short[] fluidCounts;
        private final short[] tickingCounts;
        private final short[] tickingFluidCounts;
        private final short[] specialCounts;
        private final byte[] lightOpacityHints;
        private final @Nullable ShortList[] tickingBlockLists;

        private final @Nullable Holder<Biome>[] uniformBiomes;
        private @Nullable Holder<Biome>[][] mixedBiomePalettes;
        private byte @Nullable [][] mixedBiomeIndices64;

        private boolean compactLightEnabled;
        private boolean hasSkyLight;
        private byte @Nullable [] blockLightCodes;
        private byte @Nullable [] skyLightCodes;
        private byte @Nullable [][] rawBlockLightSlices;
        private byte @Nullable [][] rawSkyLightSlices;
        private int rawLightLayerCount;

        @SuppressWarnings("unchecked")
        private Builder(
            final int sectionCount,
            final int lightSectionCount,
            final Holder<Biome> defaultBiome
        ) {
            this.sectionCount = sectionCount;
            this.lightSectionCount = lightSectionCount;
            this.defaultBiome = Objects.requireNonNull(defaultBiome, "defaultBiome");
            this.directBackings = new ColdSectionBackingSpi[sectionCount];
            this.uniformStates = new BlockState[sectionCount];
            this.nonEmptyCounts = new short[sectionCount];
            this.fluidCounts = new short[sectionCount];
            this.tickingCounts = new short[sectionCount];
            this.tickingFluidCounts = new short[sectionCount];
            this.specialCounts = new short[sectionCount];
            this.lightOpacityHints = new byte[sectionCount];
            this.tickingBlockLists = new ShortList[sectionCount];
            this.uniformBiomes = new Holder[sectionCount];
            Arrays.fill(this.lightOpacityHints, LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING);
            Arrays.fill(this.uniformBiomes, defaultBiome);
        }

        public Builder enableCompactLight(final boolean hasSkyLight) {
            this.compactLightEnabled = true;
            this.hasSkyLight = hasSkyLight;
            this.blockLightCodes = new byte[this.lightSectionCount];
            this.skyLightCodes = new byte[this.lightSectionCount];
            Arrays.fill(this.blockLightCodes, LIGHT_CODE_NULL);
            Arrays.fill(this.skyLightCodes, LIGHT_CODE_NULL);
            return this;
        }

        public Builder setUniformSection(final int sectionIdx, final @Nullable BlockState state) {
            this.directBackings[sectionIdx] = null;
            if (state == null || state.isAir()) {
                this.uniformStates[sectionIdx] = null;
                this.nonEmptyCounts[sectionIdx] = 0;
                this.fluidCounts[sectionIdx] = 0;
                this.tickingCounts[sectionIdx] = 0;
                this.tickingFluidCounts[sectionIdx] = 0;
                this.specialCounts[sectionIdx] = 0;
                this.tickingBlockLists[sectionIdx] = null;
                this.lightOpacityHints[sectionIdx] = LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
                return this;
            }
            this.uniformStates[sectionIdx] = state;
            this.nonEmptyCounts[sectionIdx] = (short) 4096;
            final FluidState fluid = state.getFluidState();
            if (!fluid.isEmpty()) {
                this.fluidCounts[sectionIdx] = (short) 4096;
                this.tickingFluidCounts[sectionIdx] = fluid.isRandomlyTicking() ? (short) 4096 : (short) 0;
            } else {
                this.fluidCounts[sectionIdx] = 0;
                this.tickingFluidCounts[sectionIdx] = 0;
            }
            this.specialCounts[sectionIdx] = CollisionUtil.isSpecialCollidingBlock(state) ? (short) 4096 : (short) 0;
            if (state.isRandomlyTicking()) {
                this.tickingCounts[sectionIdx] = (short) 4096;
                final ShortList list = new ShortList();
                list.setMinCapacity(4096);
                for (int i = 0; i < 4096; i++) {
                    list.add((short) i);
                }
                this.tickingBlockLists[sectionIdx] = list;
            } else {
                this.tickingCounts[sectionIdx] = 0;
                this.tickingBlockLists[sectionIdx] = null;
            }
            this.lightOpacityHints[sectionIdx] = computeUniformLightOpacityHint(state);
            return this;
        }

        public Builder setColdSection(
            final int sectionIdx,
            final ColdSectionBackingSpi<BlockState> backing,
            final short nonEmptyCount,
            final short fluidCount,
            final short tickingBlockCount,
            final short tickingFluidCount,
            final short specialCollidingBlocks
        ) {
            this.directBackings[sectionIdx] = Objects.requireNonNull(backing, "backing");
            this.uniformStates[sectionIdx] = null;
            this.nonEmptyCounts[sectionIdx] = nonEmptyCount;
            this.fluidCounts[sectionIdx] = fluidCount;
            this.tickingCounts[sectionIdx] = tickingBlockCount;
            this.tickingFluidCounts[sectionIdx] = tickingFluidCount;
            this.specialCounts[sectionIdx] = specialCollidingBlocks;
            this.lightOpacityHints[sectionIdx] = backing.lightOpacityHint();
            if (tickingBlockCount > 0) {
                final ShortList list = new ShortList();
                list.setMinCapacity(Math.min(tickingBlockCount * 3 / 2 + 1, 4096));
                backing.forEachMatchingCoordinate(
                    BlockState::isRandomlyTicking,
                    (final int pos12) -> list.add((short) pos12)
                );
                this.tickingBlockLists[sectionIdx] = list;
            } else {
                this.tickingBlockLists[sectionIdx] = null;
            }
            return this;
        }

        public Builder setUniformBiome(final int sectionIdx, final Holder<Biome> biome) {
            this.uniformBiomes[sectionIdx] = Objects.requireNonNull(biome, "biome");
            if (this.mixedBiomePalettes != null) {
                this.mixedBiomePalettes[sectionIdx] = null;
                this.mixedBiomeIndices64[sectionIdx] = null;
            }
            return this;
        }

        @SuppressWarnings("unchecked")
        public Builder setMixedBiomes(
            final int sectionIdx,
            final Holder<Biome>[] palette,
            final byte[] indices64
        ) {
            if (palette.length == 1) {
                return setUniformBiome(sectionIdx, palette[0]);
            }
            if (indices64.length != 64) {
                throw new IllegalArgumentException("Expected 64 biome cell indices, got " + indices64.length);
            }
            if (this.mixedBiomePalettes == null) {
                this.mixedBiomePalettes = new Holder[this.sectionCount][];
                this.mixedBiomeIndices64 = new byte[this.sectionCount][];
            }
            this.uniformBiomes[sectionIdx] = null;
            this.mixedBiomePalettes[sectionIdx] = palette;
            this.mixedBiomeIndices64[sectionIdx] = indices64;
            return this;
        }

        public Builder setDirectLightSection(
            final boolean sky,
            final int lightIdx,
            final byte kind,
            final byte @Nullable [] bytes,
            final int starlightState
        ) {
            if (!this.compactLightEnabled || lightIdx < 0 || lightIdx >= this.lightSectionCount) {
                return this;
            }
            if (sky && !this.hasSkyLight) {
                return this;
            }
            final byte[] codes = sky ? this.skyLightCodes : this.blockLightCodes;
            if (starlightState == STARLIGHT_STATE_NULL || starlightState < 0) {
                codes[lightIdx] = LIGHT_CODE_NULL;
                return this;
            }
            if (starlightState == STARLIGHT_STATE_UNINIT) {
                codes[lightIdx] = LIGHT_CODE_UNINIT;
                return this;
            }
            final boolean hidden = starlightState == STARLIGHT_STATE_HIDDEN;
            if (kind == LcaDecodedChunkMeta.LIGHT_FULL_15) {
                codes[lightIdx] = (byte) ((hidden ? LIGHT_CODE_HIDDEN_UNIFORM_BASE : LIGHT_CODE_UNIFORM_BASE) + 15);
                return this;
            }
            if (kind == LcaDecodedChunkMeta.LIGHT_ARRAY) {
                if (bytes == null || bytes.length != SWMRNibbleArray.ARRAY_SIZE) {
                    throw new IllegalArgumentException(
                        "Invalid direct .lca light array length: " + (bytes == null ? -1 : bytes.length)
                    );
                }
                final int uniformNibble = detectUniformNibble(bytes);
                if (uniformNibble >= 0) {
                    codes[lightIdx] = (byte) ((hidden ? LIGHT_CODE_HIDDEN_UNIFORM_BASE : LIGHT_CODE_UNIFORM_BASE) + uniformNibble);
                    return this;
                }
                codes[lightIdx] = hidden ? LIGHT_CODE_RAW_HIDDEN : LIGHT_CODE_RAW_INIT;
                if (sky) {
                    if (this.rawSkyLightSlices == null) {
                        this.rawSkyLightSlices = new byte[this.lightSectionCount][];
                    }
                    if (this.rawSkyLightSlices[lightIdx] == null) {
                        this.rawLightLayerCount++;
                    }
                    this.rawSkyLightSlices[lightIdx] = bytes;
                } else {
                    if (this.rawBlockLightSlices == null) {
                        this.rawBlockLightSlices = new byte[this.lightSectionCount][];
                    }
                    if (this.rawBlockLightSlices[lightIdx] == null) {
                        this.rawLightLayerCount++;
                    }
                    this.rawBlockLightSlices[lightIdx] = bytes;
                }
                return this;
            }
            codes[lightIdx] = LIGHT_CODE_NULL;
            return this;
        }

        private static int detectUniformNibble(final byte[] bytes) {
            final byte first = bytes[0];
            final int lo = first & 0xF;
            final int hi = (first >>> 4) & 0xF;
            if (lo != hi) {
                return -1;
            }
            for (int i = 1; i < bytes.length; i++) {
                if (bytes[i] != first) {
                    return -1;
                }
            }
            return lo;
        }

        public LcaNativeChunkDescriptor build() {
            int[] blockOffsets = null;
            int[] skyOffsets = null;
            NativeOffHeapAllocator.NativeBlock lightBlock = null;
            boolean effectiveCompactLight = this.compactLightEnabled;
            if (effectiveCompactLight && this.rawLightLayerCount > 0) {
                final long totalBytes = (long) this.rawLightLayerCount * SWMRNibbleArray.ARRAY_SIZE;
                lightBlock = NativeOffHeapAllocator.tryAllocateZeroed(totalBytes, 64L, false);
                if (lightBlock == null) {
                    effectiveCompactLight = false;
                } else {
                    final MemorySegment seg = lightBlock.segment();
                    int cursor = 0;
                    if (this.rawBlockLightSlices != null) {
                        blockOffsets = new int[this.lightSectionCount];
                        Arrays.fill(blockOffsets, -1);
                        for (int i = 0; i < this.lightSectionCount; i++) {
                            final byte[] slice = this.rawBlockLightSlices[i];
                            if (slice != null) {
                                MemorySegment.copy(slice, 0, seg, ValueLayout.JAVA_BYTE, cursor, SWMRNibbleArray.ARRAY_SIZE);
                                blockOffsets[i] = cursor;
                                cursor += SWMRNibbleArray.ARRAY_SIZE;
                            }
                        }
                    }
                    if (this.rawSkyLightSlices != null) {
                        skyOffsets = new int[this.lightSectionCount];
                        Arrays.fill(skyOffsets, -1);
                        for (int i = 0; i < this.lightSectionCount; i++) {
                            final byte[] slice = this.rawSkyLightSlices[i];
                            if (slice != null) {
                                MemorySegment.copy(slice, 0, seg, ValueLayout.JAVA_BYTE, cursor, SWMRNibbleArray.ARRAY_SIZE);
                                skyOffsets[i] = cursor;
                                cursor += SWMRNibbleArray.ARRAY_SIZE;
                            }
                        }
                    }
                }
            }
            return new LcaNativeChunkDescriptor(
                this.sectionCount,
                this.directBackings,
                this.uniformStates,
                this.nonEmptyCounts,
                this.fluidCounts,
                this.tickingCounts,
                this.tickingFluidCounts,
                this.specialCounts,
                this.lightOpacityHints,
                this.tickingBlockLists,
                this.defaultBiome,
                this.uniformBiomes,
                this.mixedBiomePalettes,
                this.mixedBiomeIndices64,
                this.lightSectionCount,
                effectiveCompactLight ? this.blockLightCodes : null,
                effectiveCompactLight ? this.skyLightCodes : null,
                blockOffsets,
                skyOffsets,
                lightBlock,
                effectiveCompactLight,
                effectiveCompactLight
            );
        }
    }
}
