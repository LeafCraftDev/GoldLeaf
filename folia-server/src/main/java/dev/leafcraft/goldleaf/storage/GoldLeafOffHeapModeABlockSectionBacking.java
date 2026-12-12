package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import dev.leafcraft.goldleaf.compute.SectionVoxelTileArena;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import io.github.dailystruggle.anvil.LcaDeltaRoaringReadIndex;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Zero-copy off-heap {@link ColdSectionBackingSpi} backed directly by an LCA Mode A Delta-Roaring
 * slice inside an OpenCL DMA-pinned {@link GoldLeafActivePinnedArena.ActiveSlab}
 * ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-017}, {@code S-002}).
 *
 * <p>Eliminates all intermediate {@code byte[]} allocations and {@code DirectByteBuffer.get(...)}
 * copies during GPU worldgen data activation. All reads, counts, ticking-coordinate scans, vanilla
 * wire encoding, and {@code LCA_NET_V1} wire exports operate directly over absolute offsets in the
 * pinned {@link ByteBuffer} plus a lazily allocated 4-byte sparse dirty overlay.</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-017, goldleaf-ADR-030, goldleaf-ADR-031, goldleaf-ADR-040, anvil-api-ADR-007
 * @trace S-002, S-004, S-005, F-001
 */
public final class GoldLeafOffHeapModeABlockSectionBacking implements ColdSectionBackingSpi<BlockState> {

    public static final int SECTION_VOXELS = LcaModeABlockSection.SECTION_VOXELS;
    private static final int STATE_ID_MASK = 0x7FFFF;
    private static final VarHandle INT_ARRAY_VH = MethodHandles.arrayElementVarHandle(int[].class);

    static final int CURVE_YZX = 0;
    static final int CURVE_H3 = 1;
    static final int CURVE_Y_H2 = 2;
    static final int CURVE_XZY = 3;

    static final int BLOCK_MODE_DELTA_ROARING = 1;
    static final int BLOCK_MODE_FLAT_BITPACK = 2;
    static final int BLOCK_MODE_DELTA_ROARING_FULL_MASK = 3;
    private static final short[] EMPTY_SHORTS = new short[0];
    private static final java.util.concurrent.atomic.AtomicLong TOTAL_MATERIALIZED_COPIES =
        new java.util.concurrent.atomic.AtomicLong();

    static final int TAG_SINGLETON = 0;
    static final int TAG_DELTA_RUN = 1;
    static final int TAG_DELTA_ARRAY = 2;
    static final int TAG_BITMAP = 3;

    private static final int[][] CURVE_TO_YZX = new int[4][SECTION_VOXELS];
    private static final int[][] YZX_TO_CURVE = new int[4][SECTION_VOXELS];
    private static final int[] YZX_TO_OCTANT6 = new int[SECTION_VOXELS];

    static {
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    CURVE_TO_YZX[CURVE_YZX][yzx] = yzx;
                    YZX_TO_CURVE[CURVE_YZX][yzx] = yzx;

                    final int h2 = xyToHilbert2D16(x, z);
                    final int yh2 = (y << 8) | h2;
                    CURVE_TO_YZX[CURVE_Y_H2][yh2] = yzx;
                    YZX_TO_CURVE[CURVE_Y_H2][yzx] = yh2;

                    final int xzy = (x << 8) | (z << 4) | y;
                    CURVE_TO_YZX[CURVE_XZY][xzy] = yzx;
                    YZX_TO_CURVE[CURVE_XZY][yzx] = xzy;

                    final int h3 = xyzToOctreeHilbert12(x, y, z);
                    CURVE_TO_YZX[CURVE_H3][h3] = yzx;
                    YZX_TO_CURVE[CURVE_H3][yzx] = h3;

                    YZX_TO_OCTANT6[yzx] = h3 >>> 6;
                }
            }
        }
    }

    public static int resolveReadCacheSlotsForConfig(final int configuredMaxSlots, final long maxHeapBytes) {
        return 0;
    }

    /**
     * Per-thread zero-allocation scratch workspace for Vanilla wire encoding
     * ({@code goldleaf-ADR-031} §3.2). Reuses ordinal/voxel buffers, chunk-base tables,
     * distinct-palette arrays, an O(1) 512-slot open-addressing {@code stateId -> ordinal} table,
     * and a single-entry dirty-section materialization cache across {@code getSerializedSize()}
     * and {@code writeVanilla()}.
     */
    private static final class WireScratch {
        static final int HASH_CAP = 512;
        static final int HASH_MASK = HASH_CAP - 1;

        final int[] ordinals = new int[SECTION_VOXELS];
        final int[] chunkBase = new int[64];
        final int[] distinctIds = new int[256];
        final int[] mergedIds = new int[256];
        final BlockState[] mergedStates = new BlockState[256];
        final int[] hashKeys = new int[HASH_CAP];
        final int[] hashVals = new int[HASH_CAP];
        byte[] payloadBytes = new byte[4096];

        byte[] ensurePayloadCapacity(final int requiredBytes) {
            if (this.payloadBytes.length < requiredBytes) {
                int cap = this.payloadBytes.length;
                while (cap < requiredBytes) {
                    cap <<= 1;
                }
                this.payloadBytes = new byte[cap];
            }
            return this.payloadBytes;
        }

        java.lang.ref.@Nullable WeakReference<GoldLeafOffHeapModeABlockSectionBacking> cachedDirtyOwner;
        @Nullable DirtyOverlay cachedDirtyOverlay;
        int cachedDirtyVersion = -1;
        int cachedDistinctLen = -1;

        void invalidateDirtyCache() {
            this.cachedDirtyOwner = null;
            this.cachedDirtyOverlay = null;
            this.cachedDirtyVersion = -1;
            this.cachedDistinctLen = -1;
        }

        boolean matchesDirtyCache(
            final GoldLeafOffHeapModeABlockSectionBacking owner,
            final DirtyOverlay overlay,
            final int dirtyVersion
        ) {
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> ref = this.cachedDirtyOwner;
            return ref != null
                && ref.refersTo(owner)
                && this.cachedDirtyOverlay == overlay
                && this.cachedDirtyVersion == dirtyVersion
                && this.cachedDistinctLen >= 0;
        }

        int buildDistinctTable() {
            Arrays.fill(this.hashKeys, 0);
            int len = 0;
            final int[] vox = this.ordinals;
            final int[] keys = this.hashKeys;
            final int[] vals = this.hashVals;
            final int[] distinct = this.distinctIds;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int id = vox[i];
                final int key = id + 1;
                int slot = (id * 0x9E3779B9) >>> 23;
                while (true) {
                    final int k = keys[slot];
                    if (k == key) {
                        break;
                    }
                    if (k == 0) {
                        if (len >= 256) {
                            return 257;
                        }
                        keys[slot] = key;
                        vals[slot] = len;
                        distinct[len++] = id;
                        break;
                    }
                    slot = (slot + 1) & HASH_MASK;
                }
            }
            return len;
        }

        int lookupOrdinal(final int stateId) {
            final int key = stateId + 1;
            final int[] keys = this.hashKeys;
            int slot = (stateId * 0x9E3779B9) >>> 23;
            while (true) {
                final int k = keys[slot];
                if (k == key) {
                    return this.hashVals[slot];
                }
                if (k == 0) {
                    return 0;
                }
                slot = (slot + 1) & HASH_MASK;
            }
        }
    }

    private static final ThreadLocal<WireScratch> WIRE_SCRATCH = ThreadLocal.withInitial(WireScratch::new);
    private static volatile int cachedGlobalBits;
    private static volatile @Nullable GlobalPalette<BlockState> cachedGlobalBlockPalette;

    /**
     * Lightweight immutable {@link Palette} snapshot handed to Paper's async Anti-Xray worker
     * ({@code goldleaf-ADR-031}, {@code S-005}). Eliminates ephemeral {@link PalettedContainer} and
     * {@code SimpleBitStorage} heap materialization during Anti-Xray chunk packet serialization.
     */
    private static final class ColdAntiXrayPalette implements Palette<BlockState> {
        private final BlockState[] states;

        ColdAntiXrayPalette(final BlockState[] states) {
            this.states = states;
        }

        @Override
        public int idFor(final BlockState value, final PaletteResize<BlockState> resizeHandler) {
            for (int i = 0; i < this.states.length; i++) {
                if (this.states[i] == value) {
                    return i;
                }
            }
            for (int i = 0; i < this.states.length; i++) {
                if (Objects.equals(this.states[i], value)) {
                    return i;
                }
            }
            return resizeHandler.onResize(Math.max(4, 32 - Integer.numberOfLeadingZeros(this.states.length)), value);
        }

        @Override
        public boolean maybeHas(final Predicate<BlockState> predicate) {
            for (final BlockState st : this.states) {
                if (predicate.test(st)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public BlockState valueFor(final int index) {
            if (index >= 0 && index < this.states.length) {
                return this.states[index];
            }
            throw new MissingPaletteEntryException(index);
        }

        @Override
        public void read(final FriendlyByteBuf buffer, final IdMap<BlockState> globalMap) {
            throw new UnsupportedOperationException("ColdAntiXrayPalette is immutable");
        }

        @Override
        public void write(final FriendlyByteBuf buffer, final IdMap<BlockState> globalMap) {
            buffer.writeVarInt(this.states.length);
            for (final BlockState st : this.states) {
                buffer.writeVarInt(globalMap.getId(st));
            }
        }

        @Override
        public int getSerializedSize(final IdMap<BlockState> globalMap) {
            int size = VarInt.getByteSize(this.states.length);
            for (final BlockState st : this.states) {
                size += VarInt.getByteSize(globalMap.getId(st));
            }
            return size;
        }

        @Override
        public int getSize() {
            return this.states.length;
        }

        @Override
        public Palette<BlockState> copy() {
            return this;
        }
    }

    private static GlobalPalette<BlockState> resolveGlobalBlockPalette(final IdMap<BlockState> globalMap) {
        if (globalMap == Block.BLOCK_STATE_REGISTRY) {
            GlobalPalette<BlockState> cached = cachedGlobalBlockPalette;
            if (cached == null) {
                cached = new GlobalPalette<>(globalMap);
                cachedGlobalBlockPalette = cached;
            }
            return cached;
        }
        return new GlobalPalette<>(globalMap);
    }

    /**
     * Immutable off-heap slab slice descriptor swapped atomically during lock-free sparse-slab
     * evacuation ({@code S-002}, {@code S-005}). The {@link Cleaner} lease is registered on the
     * {@code SlabSliceView} instance itself so any concurrent lock-free reader holding an older
     * view on its stack keeps the old slab alive until the read finishes.
     */
    private static final class SlabSliceView {
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab;
        final ByteBuffer slabBuf;
        final boolean littleEndianBuf;
        final int payloadOffset;
        @SuppressWarnings("unused")
        final Cleaner.@Nullable Cleanable slabLease;

        SlabSliceView(
            final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
            final ByteBuffer slabBuf,
            final int payloadOffset,
            final int payloadLength
        ) {
            this.slab = slab;
            this.slabBuf = Objects.requireNonNull(slabBuf, "slabBuf");
            this.littleEndianBuf = slabBuf.order() == ByteOrder.LITTLE_ENDIAN;
            this.payloadOffset = payloadOffset;
            this.slabLease = slab != null ? slab.retainSlice(this, payloadLength) : null;
        }
    }

    private volatile SlabSliceView sliceView;
    private final Object gatherPinEvacLock = new Object();
    private final AtomicBoolean leaseReleased = new AtomicBoolean(false);
    private final AtomicBoolean activeRepackEnqueued = new AtomicBoolean(false);
    private final Object nativeAuxLock = new Object();
    private volatile @Nullable NativeVoxelAuxHolder nativeVoxelAux;
    private Cleaner.@Nullable Cleanable nativeVoxelAuxCleanable;

    private static final Cleaner NATIVE_VOXEL_AUX_CLEANER = Cleaner.create();
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final long DELTA_ROARING_AUX_HEADER_BYTES = 272L;

    /**
     * Reusable output view populated by {@link #tryPinForNativeRead(NativeLiveFlatView)} for direct
     * zero-copy C11 {@code GlLiveSectionDesc} binding ({@code goldleaf-ADR-030}, {@code goldleaf-ADR-040},
     * {@code DSN-2}).
     */
    public static final class NativeLiveFlatView {
        public long payloadAddr;
        public long paletteFlagsAddr;
        public long dirtyEntriesAddr;
        public int dirtyCount;
        public int palLen;
        public int flatBits;
        public byte tileMode;
        public byte summaryMask;
    }

    private static final class NativeVoxelAuxHolder implements Runnable {
        final NativeOffHeapAllocator.NativeBlock paletteFlagLut;
        final byte summaryMask;
        final byte uniformFlags4;
        NativeOffHeapAllocator.@Nullable NativeBlock dirtyMirrorBlock;
        int dirtyMirrorCap;
        int syncedDirtyVersion = Integer.MIN_VALUE;
        int syncedDirtyCount;
        private final AtomicBoolean freed = new AtomicBoolean(false);

        NativeVoxelAuxHolder(
            final NativeOffHeapAllocator.NativeBlock paletteFlagLut,
            final byte summaryMask,
            final byte uniformFlags4
        ) {
            this.paletteFlagLut = paletteFlagLut;
            this.summaryMask = summaryMask;
            this.uniformFlags4 = uniformFlags4;
        }

        synchronized void syncDirtyOverlay(final @Nullable DirtyOverlay ov, final IntFunction<BlockState> stateById) {
            if (this.freed.get()) {
                return;
            }
            if (ov == null || ov.count == 0) {
                this.syncedDirtyCount = 0;
                this.syncedDirtyVersion = 0;
                return;
            }
            final int ver = ov.version;
            if (ver == this.syncedDirtyVersion) {
                return;
            }
            final int[] slots = ov.slots;
            final int count = ov.count;
            if (this.dirtyMirrorBlock == null || this.dirtyMirrorCap < count) {
                final int newCap = Math.max(16, Integer.highestOneBit(Math.max(1, count - 1)) << 1);
                final NativeOffHeapAllocator.NativeBlock old = this.dirtyMirrorBlock;
                this.dirtyMirrorBlock = NativeOffHeapAllocator.allocateZeroed((long) newCap * 4L, 64L, true);
                this.dirtyMirrorCap = newCap;
                if (old != null) {
                    old.freeNow();
                }
            }
            final MemorySegment dst = this.dirtyMirrorBlock.segment();
            int written = 0;
            final int scanLimit = ov.linear ? count : slots.length;
            for (int i = 0; i < scanLimit && written < this.dirtyMirrorCap; i++) {
                final int entry = slots[i];
                if (entry == 0) {
                    continue;
                }
                final int pos12 = (entry >>> 19) - 1;
                final int stateId = entry & STATE_ID_MASK;
                final BlockState st = stateById.apply(stateId);
                final int flags4 = SectionVoxelTileArena.classifyBlockState(st) & 0x0F;
                final int packed = (pos12 & 0xFFF) | (flags4 << 12) | 0x10000;
                dst.set(INT_LE, (long) written * 4L, packed);
                written++;
            }
            this.syncedDirtyCount = written;
            this.syncedDirtyVersion = ver;
        }

        @Override
        public synchronized void run() {
            if (!this.freed.compareAndSet(false, true)) {
                return;
            }
            this.paletteFlagLut.freeNow();
            if (this.dirtyMirrorBlock != null) {
                this.dirtyMirrorBlock.freeNow();
                this.dirtyMirrorBlock = null;
                this.dirtyMirrorCap = 0;
            }
        }
    }

    public record OffHeapCompactionResult(
        @Nullable GoldLeafOffHeapModeABlockSectionBacking compactedBacking,
        BlockState uniformFallback
    ) {
    }

    public boolean tryMarkRepackEnqueued() {
        return this.activeRepackEnqueued.compareAndSet(false, true);
    }

    public void clearRepackEnqueued() {
        this.activeRepackEnqueued.set(false);
    }
    private int activeGatherWritePins;
    private final int payloadLength;
    private final byte curveId;
    private final byte blockMode;
    private final byte flatBits;
    /**
     * Atomically published two-tier ({@code int[8]} linear -> power-of-two Fibonacci open-addressing hash
     * starting at {@code 32}) sparse dirty overlay with an H3 64-bit {@code octantMask} fast reject.
     * In-place slot updates use {@link #INT_ARRAY_VH} acquire/release; spills and rehashes publish a
     * fresh {@code DirtyOverlay} via a single volatile reference swap for lock-free readers.
     */
    private static final class DirtyOverlay {
        static final int LINEAR_CAP = 8;
        static final int INITIAL_HASH_CAP = 32;

        final int[] slots;
        final boolean linear;
        volatile int count;
        volatile int version;
        volatile long octantMask;

        DirtyOverlay(final int[] slots, final boolean linear, final int count, final int version, final long octantMask) {
            this.slots = slots;
            this.linear = linear;
            this.count = count;
            this.version = version;
            this.octantMask = octantMask;
        }

        int lookup(final int pos12) {
            final long oBit = 1L << YZX_TO_OCTANT6[pos12];
            if ((this.octantMask & oBit) == 0L) {
                return -1;
            }
            final int[] s = this.slots;
            final int key = pos12 + 1;
            if (this.linear) {
                final int n = Math.min(this.count, s.length);
                for (int i = 0; i < n; i++) {
                    final int entry = (int) INT_ARRAY_VH.getAcquire(s, i);
                    if ((entry >>> 19) == key) {
                        return entry & STATE_ID_MASK;
                    }
                }
                return -1;
            }
            final int mask = s.length - 1;
            int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
            for (int probes = 0; probes < s.length; probes++) {
                final int entry = (int) INT_ARRAY_VH.getAcquire(s, slot);
                if (entry == 0) {
                    return -1;
                }
                if ((entry >>> 19) == key) {
                    return entry & STATE_ID_MASK;
                }
                slot = (slot + 1) & mask;
            }
            return -1;
        }

        DirtyOverlay copy() {
            final int[] s = this.slots;
            final int[] cloned = new int[s.length];
            for (int i = 0; i < s.length; i++) {
                cloned[i] = (int) INT_ARRAY_VH.getAcquire(s, i);
            }
            return new DirtyOverlay(cloned, this.linear, this.count, this.version, this.octantMask);
        }
    }

    private final byte activeSlabMask4;
    private final int activeWords;
    private final long octreeMask64;
    private final BlockState[] palette;
    private final int[] paletteRuntimeIds;
    private final short[] containerOffsets;
    private final int @Nullable [] precomputedPaletteVoxelCounts;
    private final boolean allPaletteOpaqueNonEmitting;
    private final boolean allPaletteTransparentNonEmitting;
    private final boolean anyPaletteLightEmitting;
    private final int hotPromoteDirtyThreshold;
    private final int hotPromoteReadThreshold;
    private final IntFunction<BlockState> stateById;
    private final ToIntFunction<BlockState> idByState;
    private final @Nullable String worldId;

    private volatile @Nullable DirtyOverlay dirtyOverlay;
    private volatile @Nullable LcaDeltaRoaringReadIndex readIndex;
    private int deltaRoaringReadHits;
    private boolean hotReadPromoteReady;
    private volatile boolean outerRingReadOnly;

    private GoldLeafOffHeapModeABlockSectionBacking(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int curveId,
        final int blockMode,
        final int flatBits,
        final long octreeMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final short[] containerOffsets,
        final int @Nullable [] precomputedPaletteVoxelCounts,
        final int hotPromoteDirtyThreshold,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId
    ) {
        Objects.requireNonNull(slabBuf, "slabBuf");
        this.payloadLength = payloadLength;
        this.curveId = (byte) (curveId & 3);
        this.blockMode = (byte) (blockMode & 3);
        this.flatBits = (byte) (flatBits & 0xFF);
        this.octreeMask64 = octreeMask64;
        int sm = 0;
        for (int octY = 0; octY < 4; octY++) {
            if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                sm |= (1 << octY);
            }
        }
        this.activeSlabMask4 = (byte) sm;
        this.activeWords = (computeActiveVoxels(this.curveId & 3, octreeMask64) + 63) >>> 6;
        this.palette = Objects.requireNonNull(palette, "palette");
        this.paletteRuntimeIds = Objects.requireNonNull(paletteRuntimeIds, "paletteRuntimeIds");
        this.containerOffsets = Objects.requireNonNull(containerOffsets, "containerOffsets");
        this.precomputedPaletteVoxelCounts = precomputedPaletteVoxelCounts;
        boolean allOpaque = true;
        boolean allTransparent = true;
        boolean anyEmitter = false;
        for (int i = 0; i < palette.length; i++) {
            final BlockState st = palette[i];
            final int lightBlock = st.getLightDampening();
            final int emission = st.getLightEmission();
            final boolean shapeOccludes = st.useShapeForLightOcclusion()
                || ((ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState) st).starlight$isConditionallyFullOpaque();
            if (emission > 0) {
                anyEmitter = true;
                allOpaque = false;
                allTransparent = false;
            }
            if (lightBlock != 15 || shapeOccludes) {
                allOpaque = false;
            }
            if (lightBlock != 0 || shapeOccludes) {
                allTransparent = false;
            }
        }
        this.allPaletteOpaqueNonEmitting = allOpaque;
        this.allPaletteTransparentNonEmitting = allTransparent;
        this.anyPaletteLightEmitting = anyEmitter;
        this.hotPromoteDirtyThreshold = Math.max(0, hotPromoteDirtyThreshold);
        this.hotPromoteReadThreshold = resolveConfiguredHotPromoteReadThreshold();
        this.stateById = Objects.requireNonNull(stateById, "stateById");
        this.idByState = Objects.requireNonNull(idByState, "idByState");
        this.worldId = worldId;
        this.sliceView = new SlabSliceView(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength
        );
    }

    /**
     * Validates and activates a zero-copy off-heap Mode A Delta-Roaring section directly over
     * {@code slabBuf[payloadOffset .. payloadOffset + payloadLength)}. Allocates zero {@code byte[]}
     * copies and retains a {@link Cleaner}-managed safe-memory-reclamation lease on {@code slab}.
     *
     * @return activated backing, or {@code null} if the payload header/containers fail validation
     */
    public static @Nullable GoldLeafOffHeapModeABlockSectionBacking tryActivateFromOffHeap(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int curveId,
        final int blockMode,
        final long octreeMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final @Nullable String worldId
    ) {
        return tryActivateFromOffHeap(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            curveId,
            blockMode,
            octreeMask64,
            palette,
            paletteRuntimeIds,
            resolveConfiguredHotPromoteThreshold(),
            Block::stateById,
            Block::getId,
            worldId
        );
    }

    public static @Nullable GoldLeafOffHeapModeABlockSectionBacking tryActivateFromOffHeap(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int curveId,
        final int blockMode,
        final long octreeMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final int hotPromoteDirtyThreshold,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId
    ) {
        if (slabBuf == null || palette == null || paletteRuntimeIds == null
            || palette.length < 2 || palette.length != paletteRuntimeIds.length
            || payloadOffset < 0 || payloadLength <= 0 || payloadOffset + payloadLength > slabBuf.capacity()) {
            return null;
        }
        if (blockMode != BLOCK_MODE_DELTA_ROARING && blockMode != BLOCK_MODE_DELTA_ROARING_FULL_MASK) {
            return null;
        }
        final int cId = curveId & 3;
        final long effectiveMask = (blockMode == BLOCK_MODE_DELTA_ROARING_FULL_MASK) ? -1L : octreeMask64;
        final int activeVoxels = computeActiveVoxels(cId, effectiveMask);
        final int palLen = palette.length;
        final short[] offsets = new short[palLen - 1];
        final int limit = payloadOffset + payloadLength;
        int pos = payloadOffset;
        for (int p = 1; p < palLen; p++) {
            final int relOff = pos - payloadOffset;
            if (relOff < 0 || relOff > Short.MAX_VALUE) {
                return null;
            }
            offsets[p - 1] = (short) relOff;
            pos = skipMinorityContainer(slabBuf, pos, limit, activeVoxels);
            if (pos < 0 || pos > limit) {
                return null;
            }
        }
        final int validatedLen = pos - payloadOffset;
        if (validatedLen <= 0 || validatedLen > Short.MAX_VALUE) {
            return null;
        }
        final GoldLeafOffHeapModeABlockSectionBacking backing = new GoldLeafOffHeapModeABlockSectionBacking(
            slab,
            slabBuf,
            payloadOffset,
            validatedLen,
            cId,
            blockMode,
            0,
            effectiveMask,
            palette,
            paletteRuntimeIds,
            offsets,
            null,
            hotPromoteDirtyThreshold,
            stateById,
            idByState,
            worldId
        );
        if (slab != null) {
            slab.registerEvacuableBacking(backing);
        }
        return backing;
    }

    /**
     * Validates and activates a zero-copy off-heap Mode A Flat-Bitpack section directly over
     * {@code slabBuf[payloadOffset .. payloadOffset + payloadLength)} ({@code goldleaf-ADR-031} §2.1).
     */
    public static @Nullable GoldLeafOffHeapModeABlockSectionBacking tryActivateFlatBitpackFromOffHeap(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int flatBits,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final @Nullable String worldId
    ) {
        return tryActivateFlatBitpackFromOffHeap(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            flatBits,
            computeFlatBitpackOctreeMask(slabBuf, payloadOffset, payloadLength, flatBits),
            palette,
            paletteRuntimeIds,
            worldId
        );
    }

    public static @Nullable GoldLeafOffHeapModeABlockSectionBacking tryActivateFlatBitpackFromOffHeap(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int flatBits,
        final long octreeOccupancyMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final @Nullable String worldId
    ) {
        if (slabBuf == null || palette == null || paletteRuntimeIds == null
            || palette.length < 2 || palette.length != paletteRuntimeIds.length
            || flatBits < 1 || flatBits > 12
            || payloadOffset < 0 || payloadLength <= 0 || payloadOffset + payloadLength > slabBuf.capacity()) {
            return null;
        }
        final int requiredBytes = (SECTION_VOXELS * flatBits + 7) >>> 3;
        if (payloadLength < requiredBytes) {
            return null;
        }
        final GoldLeafOffHeapModeABlockSectionBacking backing = new GoldLeafOffHeapModeABlockSectionBacking(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            CURVE_YZX,
            BLOCK_MODE_FLAT_BITPACK,
            flatBits,
            octreeOccupancyMask64,
            palette,
            paletteRuntimeIds,
            EMPTY_SHORTS,
            null,
            resolveConfiguredHotPromoteThreshold(),
            Block::stateById,
            Block::getId,
            worldId
        );
        if (slab != null) {
            slab.registerEvacuableBacking(backing);
        }
        return backing;
    }

    private static long computeFlatBitpackOctreeMask(
        final @Nullable ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int flatBits
    ) {
        if (slabBuf == null || flatBits < 1 || flatBits > 12 || payloadOffset < 0) {
            return -1L;
        }
        final int requiredBytes = (SECTION_VOXELS * flatBits + 7) >>> 3;
        if (payloadLength < requiredBytes || payloadOffset + requiredBytes > slabBuf.capacity()) {
            return -1L;
        }
        final int mask = (1 << flatBits) - 1;
        final int limit = payloadOffset + payloadLength;
        long octree = 0L;
        for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
            final int bitPos = pos12 * flatBits;
            final int absOff = payloadOffset + (bitPos >>> 3);
            final int bitOff = bitPos & 7;
            int word = slabBuf.get(absOff) & 0xFF;
            if (absOff + 1 < limit) {
                word |= (slabBuf.get(absOff + 1) & 0xFF) << 8;
            }
            if (absOff + 2 < limit && bitOff + flatBits > 16) {
                word |= (slabBuf.get(absOff + 2) & 0xFF) << 16;
            }
            if (((word >>> bitOff) & mask) != 0) {
                octree |= 1L << YZX_TO_OCTANT6[pos12];
            }
        }
        return octree;
    }

    /**
     * Activates a zero-copy off-heap Mode A (Delta-Roaring or FlatBitPack) section directly over
     * a disk-read off-heap {@link LcaModeABlockSection.OffHeapModeASlice} ({@code goldleaf-ADR-030},
     * {@code anvil-api-ADR-007}). Allocates zero {@code byte[]} copies and retains a strong
     * reference to {@code slice.slabBuf()} until this backing is GC'd (zero {@code S-002} leak).
     */
    public static @Nullable GoldLeafOffHeapModeABlockSectionBacking fromDiskOffHeapSlice(
        final LcaModeABlockSection.OffHeapModeASlice slice,
        final @Nullable String worldId
    ) {
        return fromDiskOffHeapSlice(
            slice,
            resolveConfiguredHotPromoteThreshold(),
            Block::stateById,
            Block::getId,
            worldId
        );
    }

    public static @Nullable GoldLeafOffHeapModeABlockSectionBacking fromDiskOffHeapSlice(
        final LcaModeABlockSection.OffHeapModeASlice slice,
        final int hotPromoteDirtyThreshold,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId
    ) {
        if (slice == null) {
            return null;
        }
        final int bMode = slice.blockMode() & 3;
        if (bMode != BLOCK_MODE_DELTA_ROARING
            && bMode != BLOCK_MODE_DELTA_ROARING_FULL_MASK
            && bMode != BLOCK_MODE_FLAT_BITPACK) {
            return null;
        }
        final int[] runtimeIds = slice.paletteRuntimeIds();
        if (runtimeIds == null || runtimeIds.length < 2) {
            return null;
        }
        final BlockState[] palette = new BlockState[runtimeIds.length];
        for (int i = 0; i < runtimeIds.length; i++) {
            final BlockState st = stateById.apply(runtimeIds[i]);
            if (st == null) {
                return null;
            }
            palette[i] = st;
        }
        final short[] offsets;
        final int fBits;
        if (bMode == BLOCK_MODE_FLAT_BITPACK) {
            fBits = slice.flatBits();
            if (fBits <= 0 || fBits > 12) {
                return null;
            }
            offsets = EMPTY_SHORTS;
        } else {
            fBits = 0;
            offsets = slice.containerOffsets();
            if (offsets == null || offsets.length != runtimeIds.length - 1) {
                return null;
            }
        }
        return new GoldLeafOffHeapModeABlockSectionBacking(
            null,
            slice.slabBuf(),
            slice.payloadOffset(),
            slice.payloadLength(),
            slice.curveId() & 3,
            bMode,
            fBits,
            slice.octreeMask64(),
            palette,
            runtimeIds,
            offsets,
            slice.paletteVoxelCounts(),
            hotPromoteDirtyThreshold,
            stateById,
            idByState,
            worldId
        );
    }

    /**
     * Precomputed section block/fluid/ticking/collision counters derived in O(paletteSize) from
     * single-pass {@code paletteVoxelCounts} (`goldleaf-ADR-030`).
     */
    public record SectionBlockCounts(
        short nonEmptyBlockCount,
        short fluidCount,
        short tickingBlockCount,
        short tickingFluidCount,
        short specialCollidingBlocks
    ) {
    }

    /**
     * Computes all 5 {@link net.minecraft.world.level.chunk.LevelChunkSection} counters in
     * O(paletteSize) without scanning any Delta-Roaring containers or voxels. Returns {@code null}
     * only if single-pass counts are unavailable or the section already has dirty edits.
     */
    public @Nullable SectionBlockCounts computePrecomputedSectionBlockCounts() {
        final int[] counts = this.precomputedPaletteVoxelCounts;
        if (counts == null || counts.length != this.palette.length || dirtyCount() != 0) {
            return null;
        }
        short nonEmpty = 0;
        short fluid = 0;
        short ticking = 0;
        short tickingFluid = 0;
        short special = 0;
        for (int i = 0; i < this.palette.length; i++) {
            final int c = counts[i];
            if (c <= 0) {
                continue;
            }
            final BlockState state = this.palette[i];
            if (state.isAir()) {
                continue;
            }
            nonEmpty += (short) c;
            if (ca.spottedleaf.moonrise.patches.collisions.CollisionUtil.isSpecialCollidingBlock(state)) {
                special += (short) c;
            }
            if (state.isRandomlyTicking()) {
                ticking += (short) c;
            }
            final net.minecraft.world.level.material.FluidState fs = state.getFluidState();
            if (!fs.isEmpty()) {
                fluid += (short) c;
                if (fs.isRandomlyTicking()) {
                    tickingFluid += (short) c;
                }
            }
        }
        return new SectionBlockCounts(nonEmpty, fluid, ticking, tickingFluid, special);
    }

    private static int resolveConfiguredHotPromoteThreshold() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.storage != null) {
            return Math.max(0, cfg.storage.lcaHotPromoteDirtyThreshold);
        }
        return 64;
    }

    public static int resolveHotPromoteReadThresholdForConfig(final int configuredThreshold, final long maxHeapBytes) {
        if (configuredThreshold <= 0 || maxHeapBytes < (1024L * 1024L * 1024L)) {
            return 0;
        }
        return configuredThreshold;
    }

    private static int resolveConfiguredHotPromoteReadThreshold() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int configured = (cfg != null && cfg.storage != null) ? cfg.storage.lcaHotPromoteReadThreshold : 2048;
        return resolveHotPromoteReadThresholdForConfig(configured, Runtime.getRuntime().maxMemory());
    }

    public GoldLeafActivePinnedArena.@Nullable ActiveSlab activeSlab() {
        return this.sliceView.slab;
    }

    public int payloadOffset() {
        return this.sliceView.payloadOffset;
    }

    public int payloadLength() {
        return this.payloadLength;
    }

    public int curveId() {
        return this.curveId & 3;
    }

    public int blockMode() {
        return this.blockMode & 3;
    }

    public int flatBits() {
        return this.flatBits & 0xFF;
    }

    public boolean isDiskReadBacked() {
        return this.sliceView.slab == null;
    }

    boolean isLeaseReleased() {
        return this.leaseReleased.get();
    }

    /**
     * Lock-free off-tick sparse-slab evacuation helper called by
     * {@link GoldLeafActivePinnedArena#evacuateSparseSlabs}: copies this section's immutable
     * Mode A payload direct-to-direct into {@code destSlab} and atomically swaps
     * {@link #sliceView} so the old sparse slab can recycle once in-flight readers finish
     * ({@code S-002}, {@code S-005}).
     */
    boolean tryEvacuateFromSlab(
        final GoldLeafActivePinnedArena.ActiveSlab expectedOldSlab,
        final GoldLeafActivePinnedArena.ActiveSlab destSlab
    ) {
        if (this.payloadLength <= 0 || destSlab == expectedOldSlab || this.leaseReleased.get()) {
            return false;
        }
        synchronized (this.gatherPinEvacLock) {
            if (this.leaseReleased.get() || this.activeGatherWritePins > 0) {
                return false;
            }
            final SlabSliceView oldView = this.sliceView;
            if (oldView.slab != expectedOldSlab) {
                return false;
            }
            if (destSlab.remaining() < this.payloadLength) {
                return false;
            }
            final int newOffset = destSlab.commitBytes(this.payloadLength);
            final ByteBuffer destBuf = destSlab.buffer();
            destBuf.put(newOffset, oldView.slabBuf, oldView.payloadOffset, this.payloadLength);
            this.sliceView = new SlabSliceView(destSlab, destBuf, newOffset, this.payloadLength);
            destSlab.registerEvacuableBacking(this);
            return true;
        }
    }

    /**
     * Returns {@code true} in O(1) when every block state in this clean section is fully opaque
     * ({@code lightBlock == 15}), non-shape-occluding, and non-light-emitting.
     */
    public boolean isAllOpaqueNonEmitting() {
        return this.allPaletteOpaqueNonEmitting && dirtyCount() == 0;
    }

    /**
     * Returns {@code true} in O(1) when every block state in this clean section is fully
     * transparent ({@code lightBlock == 0}), non-shape-occluding, and non-light-emitting.
     */
    public boolean isAllTransparentNonEmitting() {
        return this.allPaletteTransparentNonEmitting && dirtyCount() == 0;
    }

    /**
     * Returns {@code true} if any state in the base palette emits light or the section has dirty
     * edits that may have introduced a light emitter.
     */
    public boolean hasAnyLightEmitter() {
        return this.anyPaletteLightEmitting || dirtyCount() != 0;
    }

    public boolean hasReadIndex() {
        return this.readIndex != null;
    }

    public void clearReadIndex() {
        this.readIndex = null;
    }

    public int dirtyOverlayCapacity() {
        final DirtyOverlay ov = this.dirtyOverlay;
        return ov != null ? ov.slots.length : 0;
    }

    @Override
    public byte lightOpacityHint() {
        if (this.isAllOpaqueNonEmitting()) {
            return net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
        }
        if (this.isAllTransparentNonEmitting()) {
            return net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
        }
        return net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_MIXED;
    }

    @Override
    public int packLightVoxels(final byte[] outVoxelInfo, final int secBase) {
        final BlockState[] pal = this.palette;
        final int palLen = pal.length;
        if (palLen <= 0) {
            return 0;
        }
        final byte[] lut = new byte[palLen];
        boolean hasEmission = false;
        boolean allSame = true;
        byte firstPacked = 0;
        for (int p = 0; p < palLen; p++) {
            final BlockState st = pal[p];
            if (((ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState) st)
                .starlight$isConditionallyFullOpaque()) {
                return -1;
            }
            final int op = st.getLightDampening() & 0x0F;
            final int em = st.getLightEmission() & 0x0F;
            if (em > 0) {
                hasEmission = true;
            }
            final byte packed = (byte) ((em << 4) | op);
            lut[p] = packed;
            if (p == 0) {
                firstPacked = packed;
            } else if (packed != firstPacked) {
                allSame = false;
            }
        }
        if (allSame) {
            if (firstPacked != 0) {
                Arrays.fill(outVoxelInfo, secBase, secBase + SECTION_VOXELS, firstPacked);
            }
        } else {
            final WireScratch scratch = WIRE_SCRATCH.get();
            scratch.invalidateDirtyCache();
            materializeOrdinals(scratch.ordinals, scratch);
            final int[] ordinals = scratch.ordinals;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = ordinals[i];
                outVoxelInfo[secBase + i] = lut[ord < palLen ? ord : 0];
            }
        }
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov != null && ov.count > 0) {
            final int[] slots = ov.slots;
            final int limit = ov.linear ? Math.min(ov.count, slots.length) : slots.length;
            final IntFunction<BlockState> lookup = this.stateById;
            for (int i = 0; i < limit; i++) {
                final int entry = (int) INT_ARRAY_VH.getAcquire(slots, i);
                if (entry == 0) {
                    continue;
                }
                final int pos12 = (entry >>> 19) - 1;
                if (pos12 < 0 || pos12 >= SECTION_VOXELS) {
                    continue;
                }
                final BlockState st = lookup.apply(entry & STATE_ID_MASK);
                if (st == null) {
                    continue;
                }
                if (((ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState) st)
                    .starlight$isConditionallyFullOpaque()) {
                    return -1;
                }
                final int op = st.getLightDampening() & 0x0F;
                final int em = st.getLightEmission() & 0x0F;
                if (em > 0) {
                    hasEmission = true;
                }
                outVoxelInfo[secBase + pos12] = (byte) ((em << 4) | op);
            }
        }
        return hasEmission ? 1 : 0;
    }

    public BlockState[] paletteRef() {
        return this.palette;
    }

    public boolean isUniformCleanBase() {
        return this.palette.length == 1 && this.dirtyOverlay == null;
    }

    /**
     * Batch-applies solid non-ticking ore replacements under a single synchronized lock, resolving
     * base voxels via precomputed {@code paletteReplacementIds} and avoiding per-voxel lock
     * acquisition and {@code BlockState} indirection ({@code goldleaf-ADR-030}).
     *
     * @return number of voxels mutated
     */
    public synchronized int applyMappedOreBatch(
        final int[] pos12Buf,
        final int count,
        final int[] paletteReplacementIds,
        final java.util.function.IntUnaryOperator dirtyStateIdMapper
    ) {
        if (count <= 0) {
            return 0;
        }
        final int palLen = this.palette.length;
        final DirtyOverlay initialOv = this.dirtyOverlay;
        if (palLen == 1 && initialOv == null) {
            final int replId = paletteReplacementIds[0];
            if (replId < 0) {
                return 0;
            }
            if (count > DirtyOverlay.LINEAR_CAP) {
                int cap = DirtyOverlay.INITIAL_HASH_CAP;
                while ((count + 1) * 4 >= cap * 3 && cap < 4096) {
                    cap <<= 1;
                }
                final int[] table = new int[cap];
                final int mask = cap - 1;
                long oMask = 0L;
                int inserted = 0;
                for (int i = 0; i < count; i++) {
                    final int pos12 = pos12Buf[i] & 0xFFF;
                    final int key = pos12 + 1;
                    final int encoded = (key << 19) | (replId & STATE_ID_MASK);
                    int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
                    while (true) {
                        final int cur = table[slot];
                        if (cur == 0) {
                            table[slot] = encoded;
                            inserted++;
                            oMask |= 1L << YZX_TO_OCTANT6[pos12];
                            break;
                        }
                        if ((cur >>> 19) == key) {
                            table[slot] = encoded;
                            break;
                        }
                        slot = (slot + 1) & mask;
                    }
                }
                this.dirtyOverlay = new DirtyOverlay(table, false, inserted, 1, oMask);
                return inserted;
            }
            for (int i = 0; i < count; i++) {
                putDirtyLocked(pos12Buf[i] & 0xFFF, replId);
            }
            return count;
        }
        int mutated = 0;
        for (int i = 0; i < count; i++) {
            final int pos12 = pos12Buf[i] & 0xFFF;
            final DirtyOverlay ov = this.dirtyOverlay;
            final int replId;
            if (ov != null) {
                final int dirtyId = ov.lookup(pos12);
                if (dirtyId >= 0) {
                    replId = dirtyStateIdMapper.applyAsInt(dirtyId);
                } else {
                    final int ord = queryVoxelOrdinal(pos12);
                    replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
                }
            } else {
                final int ord = queryVoxelOrdinal(pos12);
                replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
            }
            if (replId >= 0) {
                putDirtyLocked(pos12, replId);
                mutated++;
            }
        }
        return mutated;
    }

    /**
     * Returns a zero-copy {@link ByteBuffer} slice of this section's Mode A payload.
     */
    public ByteBuffer sliceDirectPayloadBuffer() {
        final SlabSliceView view = this.sliceView;
        return view.slabBuf.slice(view.payloadOffset, this.payloadLength);
    }

    /**
     * Returns {@code true} if this off-heap slice's wire layout is strictly compatible with
     * on-disk {@code .lca} Mode A CBIT T6b validation for zero-copy gather-writes.
     *
     * <p>Active in-memory C11 {@code BLOCK_MODE_FLAT_BITPACK} slabs pad {@code flatBits} to
     * power-of-2 widths ({@code 1, 2, 4, 8, 12}) for branchless SIMD reads, whereas the on-disk
     * {@code .lca} format requires exact {@code ceilLog2(paletteLen)}. When padded, callers fall
     * back cleanly to {@link #toMaterializedModeASection()} ({@code goldleaf-ADR-040}, {@code S-004}).</p>
     */
    public boolean isDirectGatherWriteCompatible() {
        if ((this.blockMode & 3) != BLOCK_MODE_FLAT_BITPACK) {
            return true;
        }
        final int palLen = this.paletteRuntimeIds.length;
        if (palLen < 2) {
            return false;
        }
        final int exactBits = 32 - Integer.numberOfLeadingZeros(palLen - 1);
        return (this.flatBits & 0xFF) == exactBits;
    }

    /**
     * Emits a zero-copy {@link LcaModeABlockSection.DirectModeASectionRef} for ordered vectored
     * {@code FileChannel.write(ByteBuffer[])} gather writes ({@code goldleaf-ADR-030}). Performs
     * zero {@code byte[]} allocations or copies.
     */
    public LcaModeABlockSection.DirectModeASectionRef toDirectModeASectionRef() {
        final SlabSliceView view = this.sliceView;
        return new LcaModeABlockSection.DirectModeASectionRef(
            this.curveId & 3,
            this.blockMode & 3,
            this.flatBits & 0xFF,
            this.octreeMask64,
            this.paletteRuntimeIds.length,
            view.slabBuf,
            view.payloadOffset,
            this.payloadLength
        );
    }

    /**
     * Pins the backing GPU slab (if any) for the duration of a vectored gather write
     * ({@code S-002}). Disk-read off-heap backings keep their {@link ByteBuffer} alive via
     * {@link LcaModeABlockSection.DirectModeASectionRef} and return {@code true}.
     */
    public boolean tryPinForGatherWrite() {
        synchronized (this.gatherPinEvacLock) {
            final GoldLeafActivePinnedArena.ActiveSlab active = this.sliceView.slab;
            if (active == null) {
                return true;
            }
            if (active.tryPinForIo()) {
                this.activeGatherWritePins++;
                return true;
            }
            return false;
        }
    }

    /**
     * Releases the gather-write I/O pin acquired via {@link #tryPinForGatherWrite()}.
     */
    public void releaseGatherWritePin() {
        synchronized (this.gatherPinEvacLock) {
            final GoldLeafActivePinnedArena.ActiveSlab active = this.sliceView.slab;
            if (active != null && this.activeGatherWritePins > 0) {
                this.activeGatherWritePins--;
                active.releaseIoPin();
            }
        }
    }

    /** Returns the current active gather/native pin depth for mechanical leak verification ({@code S-002}). */
    public int gatherWritePinCount() {
        synchronized (this.gatherPinEvacLock) {
            return this.activeGatherWritePins;
        }
    }

    /**
     * RAII-pins this {@code BLOCK_MODE_FLAT_BITPACK} or {@code BLOCK_MODE_DELTA_ROARING*} off-heap
     * slice via {@link #tryPinForGatherWrite()} ({@link GoldLeafActivePinnedArena.ActiveSlab#tryPinForIo()})
     * and populates {@code outView} with native pointers to the live slab payload, 256-byte
     * {@code paletteFlagLut} (or {@code GlDeltaRoaringAuxHeader} + diff-container list), and
     * synchronized off-heap dirty-overlay mirror ({@code goldleaf-ADR-030}, {@code goldleaf-ADR-040},
     * {@code DSN-2}, {@code S-002}).
     *
     * <p>Must be invoked on the owning region {@code TickThread} prior to quiescent read-only worker
     * fan-out. When this method returns {@code true}, the caller MUST unconditionally invoke
     * {@link #releaseGatherWritePin()} in a {@code finally} block.</p>
     */
    public boolean tryPinForNativeRead(final NativeLiveFlatView outView) {
        if (outView == null || this.leaseReleased.get()) {
            return false;
        }
        final int bMode = this.blockMode & 3;
        final boolean flatMode = (bMode == BLOCK_MODE_FLAT_BITPACK);
        final boolean deltaRoaringMode = (bMode == BLOCK_MODE_DELTA_ROARING || bMode == BLOCK_MODE_DELTA_ROARING_FULL_MASK);
        if (!flatMode && !deltaRoaringMode) {
            return false;
        }
        final int fb = this.flatBits & 0xFF;
        if (flatMode && fb != 1 && fb != 2 && fb != 4 && fb != 8) {
            return false;
        }
        final int palLen = this.palette.length;
        if (palLen <= 0 || palLen > 256) {
            return false;
        }
        if (deltaRoaringMode && (this.payloadLength < 0 || this.containerOffsets.length != palLen - 1)) {
            return false;
        }
        if (!tryPinForGatherWrite()) {
            return false;
        }
        boolean success = false;
        try {
            final SlabSliceView view = this.sliceView;
            if (view == null || view.slabBuf == null || !view.slabBuf.isDirect()) {
                return false;
            }
            final NativeVoxelAuxHolder aux = getOrCreateNativeVoxelAux();
            if (aux == null) {
                return false;
            }
            // Single volatile capture on owning region TickThread guarantees consistent snapshot for
            // uniform-flag collapse and dirty_entries mirror (S-001, S-005).
            final DirtyOverlay ov = this.dirtyOverlay;
            aux.syncDirtyOverlay(ov, this.stateById);
            if (aux.uniformFlags4 >= 0 && aux.syncedDirtyCount == 0) {
                outView.payloadAddr = 0L;
                outView.paletteFlagsAddr = 0L;
                outView.dirtyEntriesAddr = 0L;
                outView.dirtyCount = 0;
                outView.palLen = palLen;
                outView.flatBits = 0;
                outView.tileMode = SectionVoxelTileArena.TILE_MODE_UNIFORM;
                outView.summaryMask = aux.uniformFlags4;
                success = true;
                return true;
            }
            final MemorySegment slabSeg = MemorySegment.ofBuffer(view.slabBuf);
            outView.payloadAddr = slabSeg.address() + view.payloadOffset;
            outView.paletteFlagsAddr = aux.paletteFlagLut.segment().address();
            outView.dirtyCount = aux.syncedDirtyCount;
            outView.dirtyEntriesAddr = (aux.syncedDirtyCount > 0 && aux.dirtyMirrorBlock != null)
                ? aux.dirtyMirrorBlock.segment().address()
                : 0L;
            outView.palLen = palLen;
            outView.flatBits = flatMode ? fb : (this.curveId & 3);
            outView.tileMode = flatMode
                ? SectionVoxelTileArena.TILE_MODE_LIVE_FLAT_BITPACK
                : SectionVoxelTileArena.TILE_MODE_LIVE_DELTA_ROARING;
            outView.summaryMask = aux.summaryMask;
            success = true;
            return true;
        } finally {
            if (!success) {
                releaseGatherWritePin();
            }
        }
    }

    private @Nullable NativeVoxelAuxHolder getOrCreateNativeVoxelAux() {
        NativeVoxelAuxHolder aux = this.nativeVoxelAux;
        if (aux != null) {
            return aux;
        }
        synchronized (this.nativeAuxLock) {
            aux = this.nativeVoxelAux;
            if (aux != null) {
                return aux;
            }
            if (this.leaseReleased.get()) {
                return null;
            }
            final int palLen = this.palette.length;
            final byte[] palFlags = new byte[palLen];
            boolean anyNonAir = false;
            boolean hasFluid = false;
            boolean hasSpecial = false;
            boolean allSameFlags = true;
            byte firstFlags = 0;
            for (int i = 0; i < palLen; i++) {
                final byte flags = SectionVoxelTileArena.classifyBlockState(this.palette[i]);
                palFlags[i] = flags;
                if (i == 0) {
                    firstFlags = flags;
                } else if (flags != firstFlags) {
                    allSameFlags = false;
                }
                if (flags != 0) {
                    anyNonAir = true;
                    if ((flags & SectionVoxelTileArena.VOXEL_FLUID) != 0) {
                        hasFluid = true;
                    }
                    if ((flags & SectionVoxelTileArena.VOXEL_HAZARD_SPECIAL) != 0) {
                        hasSpecial = true;
                    }
                }
            }
            final boolean deltaRoaringMode =
                (this.blockMode & 3) == BLOCK_MODE_DELTA_ROARING
                    || (this.blockMode & 3) == BLOCK_MODE_DELTA_ROARING_FULL_MASK;
            int diffCount = 0;
            if (deltaRoaringMode) {
                for (int m = 0; m < this.containerOffsets.length; m++) {
                    if (palFlags[m + 1] != firstFlags) {
                        diffCount++;
                    }
                }
            }
            final long blockBytes = deltaRoaringMode
                ? (DELTA_ROARING_AUX_HEADER_BYTES + (long) diffCount * 4L)
                : 256L;
            final NativeOffHeapAllocator.NativeBlock lut = NativeOffHeapAllocator.allocateZeroed(blockBytes, 64L, true);
            final MemorySegment seg = lut.segment();
            for (int i = 0; i < palLen; i++) {
                seg.set(ValueLayout.JAVA_BYTE, i, palFlags[i]);
            }
            if (deltaRoaringMode) {
                seg.set(LONG_LE, 256L, this.octreeMask64);
                seg.set(INT_LE, 264L, this.payloadLength);
                seg.set(SHORT_LE, 268L, (short) diffCount);
                seg.set(ValueLayout.JAVA_BYTE, 270L, (byte) (this.curveId & 3));
                seg.set(ValueLayout.JAVA_BYTE, 271L, (byte) (this.activeSlabMask4 & 0x0F));
                int wIdx = 0;
                for (int m = 0; m < this.containerOffsets.length; m++) {
                    final int flags4 = palFlags[m + 1] & 0x0F;
                    if (flags4 != (firstFlags & 0x0F)) {
                        final int packed = (this.containerOffsets[m] & 0x7FFF) | ((m + 1) << 16) | (flags4 << 24);
                        seg.set(INT_LE, DELTA_ROARING_AUX_HEADER_BYTES + (long) wIdx * 4L, packed);
                        wIdx++;
                    }
                }
            }
            byte summary = 0;
            if (!anyNonAir) {
                summary |= SectionVoxelTileArena.TILE_SUMMARY_ALL_AIR;
            }
            if (hasFluid) {
                summary |= SectionVoxelTileArena.TILE_SUMMARY_HAS_FLUID;
            }
            if (hasSpecial) {
                summary |= SectionVoxelTileArena.TILE_SUMMARY_HAS_SPECIAL;
            }
            final byte uniformFlags4 = allSameFlags ? (byte) (firstFlags & 0x0F) : (byte) -1;
            aux = new NativeVoxelAuxHolder(lut, summary, uniformFlags4);
            this.nativeVoxelAux = aux;
            this.nativeVoxelAuxCleanable = NATIVE_VOXEL_AUX_CLEANER.register(this, aux);
            return aux;
        }
    }

    public static long totalMaterializedCopiesForTest() {
        return TOTAL_MATERIALIZED_COPIES.get();
    }

    public static void resetMaterializedCopiesForTest() {
        TOTAL_MATERIALIZED_COPIES.set(0L);
    }

    public static long threadReadCachePromoteCountForTest() {
        return 0L;
    }

    public static void clearThreadReadCacheForTest() {
        // ReadCache removed
    }

    public long octreeMask64() {
        return this.octreeMask64;
    }

    public BlockState[] palette() {
        return this.palette;
    }

    public int[] paletteRuntimeIds() {
        return this.paletteRuntimeIds;
    }

    public @Nullable String worldId() {
        return this.worldId;
    }

    /**
     * Materializes an {@link LcaModeABlockSection} wrapper on demand for {@code anvil-api:1.0.0}
     * disk serialization ({@code writeFreshChunkDirectModeA}) by slicing only the compact Mode A
     * payload bytes (zero voxel decompression or re-encoding).
     */
    public @Nullable LcaModeABlockSection toMaterializedModeASection() {
        TOTAL_MATERIALIZED_COPIES.incrementAndGet();
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            return LcaModeABlockSection.encodeFromRuntimeVoxels(materializeRuntimeVoxels(null));
        }
        final SlabSliceView view = this.sliceView;
        final byte[] compactCopy = new byte[this.payloadLength];
        view.slabBuf.get(view.payloadOffset, compactCopy, 0, this.payloadLength);
        return LcaModeABlockSection.fromPreEncodedDeltaRoaring(
            compactCopy,
            0,
            this.payloadLength,
            this.curveId & 3,
            this.blockMode & 3,
            this.octreeMask64,
            this.paletteRuntimeIds
        );
    }

    /**
     * Emits a standalone {@code .lca} {@code SectionFrame} directly from the pinned off-heap slab
     * for {@code LCA_NET_V1} wire streaming without inflating voxels or allocating an intermediate
     * {@link LcaModeABlockSection}.
     */
    public byte[] toWireSectionFrameBytes() {
        final int palLen = this.paletteRuntimeIds.length;
        final int cId = this.curveId & 3;
        final int bMode = this.blockMode & 3;
        int palVarIntBytes = varIntSize(palLen);
        for (int i = 0; i < palLen; i++) {
            palVarIntBytes += varIntSize(this.paletteRuntimeIds[i]);
        }
        final boolean hasMask = bMode != BLOCK_MODE_DELTA_ROARING_FULL_MASK;
        final int totalLen = 1 + (hasMask ? 8 : 0) + palVarIntBytes + this.payloadLength;
        final byte[] out = new byte[totalLen];
        int pos = 0;
        out[pos++] = (byte) ((cId << 6) | (bMode << 4));
        if (hasMask) {
            final long mask = this.octreeMask64;
            out[pos++] = (byte) (mask >>> 56);
            out[pos++] = (byte) (mask >>> 48);
            out[pos++] = (byte) (mask >>> 40);
            out[pos++] = (byte) (mask >>> 32);
            out[pos++] = (byte) (mask >>> 24);
            out[pos++] = (byte) (mask >>> 16);
            out[pos++] = (byte) (mask >>> 8);
            out[pos++] = (byte) mask;
        }
        pos = writeVarInt(out, pos, palLen);
        for (int i = 0; i < palLen; i++) {
            pos = writeVarInt(out, pos, this.paletteRuntimeIds[i]);
        }
        final SlabSliceView view = this.sliceView;
        view.slabBuf.get(view.payloadOffset, out, pos, this.payloadLength);
        return out;
    }

    public int[] exportDirtyOverlayEntries() {
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null) {
            return new int[0];
        }
        final int count = ov.count;
        if (count <= 0) {
            return new int[0];
        }
        final int[] slots = ov.slots;
        final int limit = ov.linear ? Math.min(count, slots.length) : slots.length;
        final int[] out = new int[count];
        int n = 0;
        for (int i = 0; i < limit; i++) {
            final int entry = (int) INT_ARRAY_VH.getAcquire(slots, i);
            if (entry != 0) {
                if (n == out.length) {
                    return Arrays.copyOf(out, n);
                }
                out[n++] = entry;
            }
        }
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    synchronized int @Nullable [] snapshotDirtyMergedVoxels() {
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            return null;
        }
        return materializeRuntimeVoxels(ov);
    }

    public synchronized @Nullable OffHeapCompactionResult promoteToOffHeapFlatBitPack(
        final GoldLeafActivePinnedArena arena
    ) {
        final int[] voxels = materializeRuntimeVoxels(this.dirtyOverlay);
        return encodeFlatBitPackToActiveSlab(
            voxels,
            arena,
            this.stateById,
            this.idByState,
            this.worldId
        );
    }

    public synchronized @Nullable OffHeapCompactionResult compactDirtyToOffHeapSlabOffThread(
        final GoldLeafActivePinnedArena arena
    ) {
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            return null;
        }
        final int[] voxels = materializeRuntimeVoxels(ov);
        return encodeFlatBitPackToActiveSlab(
            voxels,
            arena,
            this.stateById,
            this.idByState,
            this.worldId
        );
    }

    /**
     * Encodes 4,096 runtime block-state IDs directly into an off-heap {@code BLOCK_MODE_FLAT_BITPACK}
     * slice inside {@code arena} using C11 {@code gl_lca_pack_ordinals_flat_bitpack} (with bit-exact
     * Java fallback), avoiding all Java-heap {@code SimpleBitStorage} {@code long[]} and on-heap
     * {@code byte[]} allocations ({@code goldleaf-ADR-040}, {@code S-002}).
     *
     * @return an {@link OffHeapCompactionResult} (with {@code compactedBacking == null} if uniform),
     *         or {@code null} if {@code arena} is over its off-heap budget or encoding fails
     */
    public static @Nullable OffHeapCompactionResult encodeFlatBitPackToActiveSlab(
        final int[] runtimeVoxels4096,
        final GoldLeafActivePinnedArena arena,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId
    ) {
        if (runtimeVoxels4096 == null || runtimeVoxels4096.length != SECTION_VOXELS || arena == null) {
            return null;
        }
        final int firstId = runtimeVoxels4096[0] & STATE_ID_MASK;
        boolean allUniform = true;
        for (int i = 1; i < SECTION_VOXELS; i++) {
            if ((runtimeVoxels4096[i] & STATE_ID_MASK) != firstId) {
                allUniform = false;
                break;
            }
        }
        if (allUniform) {
            final BlockState st = stateById.apply(firstId);
            return new OffHeapCompactionResult(null, st != null ? st : Blocks.AIR.defaultBlockState());
        }
        if (arena.isOverOffHeapBudget()) {
            return null;
        }

        // Build compact distinct palette + 4,096 YZX ordinals
        final int[] ordinals = new int[SECTION_VOXELS];
        final int[] palIdsTmp = new int[64];
        int[] palIds = palIdsTmp;
        int palLen = 0;
        // Small linear/hash map for distinct runtime state IDs
        int hashCap = 128;
        int[] hashKeys = new int[hashCap];
        int[] hashVals = new int[hashCap];
        Arrays.fill(hashKeys, -1);
        int hashMask = hashCap - 1;

        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int id = runtimeVoxels4096[i] & STATE_ID_MASK;
            int slot = (id * 0x9E3779B9) & hashMask;
            int ord = -1;
            while (true) {
                final int k = hashKeys[slot];
                if (k == id) {
                    ord = hashVals[slot];
                    break;
                }
                if (k < 0) {
                    ord = palLen++;
                    if (ord == palIds.length) {
                        palIds = Arrays.copyOf(palIds, palIds.length << 1);
                    }
                    palIds[ord] = id;
                    hashKeys[slot] = id;
                    hashVals[slot] = ord;
                    if (palLen * 2 >= hashCap) {
                        final int newCap = hashCap << 1;
                        final int newMask = newCap - 1;
                        final int[] newKeys = new int[newCap];
                        final int[] newVals = new int[newCap];
                        Arrays.fill(newKeys, -1);
                        for (int j = 0; j < hashCap; j++) {
                            if (hashKeys[j] >= 0) {
                                int ns = (hashKeys[j] * 0x9E3779B9) & newMask;
                                while (newKeys[ns] >= 0) {
                                    ns = (ns + 1) & newMask;
                                }
                                newKeys[ns] = hashKeys[j];
                                newVals[ns] = hashVals[j];
                            }
                        }
                        hashCap = newCap;
                        hashMask = newMask;
                        hashKeys = newKeys;
                        hashVals = newVals;
                    }
                    break;
                }
                slot = (slot + 1) & hashMask;
            }
            ordinals[i] = ord;
        }

        final int flatBits = selectFlatBits(palLen);
        if (flatBits <= 0 || flatBits > 12) {
            return null;
        }
        final int[] paletteRuntimeIds = Arrays.copyOf(palIds, palLen);
        final BlockState[] palette = new BlockState[palLen];
        for (int i = 0; i < palLen; i++) {
            final BlockState st = stateById.apply(paletteRuntimeIds[i]);
            if (st == null) {
                return null;
            }
            palette[i] = st;
        }

        final int requiredBytes = (SECTION_VOXELS * flatBits + 7) >>> 3;
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, requiredBytes);
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            final long[] octreeOut = new long[1];
            final int nativeRc = GoldLeafNativeBridge.lcaPackOrdinalsFlatBitpack(
                ordinals,
                flatBits,
                palLen,
                YZX_TO_OCTANT6,
                MemorySegment.ofBuffer(slabBuf),
                payloadOffset,
                slabBuf.capacity(),
                octreeOut
            );
            final long octreeMask;
            if (nativeRc == GoldLeafNativeBridge.GL_OK) {
                octreeMask = octreeOut[0];
            } else {
                octreeMask = packOrdinalsFlatBitpackJava(ordinals, flatBits, slabBuf, payloadOffset, requiredBytes);
            }
            slab.commitBytes(requiredBytes);
            final GoldLeafOffHeapModeABlockSectionBacking backing = new GoldLeafOffHeapModeABlockSectionBacking(
                slab,
                slabBuf,
                payloadOffset,
                requiredBytes,
                CURVE_YZX,
                BLOCK_MODE_FLAT_BITPACK,
                flatBits,
                octreeMask,
                palette,
                paletteRuntimeIds,
                EMPTY_SHORTS,
                null,
                resolveConfiguredHotPromoteThreshold(),
                stateById,
                idByState,
                worldId
            );
            slab.registerEvacuableBacking(backing);
            arena.recordZeroCopySectionActivated();
            return new OffHeapCompactionResult(backing, palette[0]);
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    private static int selectFlatBits(final int palLen) {
        if (palLen <= 2) {
            return 1;
        }
        if (palLen <= 4) {
            return 2;
        }
        if (palLen <= 16) {
            return 4;
        }
        if (palLen <= 256) {
            return 8;
        }
        if (palLen <= 4096) {
            return 12;
        }
        return -1;
    }

    private static long packOrdinalsFlatBitpackJava(
        final int[] ordinals,
        final int flatBits,
        final ByteBuffer dst,
        final int offset,
        final int requiredBytes
    ) {
        long octreeMask = 0L;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            if (ordinals[i] != 0) {
                octreeMask |= 1L << YZX_TO_OCTANT6[i];
            }
        }
        if (flatBits == 1) {
            for (int b = 0; b < 512; b++) {
                final int base = b << 3;
                int acc = 0;
                for (int k = 0; k < 8; k++) {
                    if (ordinals[base + k] != 0) {
                        acc |= (1 << k);
                    }
                }
                dst.put(offset + b, (byte) acc);
            }
            return octreeMask;
        }
        if (flatBits == 2) {
            for (int b = 0; b < 1024; b++) {
                final int base = b << 2;
                final int v = (ordinals[base] & 3)
                    | ((ordinals[base + 1] & 3) << 2)
                    | ((ordinals[base + 2] & 3) << 4)
                    | ((ordinals[base + 3] & 3) << 6);
                dst.put(offset + b, (byte) v);
            }
            return octreeMask;
        }
        if (flatBits == 4) {
            for (int b = 0; b < 2048; b++) {
                final int base = b << 1;
                final int v = (ordinals[base] & 0xF) | ((ordinals[base + 1] & 0xF) << 4);
                dst.put(offset + b, (byte) v);
            }
            return octreeMask;
        }
        if (flatBits == 8) {
            for (int i = 0; i < SECTION_VOXELS; i++) {
                dst.put(offset + i, (byte) ordinals[i]);
            }
            return octreeMask;
        }
        for (int i = 0; i < requiredBytes; i++) {
            dst.put(offset + i, (byte) 0);
        }
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int ord = ordinals[i];
            if (ord != 0) {
                final int bitPos = i * flatBits;
                final int byteIdx = bitPos >>> 3;
                final int bitOff = bitPos & 7;
                final int shifted = ord << bitOff;
                dst.put(offset + byteIdx, (byte) ((dst.get(offset + byteIdx) & 0xFF) | (shifted & 0xFF)));
                if (byteIdx + 1 < requiredBytes) {
                    dst.put(offset + byteIdx + 1, (byte) ((dst.get(offset + byteIdx + 1) & 0xFF) | ((shifted >>> 8) & 0xFF)));
                }
                if (byteIdx + 2 < requiredBytes && bitOff + flatBits > 16) {
                    dst.put(offset + byteIdx + 2, (byte) ((dst.get(offset + byteIdx + 2) & 0xFF) | ((shifted >>> 16) & 0xFF)));
                }
            }
        }
        return octreeMask;
    }

    public synchronized GoldLeafModeABlockSectionBacking.@Nullable CompactionResult compactDirtyOffThread() {
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            return null;
        }
        final int[] voxels = materializeRuntimeVoxels(ov);
        final int firstId = voxels[0];
        boolean uniform = true;
        for (int i = 1; i < SECTION_VOXELS; i++) {
            if (voxels[i] != firstId) {
                uniform = false;
                break;
            }
        }
        if (uniform) {
            final BlockState uniformState = this.stateById.apply(firstId);
            return new GoldLeafModeABlockSectionBacking.CompactionResult(
                null,
                uniformState != null ? uniformState : this.palette[0]
            );
        }
        final GoldLeafModeABlockSectionBacking compacted = GoldLeafModeABlockSectionBacking.fromRuntimeVoxels(
            voxels,
            this.worldId,
            this.stateById,
            this.idByState
        );
        if (compacted == null) {
            return null;
        }
        return new GoldLeafModeABlockSectionBacking.CompactionResult(compacted, compacted.uniformFallback());
    }

    public int @Nullable [] extractCleanDictVoxels(final int[] paletteDictIds) {
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov != null && ov.count > 0) {
            return null;
        }
        if (paletteDictIds == null || paletteDictIds.length < this.palette.length) {
            return null;
        }
        final int[] ordinals = new int[SECTION_VOXELS];
        materializeOrdinals(ordinals);
        final int palLen = this.palette.length;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int ord = ordinals[i];
            ordinals[i] = paletteDictIds[ord < palLen ? ord : 0];
        }
        return ordinals;
    }

    @Override
    public BlockState get(final int x, final int y, final int z) {
        return getByIndex(((y & 15) << 8) | ((z & 15) << 4) | (x & 15));
    }

    @Override
    public BlockState getByIndex(final int index) {
        final int pos12 = index & 0xFFF;
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov != null) {
            final int overrideId = ov.lookup(pos12);
            if (overrideId >= 0) {
                final BlockState st = this.stateById.apply(overrideId);
                return st != null ? st : this.palette[0];
            }
        }
        final int ord = queryVoxelOrdinal(pos12);
        return (ord >= 0 && ord < this.palette.length)
            ? this.palette[ord]
            : (this.palette.length > 0 ? this.palette[0] : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
    }

    @Override
    public void set(final int x, final int y, final int z, final BlockState value) {
        setByIndex(((y & 15) << 8) | ((z & 15) << 4) | (x & 15), value);
    }

    @Override
    public synchronized void setByIndex(final int index, final BlockState value) {
        Objects.requireNonNull(value, "value");
        final int pos12 = index & 0xFFF;
        final int newId = this.idByState.applyAsInt(value) & STATE_ID_MASK;
        putDirtyLocked(pos12, newId);
    }

    @Override
    public synchronized BlockState getAndSet(final int x, final int y, final int z, final BlockState value) {
        Objects.requireNonNull(value, "value");
        final int pos12 = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        final BlockState previous = getByIndex(pos12);
        final int newId = this.idByState.applyAsInt(value) & STATE_ID_MASK;
        putDirtyLocked(pos12, newId);
        return previous;
    }

    @Override
    public boolean maybeHas(final Predicate<BlockState> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        for (final BlockState st : this.palette) {
            if (predicate.test(st)) {
                return true;
            }
        }
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov != null) {
            final int[] slots = ov.slots;
            final int limit = ov.linear ? Math.min(ov.count, slots.length) : slots.length;
            for (int i = 0; i < limit; i++) {
                final int entry = (int) INT_ARRAY_VH.getAcquire(slots, i);
                if (entry != 0) {
                    final BlockState st = this.stateById.apply(entry & STATE_ID_MASK);
                    if (st != null && predicate.test(st)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Override
    public void count(final PalettedContainer.CountConsumer<BlockState> output) {
        Objects.requireNonNull(output, "output");
        final int palLen = this.palette.length;
        final DirtyOverlay ov = this.dirtyOverlay;
        final int ovCount = ov != null ? ov.count : 0;
        if ((ov == null || ovCount == 0)
            && this.precomputedPaletteVoxelCounts != null
            && this.precomputedPaletteVoxelCounts.length == palLen) {
            for (int i = 0; i < palLen; i++) {
                final int c = this.precomputedPaletteVoxelCounts[i];
                if (c > 0) {
                    output.accept(this.palette[i], c);
                }
            }
            return;
        }
        final int[] counts = new int[palLen];
        countOrdinals(counts);
        if (ov == null || ovCount == 0) {
            for (int i = 0; i < palLen; i++) {
                if (counts[i] > 0) {
                    output.accept(this.palette[i], counts[i]);
                }
            }
            return;
        }
        int[] extraIds = new int[Math.max(4, ovCount)];
        int[] extraCounts = new int[extraIds.length];
        int extraLen = 0;

        final int[] slots = ov.slots;
        final int limit = ov.linear ? Math.min(ovCount, slots.length) : slots.length;
        for (int s = 0; s < limit; s++) {
            final int entry = (int) INT_ARRAY_VH.getAcquire(slots, s);
            if (entry == 0) {
                continue;
            }
            final int pos12 = (entry >>> 19) - 1;
            final int newId = entry & STATE_ID_MASK;
            final int baseOrd = queryVoxelOrdinal(pos12);
            if (baseOrd < palLen) {
                counts[baseOrd]--;
            }
            int matchedPal = -1;
            for (int i = 0; i < palLen; i++) {
                if (this.paletteRuntimeIds[i] == newId) {
                    matchedPal = i;
                    break;
                }
            }
            if (matchedPal >= 0) {
                counts[matchedPal]++;
            } else {
                int extraIdx = -1;
                for (int i = 0; i < extraLen; i++) {
                    if (extraIds[i] == newId) {
                        extraIdx = i;
                        break;
                    }
                }
                if (extraIdx >= 0) {
                    extraCounts[extraIdx]++;
                } else {
                    if (extraLen == extraIds.length) {
                        extraIds = Arrays.copyOf(extraIds, extraIds.length << 1);
                        extraCounts = Arrays.copyOf(extraCounts, extraCounts.length << 1);
                    }
                    extraIds[extraLen] = newId;
                    extraCounts[extraLen] = 1;
                    extraLen++;
                }
            }
        }
        for (int i = 0; i < palLen; i++) {
            if (counts[i] > 0) {
                output.accept(this.palette[i], counts[i]);
            }
        }
        for (int i = 0; i < extraLen; i++) {
            if (extraCounts[i] > 0) {
                final BlockState st = this.stateById.apply(extraIds[i]);
                if (st != null) {
                    output.accept(st, extraCounts[i]);
                }
            }
        }
    }

    @Override
    public void forEachDistinct(final Consumer<BlockState> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        count((state, cnt) -> {
            if (cnt > 0) {
                consumer.accept(state);
            }
        });
    }

    @Override
    public void forEachMatchingCoordinate(final Predicate<BlockState> predicate, final IntConsumer pos12Consumer) {
        Objects.requireNonNull(predicate, "predicate");
        Objects.requireNonNull(pos12Consumer, "pos12Consumer");
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            final int palLen = this.palette.length;
            final boolean[] matching = new boolean[palLen];
            boolean anyMatch = false;
            for (int i = 0; i < palLen; i++) {
                if (predicate.test(this.palette[i])) {
                    matching[i] = true;
                    anyMatch = true;
                }
            }
            if (!anyMatch) {
                return;
            }
            if (matching[0] || (this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
                final int[] ordinals = new int[SECTION_VOXELS];
                materializeOrdinals(ordinals);
                for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
                    final int ord = ordinals[yzx];
                    if (ord < palLen && matching[ord]) {
                        pos12Consumer.accept(yzx);
                    }
                }
                return;
            }
            final int cId = this.curveId & 3;
            final int[] curveToYzx = CURVE_TO_YZX[cId];
            final int[] chunkBase = buildChunkBase(cId, this.octreeMask64);
            final int chunkShift = (cId == CURVE_H3) ? 6 : 10;
            final int chunkMask = (1 << chunkShift) - 1;
            final SlabSliceView view = this.sliceView;
            final int limit = view.payloadOffset + this.payloadLength;
            for (int i = 0; i < this.containerOffsets.length; i++) {
                if (!matching[i + 1]) {
                    continue;
                }
                emitContainerCoordinates(
                    view.slabBuf,
                    view.littleEndianBuf,
                    view.payloadOffset + (this.containerOffsets[i] & 0x7FFF),
                    limit,
                    curveToYzx,
                    chunkBase,
                    chunkShift,
                    chunkMask,
                    pos12Consumer
                );
            }
            return;
        }
        final int[] voxels = materializeRuntimeVoxels(ov);
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final BlockState st = this.stateById.apply(voxels[i]);
            if (st != null && predicate.test(st)) {
                pos12Consumer.accept(i);
            }
        }
    }

    @Override
    public int getSerializedSize(final IdMap<BlockState> globalMap) {
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            return computeCleanWireSize(globalBits);
        }
        final int currentVersion = ov.version;
        final WireScratch scratch = WIRE_SCRATCH.get();
        final int distinctLen = prepareDirtyWire(scratch, ov, currentVersion);
        if (distinctLen == 1) {
            return 1 + varIntSize(scratch.distinctIds[0]);
        }
        if (distinctLen <= 256) {
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(distinctLen - 1));
            final int entriesPerLong = 64 / bits;
            final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
            int size = 1 + varIntSize(distinctLen);
            for (int i = 0; i < distinctLen; i++) {
                size += varIntSize(scratch.distinctIds[i]);
            }
            return size + (numLongs << 3);
        }
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        return 1 + (numLongs << 3);
    }

    @Override
    public int getSerializedSize(final IdMap<BlockState> globalMap, final BlockState @Nullable [] presetValues) {
        if (presetValues == null || presetValues.length == 0) {
            return getSerializedSize(globalMap);
        }
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final DirtyOverlay ov = this.dirtyOverlay;
        final WireScratch scratch = WIRE_SCRATCH.get();
        if (ov == null || ov.count == 0) {
            final int baseLen = this.paletteRuntimeIds.length;
            if (baseLen == 1 && this.palette[0] == Blocks.AIR.defaultBlockState()) {
                return 1 + varIntSize(this.paletteRuntimeIds[0]);
            }
            if (baseLen > 256) {
                final int entriesPerLong = 64 / globalBits;
                final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
                return 1 + (numLongs << 3);
            }
            final int mergedLen = mergePaletteIds(this.paletteRuntimeIds, baseLen, presetValues, globalMap, scratch.mergedIds, null, false);
            return computeMergedWireSize(scratch.mergedIds, mergedLen, globalBits);
        }
        final int currentVersion = ov.version;
        final int distinctLen = prepareDirtyWire(scratch, ov, currentVersion);
        if (distinctLen == 1) {
            final BlockState single = this.stateById.apply(scratch.distinctIds[0]);
            if (single == Blocks.AIR.defaultBlockState()) {
                return 1 + varIntSize(scratch.distinctIds[0]);
            }
        }
        if (distinctLen > 256) {
            final int entriesPerLong = 64 / globalBits;
            final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
            return 1 + (numLongs << 3);
        }
        final int mergedLen = mergePaletteIds(scratch.distinctIds, distinctLen, presetValues, globalMap, scratch.mergedIds, null, false);
        return computeMergedWireSize(scratch.mergedIds, mergedLen, globalBits);
    }

    @Override
    public boolean supportsWriteVanillaWithPresets() {
        return true;
    }

    @Override
    public boolean writeVanillaWithPresets(
        final FriendlyByteBuf buffer,
        final IdMap<BlockState> globalMap,
        final io.papermc.paper.antixray.@Nullable ChunkPacketInfo<BlockState> chunkPacketInfo,
        final int chunkSectionIndex,
        final BlockState @Nullable [] presetValues
    ) {
        if (chunkPacketInfo == null && (presetValues == null || presetValues.length == 0)) {
            writeVanilla(buffer, globalMap);
            return true;
        }
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final DirtyOverlay ov = this.dirtyOverlay;
        final WireScratch scratch = WIRE_SCRATCH.get();
        final boolean needPalette = chunkPacketInfo != null;
        if (ov == null || ov.count == 0) {
            writeCleanWireWithPresets(buffer, globalMap, globalBits, chunkPacketInfo, chunkSectionIndex, presetValues, scratch, needPalette);
            return true;
        }
        final int currentVersion = ov.version;
        final int distinctLen = prepareDirtyWire(scratch, ov, currentVersion);
        final int[] voxels = scratch.ordinals;
        if (distinctLen == 1) {
            final int singleId = scratch.distinctIds[0];
            final BlockState singleState = this.stateById.apply(singleId);
            if (presetValues == null || presetValues.length == 0 || singleState == Blocks.AIR.defaultBlockState()) {
                buffer.writeByte(0);
                buffer.writeVarInt(singleId);
                if (chunkPacketInfo != null) {
                    chunkPacketInfo.setBits(chunkSectionIndex, 0);
                    chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
                    chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
                }
                return true;
            }
        }
        if (distinctLen <= 256) {
            final int mergedLen = mergePaletteIds(
                scratch.distinctIds,
                distinctLen,
                presetValues,
                globalMap,
                scratch.mergedIds,
                needPalette ? scratch.mergedStates : null,
                false
            );
            if (mergedLen == 1) {
                buffer.writeByte(0);
                buffer.writeVarInt(scratch.mergedIds[0]);
                if (chunkPacketInfo != null) {
                    chunkPacketInfo.setBits(chunkSectionIndex, 0);
                    chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
                    chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
                }
                return true;
            }
            if (mergedLen <= 256) {
                final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(mergedLen - 1));
                buffer.writeByte(bits);
                buffer.writeVarInt(mergedLen);
                for (int i = 0; i < mergedLen; i++) {
                    buffer.writeVarInt(scratch.mergedIds[i]);
                }
                if (chunkPacketInfo != null) {
                    final BlockState[] statesCopy = Arrays.copyOf(scratch.mergedStates, mergedLen);
                    chunkPacketInfo.setBits(chunkSectionIndex, bits);
                    chunkPacketInfo.setPalette(chunkSectionIndex, new ColdAntiXrayPalette(statesCopy));
                    chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
                    chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
                }
                final int entriesPerLong = 64 / bits;
                final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
                if (distinctLen == 1) {
                    for (int w = 0; w < numLongs; w++) {
                        buffer.writeLong(0L);
                    }
                } else {
                    int idx = 0;
                    for (int w = 0; w < numLongs; w++) {
                        long word = 0L;
                        int shift = 0;
                        for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                            word |= ((long) scratch.lookupOrdinal(voxels[idx])) << shift;
                            shift += bits;
                        }
                        buffer.writeLong(word);
                    }
                }
                return true;
            }
        }
        buffer.writeByte(globalBits);
        if (chunkPacketInfo != null) {
            chunkPacketInfo.setBits(chunkSectionIndex, globalBits);
            chunkPacketInfo.setPalette(chunkSectionIndex, resolveGlobalBlockPalette(globalMap));
            chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
            chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
        }
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                word |= ((long) (voxels[idx] & STATE_ID_MASK)) << shift;
                shift += globalBits;
            }
            buffer.writeLong(word);
        }
        return true;
    }

    private void writeCleanWireWithPresets(
        final FriendlyByteBuf buffer,
        final IdMap<BlockState> globalMap,
        final int globalBits,
        final io.papermc.paper.antixray.@Nullable ChunkPacketInfo<BlockState> chunkPacketInfo,
        final int chunkSectionIndex,
        final BlockState @Nullable [] presetValues,
        final WireScratch scratch,
        final boolean needPalette
    ) {
        final int palLen = this.paletteRuntimeIds.length;
        if (palLen == 1 && (presetValues == null || presetValues.length == 0 || this.palette[0] == Blocks.AIR.defaultBlockState())) {
            buffer.writeByte(0);
            buffer.writeVarInt(this.paletteRuntimeIds[0]);
            if (chunkPacketInfo != null) {
                chunkPacketInfo.setBits(chunkSectionIndex, 0);
                chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
                chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
            }
            return;
        }
        if (palLen <= 256) {
            final int mergedLen = mergePaletteIds(
                this.paletteRuntimeIds,
                palLen,
                presetValues,
                globalMap,
                scratch.mergedIds,
                needPalette ? scratch.mergedStates : null,
                true
            );
            if (mergedLen == 1) {
                buffer.writeByte(0);
                buffer.writeVarInt(scratch.mergedIds[0]);
                if (chunkPacketInfo != null) {
                    chunkPacketInfo.setBits(chunkSectionIndex, 0);
                    chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
                    chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
                }
                return;
            }
            if (mergedLen <= 256) {
                final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(mergedLen - 1));
                buffer.writeByte(bits);
                buffer.writeVarInt(mergedLen);
                for (int i = 0; i < mergedLen; i++) {
                    buffer.writeVarInt(scratch.mergedIds[i]);
                }
                if (chunkPacketInfo != null) {
                    final BlockState[] statesCopy = Arrays.copyOf(scratch.mergedStates, mergedLen);
                    chunkPacketInfo.setBits(chunkSectionIndex, bits);
                    chunkPacketInfo.setPalette(chunkSectionIndex, new ColdAntiXrayPalette(statesCopy));
                    chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
                    chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
                }
                final int entriesPerLong = 64 / bits;
                final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
                if (palLen == 1) {
                    for (int w = 0; w < numLongs; w++) {
                        buffer.writeLong(0L);
                    }
                    return;
                }
                if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
                    int idx = 0;
                    for (int w = 0; w < numLongs; w++) {
                        long word = 0L;
                        int shift = 0;
                        for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                            final int ord = readFlatOrdinal(idx);
                            word |= ((long) (ord < palLen ? ord : 0)) << shift;
                            shift += bits;
                        }
                        buffer.writeLong(word);
                    }
                    return;
                }
                scratch.invalidateDirtyCache();
                materializeOrdinals(scratch.ordinals, scratch);
                final int[] ordinals = scratch.ordinals;
                int idx = 0;
                for (int w = 0; w < numLongs; w++) {
                    long word = 0L;
                    int shift = 0;
                    for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                        word |= ((long) ordinals[idx]) << shift;
                        shift += bits;
                    }
                    buffer.writeLong(word);
                }
                return;
            }
        }
        buffer.writeByte(globalBits);
        if (chunkPacketInfo != null) {
            chunkPacketInfo.setBits(chunkSectionIndex, globalBits);
            chunkPacketInfo.setPalette(chunkSectionIndex, resolveGlobalBlockPalette(globalMap));
            chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
            chunkPacketInfo.setPresetValues(chunkSectionIndex, presetValues);
        }
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            int idx = 0;
            for (int w = 0; w < numLongs; w++) {
                long word = 0L;
                int shift = 0;
                for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                    final int ord = readFlatOrdinal(idx);
                    final int stateId = this.paletteRuntimeIds[ord < palLen ? ord : 0];
                    word |= ((long) (stateId & STATE_ID_MASK)) << shift;
                    shift += globalBits;
                }
                buffer.writeLong(word);
            }
            return;
        }
        scratch.invalidateDirtyCache();
        materializeOrdinals(scratch.ordinals, scratch);
        final int[] ordinals = scratch.ordinals;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                final int ord = ordinals[idx];
                final int stateId = this.paletteRuntimeIds[ord < palLen ? ord : 0];
                word |= ((long) (stateId & STATE_ID_MASK)) << shift;
                shift += globalBits;
            }
            buffer.writeLong(word);
        }
    }

    private int mergePaletteIds(
        final int[] baseIds,
        final int baseLen,
        final BlockState @Nullable [] presetValues,
        final IdMap<BlockState> globalMap,
        final int[] outIds,
        final BlockState @Nullable [] outStates,
        final boolean useCleanPaletteStates
    ) {
        int len = baseLen;
        System.arraycopy(baseIds, 0, outIds, 0, baseLen);
        if (outStates != null) {
            if (useCleanPaletteStates) {
                System.arraycopy(this.palette, 0, outStates, 0, baseLen);
            } else {
                for (int i = 0; i < baseLen; i++) {
                    final BlockState st = this.stateById.apply(baseIds[i]);
                    outStates[i] = st != null ? st : this.palette[0];
                }
            }
        }
        if (presetValues == null || presetValues.length == 0) {
            return len;
        }
        for (final BlockState preset : presetValues) {
            if (preset == null) {
                continue;
            }
            final int presetId = globalMap.getId(preset);
            if (presetId < 0) {
                continue;
            }
            boolean exists = false;
            for (int i = 0; i < len; i++) {
                if (outIds[i] == presetId) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                if (len >= 256) {
                    return 257;
                }
                outIds[len] = presetId;
                if (outStates != null) {
                    outStates[len] = preset;
                }
                len++;
            }
        }
        return len;
    }

    private static int computeMergedWireSize(final int[] mergedIds, final int mergedLen, final int globalBits) {
        if (mergedLen == 1) {
            return 1 + varIntSize(mergedIds[0]);
        }
        if (mergedLen <= 256) {
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(mergedLen - 1));
            final int entriesPerLong = 64 / bits;
            final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
            int size = 1 + varIntSize(mergedLen);
            for (int i = 0; i < mergedLen; i++) {
                size += varIntSize(mergedIds[i]);
            }
            return size + (numLongs << 3);
        }
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        return 1 + (numLongs << 3);
    }

    @Override
    public void writeVanilla(final FriendlyByteBuf buffer, final IdMap<BlockState> globalMap) {
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            writeCleanWire(buffer, globalBits);
            return;
        }
        final int currentVersion = ov.version;
        final WireScratch scratch = WIRE_SCRATCH.get();
        final int distinctLen = prepareDirtyWire(scratch, ov, currentVersion);
        final int[] voxels = scratch.ordinals;
        if (distinctLen == 1) {
            buffer.writeByte(0);
            buffer.writeVarInt(scratch.distinctIds[0]);
            return;
        }
        if (distinctLen <= 256) {
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(distinctLen - 1));
            buffer.writeByte(bits);
            buffer.writeVarInt(distinctLen);
            for (int i = 0; i < distinctLen; i++) {
                buffer.writeVarInt(scratch.distinctIds[i]);
            }
            final int entriesPerLong = 64 / bits;
            final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
            int idx = 0;
            for (int w = 0; w < numLongs; w++) {
                long word = 0L;
                int shift = 0;
                for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                    word |= ((long) scratch.lookupOrdinal(voxels[idx])) << shift;
                    shift += bits;
                }
                buffer.writeLong(word);
            }
            return;
        }
        buffer.writeByte(globalBits);
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                word |= ((long) (voxels[idx] & STATE_ID_MASK)) << shift;
                shift += globalBits;
            }
            buffer.writeLong(word);
        }
    }

    private int prepareDirtyWire(final WireScratch scratch, final DirtyOverlay overlay, final int currentVersion) {
        if (scratch.matchesDirtyCache(this, overlay, currentVersion)) {
            return scratch.cachedDistinctLen;
        }
        scratch.invalidateDirtyCache();
        materializeOrdinals(scratch.ordinals, scratch);
        final int[] voxels = scratch.ordinals;
        final int palLen = this.paletteRuntimeIds.length;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int ord = voxels[i];
            voxels[i] = this.paletteRuntimeIds[ord < palLen ? ord : 0];
        }
        final int[] slots = overlay.slots;
        final int limit = overlay.linear ? Math.min(overlay.count, slots.length) : slots.length;
        for (int i = 0; i < limit; i++) {
            final int entry = (int) INT_ARRAY_VH.getAcquire(slots, i);
            if (entry != 0) {
                final int pos12 = (entry >>> 19) - 1;
                if (pos12 >= 0 && pos12 < SECTION_VOXELS) {
                    voxels[pos12] = entry & STATE_ID_MASK;
                }
            }
        }
        final int distinctLen = scratch.buildDistinctTable();
        scratch.cachedDirtyOwner = new java.lang.ref.WeakReference<>(this);
        scratch.cachedDirtyOverlay = overlay;
        scratch.cachedDirtyVersion = currentVersion;
        scratch.cachedDistinctLen = distinctLen;
        return distinctLen;
    }

    @Override
    public boolean isCleanUniform() {
        return false;
    }

    @Override
    public BlockState uniformFallback() {
        return this.palette[0];
    }

    @Override
    public void copyInto(final PalettedContainer<BlockState> destination) {
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov == null || ov.count == 0) {
            final int[] ordinals = new int[SECTION_VOXELS];
            materializeOrdinals(ordinals);
            final int palLen = this.palette.length;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = ordinals[i];
                destination.set(i, this.palette[ord < palLen ? ord : 0]);
            }
            return;
        }
        final int[] voxels = materializeRuntimeVoxels(ov);
        int lastId = -1;
        BlockState lastState = null;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int id = voxels[i];
            if (id != lastId) {
                lastId = id;
                lastState = this.stateById.apply(id);
            }
            destination.set(i, lastState != null ? lastState : this.palette[0]);
        }
    }

    @Override
    public int dirtyCount() {
        final DirtyOverlay ov = this.dirtyOverlay;
        return ov != null ? ov.count : 0;
    }

    @Override
    public boolean isFlatBitPack() {
        return (this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK;
    }

    @Override
    public boolean shouldPromoteToOffHeapFlatBitPack() {
        return !isFlatBitPack() && !this.outerRingReadOnly && this.hotReadPromoteReady && !this.activeRepackEnqueued.get();
    }

    @Override
    public boolean shouldCompactActiveDirtyOverlay() {
        final int threshold = this.hotPromoteDirtyThreshold;
        return threshold > 0 && dirtyCount() >= threshold && !this.activeRepackEnqueued.get();
    }

    @Override
    public boolean shouldPromoteToHotMutable() {
        if (SectionLifecycleSpi.strictActiveModeAEnabled()) {
            return false;
        }
        final int threshold = this.hotPromoteDirtyThreshold;
        return threshold > 0 && dirtyCount() >= threshold;
    }

    @Override
    public boolean shouldPromoteOnHotRead() {
        if (SectionLifecycleSpi.strictActiveModeAEnabled()) {
            return false;
        }
        return !this.outerRingReadOnly && this.hotReadPromoteReady;
    }

    @Override
    public void setOuterRingReadOnly(final boolean outerRingReadOnly) {
        this.outerRingReadOnly = outerRingReadOnly;
    }

    @Override
    public boolean isOuterRingReadOnly() {
        return this.outerRingReadOnly;
    }

    @Override
    public boolean tryDemoteCleanToCold() {
        return false;
    }

    @Override
    public synchronized ColdSectionBackingSpi<BlockState> snapshotCopy() {
        final SlabSliceView view = this.sliceView;
        final GoldLeafOffHeapModeABlockSectionBacking copy = new GoldLeafOffHeapModeABlockSectionBacking(
            view.slab,
            view.slabBuf,
            view.payloadOffset,
            this.payloadLength,
            this.curveId & 3,
            this.blockMode & 3,
            this.flatBits & 0xFF,
            this.octreeMask64,
            this.palette,
            this.paletteRuntimeIds,
            this.containerOffsets,
            this.precomputedPaletteVoxelCounts,
            this.hotPromoteDirtyThreshold,
            this.stateById,
            this.idByState,
            this.worldId
        );
        final DirtyOverlay ov = this.dirtyOverlay;
        if (ov != null && ov.count > 0) {
            copy.dirtyOverlay = ov.copy();
        }
        copy.readIndex = this.readIndex;
        return copy;
    }

    @Override
    public void releaseSnapshotLease() {
        final Cleaner.Cleanable lease;
        final Cleaner.Cleanable auxCleanable;
        synchronized (this.gatherPinEvacLock) {
            if (!this.leaseReleased.compareAndSet(false, true)) {
                return;
            }
            lease = this.sliceView.slabLease;
        }
        synchronized (this.nativeAuxLock) {
            auxCleanable = this.nativeVoxelAuxCleanable;
            this.nativeVoxelAuxCleanable = null;
            this.nativeVoxelAux = null;
        }
        if (auxCleanable != null) {
            auxCleanable.clean();
        }
        if (lease != null) {
            lease.clean();
        }
    }

    public int queryVoxelOrdinal(final int yzx) {
        final int pos12 = yzx & 0xFFF;
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final int ord = readFlatOrdinal(pos12);
            return ord < this.paletteRuntimeIds.length ? ord : 0;
        }
        final int cId = this.curveId & 3;
        final int activeIdx;
        if (cId == CURVE_H3) {
            final int curvePos = YZX_TO_CURVE[CURVE_H3][pos12];
            final long mask = this.octreeMask64;
            if (mask == -1L) {
                activeIdx = curvePos;
            } else {
                final int oct = curvePos >>> 6;
                if (((mask >>> oct) & 1L) == 0L) {
                    return 0;
                }
                activeIdx = (Long.bitCount(mask & ((1L << oct) - 1L)) << 6) | (curvePos & 63);
            }
        } else {
            if (((this.octreeMask64 >>> YZX_TO_OCTANT6[pos12]) & 1L) == 0L) {
                return 0;
            }
            activeIdx = mapYzxToActiveCurveIdx(pos12);
            if (activeIdx < 0) {
                return 0;
            }
        }
        if (!SectionLifecycleSpi.strictActiveModeAEnabled()) {
            final int readThresh = this.hotPromoteReadThreshold;
            if (readThresh > 0 && !this.outerRingReadOnly && !this.hotReadPromoteReady) {
                final int hits = ++this.deltaRoaringReadHits;
                if (hits >= readThresh) {
                    this.hotReadPromoteReady = true;
                }
            }
        }
        LcaDeltaRoaringReadIndex idx = this.readIndex;
        if (idx != null) {
            final int fast = idx.queryOrdinalInMemory(activeIdx);
            if (fast >= 0) {
                return fast;
            }
            final SlabSliceView view = this.sliceView;
            return idx.queryOrdinal(
                view.slabBuf,
                view.payloadOffset,
                this.payloadLength,
                this.containerOffsets,
                activeIdx
            );
        }
        final SlabSliceView view = this.sliceView;
        idx = LcaDeltaRoaringReadIndex.build(
            view.slabBuf,
            view.payloadOffset,
            this.payloadLength,
            this.containerOffsets,
            this.activeWords
        );
        this.readIndex = idx;
        return idx.queryOrdinal(
            view.slabBuf,
            view.payloadOffset,
            this.payloadLength,
            this.containerOffsets,
            activeIdx
        );
    }

    public void countOrdinals(final int[] outCounts) {
        final int palLen = this.paletteRuntimeIds.length;
        Arrays.fill(outCounts, 0, palLen, 0);
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = readFlatOrdinal(i);
                outCounts[ord < palLen ? ord : 0]++;
            }
            return;
        }
        final SlabSliceView view = this.sliceView;
        final int limit = view.payloadOffset + this.payloadLength;
        int minoritySum = 0;
        for (int i = 0; i < this.containerOffsets.length; i++) {
            final int c = countContainer(
                view.slabBuf,
                view.littleEndianBuf,
                view.payloadOffset + (this.containerOffsets[i] & 0x7FFF),
                limit
            );
            outCounts[i + 1] = c;
            minoritySum += c;
        }
        outCounts[0] = Math.max(0, SECTION_VOXELS - minoritySum);
    }

    private byte[] copyPayloadToScratch(final WireScratch scratch) {
        final SlabSliceView view = this.sliceView;
        final byte[] raw = scratch.ensurePayloadCapacity(this.payloadLength);
        view.slabBuf.get(view.payloadOffset, raw, 0, this.payloadLength);
        return raw;
    }

    public void materializeOrdinals(final int[] outYzx4096) {
        materializeOrdinals(outYzx4096, WIRE_SCRATCH.get());
    }

    private void materializeOrdinals(final int[] outYzx4096, final WireScratch scratch) {
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final int palLen = this.paletteRuntimeIds.length;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = readFlatOrdinal(i);
                outYzx4096[i] = ord < palLen ? ord : 0;
            }
            return;
        }
        Arrays.fill(outYzx4096, 0, SECTION_VOXELS, 0);
        final int cId = this.curveId & 3;
        final int[] curveToYzx = CURVE_TO_YZX[cId];
        final int[] chunkBase = fillChunkBase(cId, this.octreeMask64, scratch.chunkBase);
        final int chunkShift = (cId == CURVE_H3) ? 6 : 10;
        final int chunkMask = (1 << chunkShift) - 1;
        final byte[] raw = copyPayloadToScratch(scratch);
        final int limit = this.payloadLength;
        for (int i = 0; i < this.containerOffsets.length; i++) {
            final int ord = i + 1;
            emitContainerToInts(
                raw,
                this.containerOffsets[i] & 0x7FFF,
                limit,
                curveToYzx,
                chunkBase,
                chunkShift,
                chunkMask,
                outYzx4096,
                ord
            );
        }
    }

    private int readFlatOrdinal(final int index) {
        final SlabSliceView view = this.sliceView;
        final ByteBuffer buf = view.slabBuf;
        final int bits = this.flatBits & 0xFF;
        final int base = view.payloadOffset;
        if (bits == 1) {
            return (buf.get(base + (index >>> 3)) >>> (index & 7)) & 1;
        }
        if (bits == 2) {
            return (buf.get(base + (index >>> 2)) >>> ((index & 3) << 1)) & 3;
        }
        if (bits == 4) {
            return (buf.get(base + (index >>> 1)) >>> ((index & 1) << 2)) & 0xF;
        }
        if (bits == 8) {
            return buf.get(base + index) & 0xFF;
        }
        final int bitPos = index * bits;
        final int byteIdx = bitPos >>> 3;
        final int bitOff = bitPos & 7;
        final int mask = (1 << bits) - 1;
        final int absOff = base + byteIdx;
        final int limit = base + this.payloadLength;
        int word = buf.get(absOff) & 0xFF;
        if (absOff + 1 < limit) {
            word |= (buf.get(absOff + 1) & 0xFF) << 8;
        }
        if (absOff + 2 < limit) {
            word |= (buf.get(absOff + 2) & 0xFF) << 16;
        }
        if (absOff + 3 < limit) {
            word |= (buf.get(absOff + 3) & 0xFF) << 24;
        }
        return (word >>> bitOff) & mask;
    }

    private int computeCleanWireSize(final int globalBits) {
        final int palLen = this.paletteRuntimeIds.length;
        if (palLen == 1) {
            return 1 + varIntSize(this.paletteRuntimeIds[0]);
        }
        if (palLen <= 256) {
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palLen - 1));
            final int entriesPerLong = 64 / bits;
            final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
            int size = 1 + varIntSize(palLen);
            for (int i = 0; i < palLen; i++) {
                size += varIntSize(this.paletteRuntimeIds[i]);
            }
            return size + (numLongs << 3);
        }
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        return 1 + (numLongs << 3);
    }

    private void writeCleanWire(final FriendlyByteBuf buffer, final int globalBits) {
        final int palLen = this.paletteRuntimeIds.length;
        if (palLen == 1) {
            buffer.writeByte(0);
            buffer.writeVarInt(this.paletteRuntimeIds[0]);
            return;
        }
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            writeCleanFlatBitpackWire(buffer, globalBits, palLen);
            return;
        }
        if (palLen <= 256) {
            final WireScratch scratch = WIRE_SCRATCH.get();
            scratch.invalidateDirtyCache();
            materializeOrdinals(scratch.ordinals, scratch);
            writeIntOrdinalsWire(buffer, palLen, scratch.ordinals);
            return;
        }
        final WireScratch scratch = WIRE_SCRATCH.get();
        scratch.invalidateDirtyCache();
        materializeOrdinals(scratch.ordinals, scratch);
        final int[] ordinals = scratch.ordinals;
        buffer.writeByte(globalBits);
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                final int ord = ordinals[idx];
                final int stateId = this.paletteRuntimeIds[ord < palLen ? ord : 0];
                word |= ((long) (stateId & STATE_ID_MASK)) << shift;
                shift += globalBits;
            }
            buffer.writeLong(word);
        }
    }

    private void writeCleanFlatBitpackWire(final FriendlyByteBuf buffer, final int globalBits, final int palLen) {
        if (palLen <= 256) {
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palLen - 1));
            buffer.writeByte(bits);
            buffer.writeVarInt(palLen);
            for (int i = 0; i < palLen; i++) {
                buffer.writeVarInt(this.paletteRuntimeIds[i]);
            }
            final int entriesPerLong = 64 / bits;
            final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
            int idx = 0;
            for (int w = 0; w < numLongs; w++) {
                long word = 0L;
                int shift = 0;
                for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                    final int ord = readFlatOrdinal(idx);
                    word |= ((long) (ord < palLen ? ord : 0)) << shift;
                    shift += bits;
                }
                buffer.writeLong(word);
            }
            return;
        }
        buffer.writeByte(globalBits);
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                final int ord = readFlatOrdinal(idx);
                final int stateId = this.paletteRuntimeIds[ord < palLen ? ord : 0];
                word |= ((long) (stateId & STATE_ID_MASK)) << shift;
                shift += globalBits;
            }
            buffer.writeLong(word);
        }
    }

    private void writeByteOrdinalsWire(final FriendlyByteBuf buffer, final int palLen, final byte[] ordinals) {
        final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palLen - 1));
        buffer.writeByte(bits);
        buffer.writeVarInt(palLen);
        for (int i = 0; i < palLen; i++) {
            buffer.writeVarInt(this.paletteRuntimeIds[i]);
        }
        final int entriesPerLong = 64 / bits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                word |= ((long) (ordinals[idx] & 0xFF)) << shift;
                shift += bits;
            }
            buffer.writeLong(word);
        }
    }

    private void writeIntOrdinalsWire(final FriendlyByteBuf buffer, final int palLen, final int[] ordinals) {
        final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palLen - 1));
        buffer.writeByte(bits);
        buffer.writeVarInt(palLen);
        for (int i = 0; i < palLen; i++) {
            buffer.writeVarInt(this.paletteRuntimeIds[i]);
        }
        final int entriesPerLong = 64 / bits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                word |= ((long) ordinals[idx]) << shift;
                shift += bits;
            }
            buffer.writeLong(word);
        }
    }

    private int[] materializeRuntimeVoxels(final @Nullable DirtyOverlay overlay) {
        final int[] ordinals = new int[SECTION_VOXELS];
        materializeOrdinals(ordinals);
        final int palLen = this.paletteRuntimeIds.length;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int ord = ordinals[i];
            ordinals[i] = this.paletteRuntimeIds[ord < palLen ? ord : 0];
        }
        if (overlay != null) {
            final int[] slots = overlay.slots;
            final int limit = overlay.linear ? Math.min(overlay.count, slots.length) : slots.length;
            for (int i = 0; i < limit; i++) {
                final int entry = (int) INT_ARRAY_VH.getAcquire(slots, i);
                if (entry != 0) {
                    final int pos12 = (entry >>> 19) - 1;
                    if (pos12 >= 0 && pos12 < SECTION_VOXELS) {
                        ordinals[pos12] = entry & STATE_ID_MASK;
                    }
                }
            }
        }
        return ordinals;
    }

    private static int[] collectDistinctIds(final int[] voxels) {
        int[] distinct = new int[16];
        int len = 0;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int id = voxels[i];
            boolean found = false;
            for (int j = 0; j < len; j++) {
                if (distinct[j] == id) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                if (len == distinct.length) {
                    distinct = Arrays.copyOf(distinct, distinct.length << 1);
                }
                distinct[len++] = id;
            }
        }
        return Arrays.copyOf(distinct, len);
    }

    private int mapYzxToActiveCurveIdx(final int yzx) {
        final int cId = this.curveId & 3;
        final int curvePos = YZX_TO_CURVE[cId][yzx];
        if (this.octreeMask64 == -1L || this.octreeMask64 == 0L || cId == CURVE_XZY) {
            return curvePos;
        }
        if (cId == CURVE_H3) {
            final int oct = curvePos >>> 6;
            if (((this.octreeMask64 >>> oct) & 1L) == 0L) {
                return -1;
            }
            final long lowerMask = (1L << oct) - 1L;
            return (Long.bitCount(this.octreeMask64 & lowerMask) << 6) | (curvePos & 63);
        }
        final int slabMask = this.activeSlabMask4 & 0x0F;
        if (slabMask == 0x0F) {
            return curvePos;
        }
        final int octY = curvePos >>> 10;
        if ((slabMask & (1 << octY)) == 0) {
            return -1;
        }
        final int slabRank = Integer.bitCount(slabMask & ((1 << octY) - 1));
        return (slabRank << 10) | (curvePos & 1023);
    }

    private static int computeActiveVoxels(final int curveId, final long octreeMask64) {
        if (octreeMask64 == -1L || octreeMask64 == 0L) {
            return SECTION_VOXELS;
        }
        if (curveId == CURVE_H3) {
            return Long.bitCount(octreeMask64) << 6;
        }
        if (curveId == CURVE_YZX || curveId == CURVE_Y_H2) {
            int sCount = 0;
            for (int octY = 0; octY < 4; octY++) {
                if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                    sCount++;
                }
            }
            return sCount < 4 ? (sCount << 10) : SECTION_VOXELS;
        }
        return SECTION_VOXELS;
    }

    private static int @Nullable [] fillChunkBase(final int curveId, final long octreeMask64, final int[] scratchBase) {
        if (octreeMask64 == -1L || octreeMask64 == 0L) {
            return null;
        }
        if (curveId == CURVE_H3) {
            long m = octreeMask64;
            int idx = 0;
            while (m != 0L) {
                scratchBase[idx++] = Long.numberOfTrailingZeros(m) << 6;
                m &= (m - 1L);
            }
            return scratchBase;
        }
        if (curveId == CURVE_YZX || curveId == CURVE_Y_H2) {
            int sCount = 0;
            for (int octY = 0; octY < 4; octY++) {
                if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                    scratchBase[sCount++] = octY << 10;
                }
            }
            if (sCount < 4) {
                return scratchBase;
            }
        }
        return null;
    }

    private static int @Nullable [] buildChunkBase(final int curveId, final long octreeMask64) {
        if (octreeMask64 == -1L || octreeMask64 == 0L) {
            return null;
        }
        if (curveId == CURVE_H3) {
            final int k = Long.bitCount(octreeMask64);
            final int[] base = new int[k];
            long m = octreeMask64;
            int idx = 0;
            while (m != 0L) {
                base[idx++] = Long.numberOfTrailingZeros(m) << 6;
                m &= (m - 1L);
            }
            return base;
        }
        if (curveId == CURVE_YZX || curveId == CURVE_Y_H2) {
            int sCount = 0;
            for (int octY = 0; octY < 4; octY++) {
                if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                    sCount++;
                }
            }
            if (sCount < 4) {
                final int[] base = new int[sCount];
                int idx = 0;
                for (int octY = 0; octY < 4; octY++) {
                    if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                        base[idx++] = octY << 10;
                    }
                }
                return base;
            }
        }
        return null;
    }

    private static long readLongBE(final ByteBuffer buf, final boolean littleEndian, final int pos) {
        final long raw = buf.getLong(pos);
        return littleEndian ? Long.reverseBytes(raw) : raw;
    }

    private static long readLongBE(final byte[] raw, final int pos) {
        return ((long) (raw[pos] & 0xFF) << 56)
            | ((long) (raw[pos + 1] & 0xFF) << 48)
            | ((long) (raw[pos + 2] & 0xFF) << 40)
            | ((long) (raw[pos + 3] & 0xFF) << 32)
            | ((long) (raw[pos + 4] & 0xFF) << 24)
            | ((long) (raw[pos + 5] & 0xFF) << 16)
            | ((long) (raw[pos + 6] & 0xFF) << 8)
            | ((long) (raw[pos + 7] & 0xFF));
    }

    private static int skipMinorityContainer(final ByteBuffer buf, int pos, final int limit, final int activeVoxels) {
        if (pos + 2 > limit) {
            return -1;
        }
        final int word16 = ((buf.get(pos) & 0xFF) << 8) | (buf.get(pos + 1) & 0xFF);
        pos += 2;
        final int tag = (word16 >>> 14) & 3;
        final int countOrIdx = word16 & 0x3FFF;
        if (tag == TAG_SINGLETON) {
            final int subTag = (countOrIdx >>> 12) & 3;
            if (subTag == 0) {
                return (countOrIdx & 0x0FFF) < activeVoxels ? pos : -1;
            }
            if (subTag == 1) {
                return pos + 1 <= limit ? pos + 1 : -1;
            }
            if (subTag == 2) {
                return pos + 2 <= limit ? pos + 2 : -1;
            }
            if (pos + 2 > limit) {
                return -1;
            }
            pos++;
            final int b0 = buf.get(pos++) & 0xFF;
            if (b0 >= 240) {
                if (pos >= limit) {
                    return -1;
                }
                pos++;
            }
            return pos;
        }
        if (tag == TAG_BITMAP) {
            if (countOrIdx == 512 || (countOrIdx & 0x1000) != 0) {
                final int byteLen = (countOrIdx == 512) ? 512 : (countOrIdx & 0x0FFF);
                if ((byteLen & 7) != 0 || (byteLen << 3) > activeVoxels || pos + byteLen > limit) {
                    return -1;
                }
                return pos + byteLen;
            }
            final int nonZeroWords = countOrIdx;
            final int payBytes = 8 + (nonZeroWords << 3);
            if (nonZeroWords < 1 || nonZeroWords > 64 || pos + payBytes > limit) {
                return -1;
            }
            return pos + payBytes;
        }
        if (tag == TAG_DELTA_ARRAY) {
            for (int r = 0; r < countOrIdx; r++) {
                if (pos >= limit) {
                    return -1;
                }
                if ((buf.get(pos++) & 0xFF) >= 240) {
                    if (pos >= limit) {
                        return -1;
                    }
                    pos++;
                }
            }
            return pos;
        }
        final int subMode = (countOrIdx >>> 12) & 3;
        final int runCount = countOrIdx & 0x0FFF;
        final int lBits = 4 - subMode;
        final int gMax = (1 << (4 + subMode)) - 1;
        final int lMax = (1 << lBits) - 1;
        for (int r = 0; r < runCount; r++) {
            if (pos >= limit) {
                return -1;
            }
            final int tok = buf.get(pos++) & 0xFF;
            final int adjGap = (tok >>> lBits) & gMax;
            final int lenM1 = tok & lMax;
            if (adjGap == gMax) {
                if (pos >= limit) {
                    return -1;
                }
                if ((buf.get(pos++) & 0xFF) >= 240) {
                    if (pos >= limit) {
                        return -1;
                    }
                    pos++;
                }
            }
            if (lenM1 == lMax) {
                if (pos >= limit) {
                    return -1;
                }
                if (buf.get(pos) >= 0) {
                    pos++;
                } else {
                    final int nextPos = skipVarInt(buf, pos, limit);
                    if (nextPos < 0) {
                        return -1;
                    }
                    pos = nextPos;
                }
            }
        }
        return pos;
    }

    private static int countContainer(final ByteBuffer buf, final boolean littleEndian, int pos, final int limit) {
        final int word16 = ((buf.get(pos) & 0xFF) << 8) | (buf.get(pos + 1) & 0xFF);
        pos += 2;
        final int tag = (word16 >>> 14) & 3;
        final int countOrIdx = word16 & 0x3FFF;
        if (tag == TAG_SINGLETON) {
            final int subTag = (countOrIdx >>> 12) & 3;
            if (subTag == 0) {
                return 1;
            }
            if (subTag == 1) {
                return (buf.get(pos) & 0xFF) + 2;
            }
            if (subTag == 2) {
                return (((buf.get(pos) & 0xFF) << 8) | (buf.get(pos + 1) & 0xFF)) + 2;
            }
            final int lens = buf.get(pos) & 0xFF;
            return (lens >>> 4) + 1 + (lens & 0x0F) + 1;
        }
        if (tag == TAG_BITMAP) {
            final int wordCount;
            if (countOrIdx == 512 || (countOrIdx & 0x1000) != 0) {
                final int byteLen = (countOrIdx == 512) ? 512 : (countOrIdx & 0x0FFF);
                wordCount = byteLen >>> 3;
            } else {
                wordCount = countOrIdx;
                pos += 8;
            }
            int sum = 0;
            for (int w = 0; w < wordCount; w++) {
                sum += Long.bitCount(readLongBE(buf, littleEndian, pos));
                pos += 8;
            }
            return sum;
        }
        if (tag == TAG_DELTA_ARRAY) {
            return countOrIdx;
        }
        final int subMode = (countOrIdx >>> 12) & 3;
        final int runCount = countOrIdx & 0x0FFF;
        final int lBits = 4 - subMode;
        final int gMax = (1 << (4 + subMode)) - 1;
        final int lMax = (1 << lBits) - 1;
        int sum = 0;
        for (int r = 0; r < runCount; r++) {
            final int tok = buf.get(pos++) & 0xFF;
            final int adjGap = (tok >>> lBits) & gMax;
            int lenM1 = tok & lMax;
            if (adjGap == gMax && (buf.get(pos++) & 0xFF) >= 240) {
                pos++;
            }
            if (lenM1 == lMax) {
                if (pos < limit && buf.get(pos) >= 0) {
                    lenM1 += buf.get(pos++);
                } else {
                    final int extra = readVarIntUnchecked(buf, pos, limit);
                    pos += varIntSize(extra);
                    lenM1 += extra;
                }
            }
            sum += lenM1 + 1;
        }
        return sum;
    }

    private static void emitContainerCoordinates(
        final ByteBuffer buf,
        final boolean littleEndian,
        int pos,
        final int limit,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final IntConsumer yzxConsumer
    ) {
        final int word16 = ((buf.get(pos) & 0xFF) << 8) | (buf.get(pos + 1) & 0xFF);
        pos += 2;
        final int tag = (word16 >>> 14) & 3;
        final int countOrIdx = word16 & 0x3FFF;
        if (tag == TAG_SINGLETON) {
            final int subTag = (countOrIdx >>> 12) & 3;
            final int idx12 = countOrIdx & 0x0FFF;
            if (subTag == 0) {
                final int h = chunkBase != null ? (chunkBase[idx12 >>> chunkShift] | (idx12 & chunkMask)) : idx12;
                yzxConsumer.accept(curveToYzx[h]);
            } else if (subTag == 1 || subTag == 2) {
                final int runLen = (subTag == 1)
                    ? ((buf.get(pos) & 0xFF) + 2)
                    : ((((buf.get(pos) & 0xFF) << 8) | (buf.get(pos + 1) & 0xFF)) + 2);
                emitRun(idx12, idx12 + runLen, curveToYzx, chunkBase, chunkShift, chunkMask, yzxConsumer);
            } else {
                final int lens = buf.get(pos++) & 0xFF;
                final int runLen0 = (lens >>> 4) + 1;
                final int runLen1 = (lens & 0x0F) + 1;
                int adjGap = buf.get(pos++) & 0xFF;
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | (buf.get(pos) & 0xFF);
                }
                final int end0 = idx12 + runLen0;
                emitRun(idx12, end0, curveToYzx, chunkBase, chunkShift, chunkMask, yzxConsumer);
                final int start1 = end0 + 1 + adjGap;
                emitRun(start1, start1 + runLen1, curveToYzx, chunkBase, chunkShift, chunkMask, yzxConsumer);
            }
            return;
        }
        if (tag == TAG_BITMAP) {
            if (countOrIdx == 512 || (countOrIdx & 0x1000) != 0) {
                final int byteLen = (countOrIdx == 512) ? 512 : (countOrIdx & 0x0FFF);
                final int wordCount = byteLen >>> 3;
                for (int w = 0; w < wordCount; w++) {
                    long bits64 = readLongBE(buf, littleEndian, pos);
                    pos += 8;
                    if (bits64 == 0L) {
                        continue;
                    }
                    final int baseC = w << 6;
                    final int baseH = chunkBase != null ? (chunkBase[baseC >>> chunkShift] | (baseC & chunkMask)) : baseC;
                    while (bits64 != 0L) {
                        final int bit = Long.numberOfTrailingZeros(bits64);
                        bits64 &= (bits64 - 1L);
                        yzxConsumer.accept(curveToYzx[baseH + bit]);
                    }
                }
            } else {
                long wordMask64 = readLongBE(buf, littleEndian, pos);
                pos += 8;
                while (wordMask64 != 0L) {
                    final int w = Long.numberOfTrailingZeros(wordMask64);
                    wordMask64 &= (wordMask64 - 1L);
                    long bits64 = readLongBE(buf, littleEndian, pos);
                    pos += 8;
                    final int baseC = w << 6;
                    final int baseH = chunkBase != null ? (chunkBase[baseC >>> chunkShift] | (baseC & chunkMask)) : baseC;
                    while (bits64 != 0L) {
                        final int bit = Long.numberOfTrailingZeros(bits64);
                        bits64 &= (bits64 - 1L);
                        yzxConsumer.accept(curveToYzx[baseH + bit]);
                    }
                }
            }
            return;
        }
        if (tag == TAG_DELTA_ARRAY) {
            int cursor = 0;
            for (int r = 0; r < countOrIdx; r++) {
                int adjGap = buf.get(pos++) & 0xFF;
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | (buf.get(pos++) & 0xFF);
                }
                cursor += (r == 0) ? adjGap : (adjGap + 1);
                final int c = cursor++;
                final int h = chunkBase != null ? (chunkBase[c >>> chunkShift] | (c & chunkMask)) : c;
                yzxConsumer.accept(curveToYzx[h]);
            }
            return;
        }
        final int subMode = (countOrIdx >>> 12) & 3;
        final int runCount = countOrIdx & 0x0FFF;
        final int lBits = 4 - subMode;
        final int gMax = (1 << (4 + subMode)) - 1;
        final int lMax = (1 << lBits) - 1;
        int cursor = 0;
        for (int r = 0; r < runCount; r++) {
            final int tok = buf.get(pos++) & 0xFF;
            int adjGap = (tok >>> lBits) & gMax;
            int lenM1 = tok & lMax;
            if (adjGap == gMax) {
                final int b0 = buf.get(pos++) & 0xFF;
                if (b0 < 240) {
                    adjGap += b0;
                } else {
                    adjGap += ((b0 & 0x0F) << 8) | (buf.get(pos++) & 0xFF);
                }
            }
            if (lenM1 == lMax) {
                if (pos < limit && buf.get(pos) >= 0) {
                    lenM1 += buf.get(pos++);
                } else {
                    final int extra = readVarIntUnchecked(buf, pos, limit);
                    pos += varIntSize(extra);
                    lenM1 += extra;
                }
            }
            cursor += (r == 0) ? adjGap : (adjGap + 1);
            final int runEnd = cursor + lenM1 + 1;
            emitRun(cursor, runEnd, curveToYzx, chunkBase, chunkShift, chunkMask, yzxConsumer);
            cursor = runEnd;
        }
    }

    private static void emitRun(
        final int start,
        final int end,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final IntConsumer yzxConsumer
    ) {
        if (chunkBase == null) {
            for (int c = start; c < end; c++) {
                yzxConsumer.accept(curveToYzx[c]);
            }
            return;
        }
        int c = start;
        while (c < end) {
            final int blockBase = chunkBase[c >>> chunkShift];
            final int inBlock = c & chunkMask;
            final int blockEnd = Math.min(end, (c & ~chunkMask) + chunkMask + 1);
            final int count = blockEnd - c;
            final int h = blockBase | inBlock;
            for (int k = 0; k < count; k++) {
                yzxConsumer.accept(curveToYzx[h + k]);
            }
            c = blockEnd;
        }
    }

    private static void emitContainerToInts(
        final byte[] buf,
        int pos,
        final int limit,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final int[] outYzx,
        final int ord
    ) {
        final int word16 = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
        pos += 2;
        final int tag = (word16 >>> 14) & 3;
        final int countOrIdx = word16 & 0x3FFF;
        if (tag == TAG_SINGLETON) {
            final int subTag = (countOrIdx >>> 12) & 3;
            final int idx12 = countOrIdx & 0x0FFF;
            if (subTag == 0) {
                final int h = chunkBase != null ? (chunkBase[idx12 >>> chunkShift] | (idx12 & chunkMask)) : idx12;
                outYzx[curveToYzx[h]] = ord;
            } else if (subTag == 1 || subTag == 2) {
                final int runLen = (subTag == 1)
                    ? ((buf[pos] & 0xFF) + 2)
                    : ((((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF)) + 2);
                emitRunToInts(idx12, idx12 + runLen, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
            } else {
                final int lens = buf[pos++] & 0xFF;
                final int runLen0 = (lens >>> 4) + 1;
                final int runLen1 = (lens & 0x0F) + 1;
                int adjGap = buf[pos++] & 0xFF;
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | (buf[pos] & 0xFF);
                }
                final int end0 = idx12 + runLen0;
                emitRunToInts(idx12, end0, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
                final int start1 = end0 + 1 + adjGap;
                emitRunToInts(start1, start1 + runLen1, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
            }
            return;
        }
        if (tag == TAG_BITMAP) {
            if (countOrIdx == 512 || (countOrIdx & 0x1000) != 0) {
                final int byteLen = (countOrIdx == 512) ? 512 : (countOrIdx & 0x0FFF);
                final int wordCount = byteLen >>> 3;
                for (int w = 0; w < wordCount; w++) {
                    long bits64 = readLongBE(buf, pos);
                    pos += 8;
                    if (bits64 == 0L) {
                        continue;
                    }
                    final int baseC = w << 6;
                    final int baseH = chunkBase != null ? (chunkBase[baseC >>> chunkShift] | (baseC & chunkMask)) : baseC;
                    while (bits64 != 0L) {
                        final int bit = Long.numberOfTrailingZeros(bits64);
                        bits64 &= (bits64 - 1L);
                        outYzx[curveToYzx[baseH + bit]] = ord;
                    }
                }
            } else {
                long wordMask64 = readLongBE(buf, pos);
                pos += 8;
                while (wordMask64 != 0L) {
                    final int w = Long.numberOfTrailingZeros(wordMask64);
                    wordMask64 &= (wordMask64 - 1L);
                    long bits64 = readLongBE(buf, pos);
                    pos += 8;
                    final int baseC = w << 6;
                    final int baseH = chunkBase != null ? (chunkBase[baseC >>> chunkShift] | (baseC & chunkMask)) : baseC;
                    while (bits64 != 0L) {
                        final int bit = Long.numberOfTrailingZeros(bits64);
                        bits64 &= (bits64 - 1L);
                        outYzx[curveToYzx[baseH + bit]] = ord;
                    }
                }
            }
            return;
        }
        if (tag == TAG_DELTA_ARRAY) {
            int cursor = 0;
            for (int r = 0; r < countOrIdx; r++) {
                int adjGap = buf[pos++] & 0xFF;
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | (buf[pos++] & 0xFF);
                }
                cursor += (r == 0) ? adjGap : (adjGap + 1);
                final int c = cursor++;
                final int h = chunkBase != null ? (chunkBase[c >>> chunkShift] | (c & chunkMask)) : c;
                outYzx[curveToYzx[h]] = ord;
            }
            return;
        }
        final int subMode = (countOrIdx >>> 12) & 3;
        final int runCount = countOrIdx & 0x0FFF;
        final int lBits = 4 - subMode;
        final int gMax = (1 << (4 + subMode)) - 1;
        final int lMax = (1 << lBits) - 1;
        int cursor = 0;
        for (int r = 0; r < runCount; r++) {
            final int tok = buf[pos++] & 0xFF;
            int adjGap = (tok >>> lBits) & gMax;
            int lenM1 = tok & lMax;
            if (adjGap == gMax) {
                final int b0 = buf[pos++] & 0xFF;
                if (b0 < 240) {
                    adjGap += b0;
                } else {
                    adjGap += ((b0 & 0x0F) << 8) | (buf[pos++] & 0xFF);
                }
            }
            if (lenM1 == lMax) {
                if (pos < limit && buf[pos] >= 0) {
                    lenM1 += buf[pos++];
                } else {
                    final int extra = readVarIntUnchecked(buf, pos, limit);
                    pos += varIntSize(extra);
                    lenM1 += extra;
                }
            }
            cursor += (r == 0) ? adjGap : (adjGap + 1);
            final int runEnd = cursor + lenM1 + 1;
            emitRunToInts(cursor, runEnd, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
            cursor = runEnd;
        }
    }

    private static void emitRunToInts(
        final int start,
        final int end,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final int[] outYzx,
        final int ord
    ) {
        if (chunkBase == null) {
            if (curveToYzx == CURVE_TO_YZX[CURVE_YZX]) {
                Arrays.fill(outYzx, start, end, ord);
                return;
            }
            for (int c = start; c < end; c++) {
                outYzx[curveToYzx[c]] = ord;
            }
            return;
        }
        int c = start;
        while (c < end) {
            final int blockBase = chunkBase[c >>> chunkShift];
            final int inBlock = c & chunkMask;
            final int blockEnd = Math.min(end, (c & ~chunkMask) + chunkMask + 1);
            final int count = blockEnd - c;
            final int h = blockBase | inBlock;
            for (int k = 0; k < count; k++) {
                outYzx[curveToYzx[h + k]] = ord;
            }
            c = blockEnd;
        }
    }

    private static int skipVarInt(final ByteBuffer buf, int pos, final int limit) {
        for (int shift = 0; shift < 35; shift += 7) {
            if (pos >= limit) {
                return -1;
            }
            final int b = buf.get(pos++) & 0xFF;
            if ((b & 0x80) == 0) {
                return pos;
            }
        }
        return -1;
    }

    private static int readVarIntUnchecked(final ByteBuffer buf, int pos, final int limit) {
        int val = 0;
        int shift = 0;
        while (pos < limit) {
            final int b = buf.get(pos++) & 0xFF;
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return val;
            }
            shift += 7;
        }
        return val;
    }

    private static int readVarIntUnchecked(final byte[] buf, int pos, final int limit) {
        int val = 0;
        int shift = 0;
        while (pos < limit) {
            final int b = buf[pos++] & 0xFF;
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return val;
            }
            shift += 7;
        }
        return val;
    }

    private static int writeVarInt(final byte[] out, int pos, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out[pos++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out[pos++] = (byte) v;
        return pos;
    }

    private static int varIntSize(int value) {
        int size = 1;
        while ((value & ~0x7F) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    private void putDirtyLocked(final int pos12, final int stateId) {
        final int key = pos12 + 1;
        final int encoded = (key << 19) | (stateId & STATE_ID_MASK);
        final long oBit = 1L << YZX_TO_OCTANT6[pos12];
        final DirtyOverlay ov = this.dirtyOverlay;

        if (ov == null) {
            final int[] slots = new int[DirtyOverlay.LINEAR_CAP];
            slots[0] = encoded;
            this.dirtyOverlay = new DirtyOverlay(slots, true, 1, 1, oBit);
            return;
        }

        final int[] slots = ov.slots;
        if (ov.linear) {
            final int n = ov.count;
            for (int i = 0; i < n; i++) {
                if ((slots[i] >>> 19) == key) {
                    INT_ARRAY_VH.setRelease(slots, i, encoded);
                    ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer under synchronized(this); avoids CAS overhead
                    return;
                }
            }
            if (n < DirtyOverlay.LINEAR_CAP) {
                INT_ARRAY_VH.setRelease(slots, n, encoded);
                ov.count = n + 1;
                if ((ov.octantMask & oBit) == 0L) {
                    ov.octantMask |= oBit; // NOSONAR java:S3078 single-writer under synchronized(this)
                }
                ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer under synchronized(this)
                return;
            }
            // Spill int[8] linear buffer to 32-slot open-addressing hash and publish atomically.
            final int[] next = new int[DirtyOverlay.INITIAL_HASH_CAP];
            final int nextMask = DirtyOverlay.INITIAL_HASH_CAP - 1;
            for (int i = 0; i < n; i++) {
                insertHashEntry(next, nextMask, slots[i]);
            }
            insertHashEntry(next, nextMask, encoded);
            this.dirtyOverlay = new DirtyOverlay(next, false, n + 1, ov.version + 1, ov.octantMask | oBit);
            return;
        }

        final int mask = slots.length - 1;
        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
        while (true) {
            final int entry = slots[slot];
            if (entry == 0) {
                break;
            }
            if ((entry >>> 19) == key) {
                INT_ARRAY_VH.setRelease(slots, slot, encoded);
                ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer under synchronized(this)
                return;
            }
            slot = (slot + 1) & mask;
        }

        final int curCount = ov.count;
        if ((curCount + 1) * 4 < slots.length * 3) {
            INT_ARRAY_VH.setRelease(slots, slot, encoded);
            ov.count = curCount + 1;
            if ((ov.octantMask & oBit) == 0L) {
                ov.octantMask |= oBit; // NOSONAR java:S3078 single-writer under synchronized(this)
            }
            ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer under synchronized(this)
            return;
        }

        // Rehash to 2x capacity in a new DirtyOverlay and publish atomically.
        final int newCap = slots.length << 1;
        final int[] next = new int[newCap];
        final int nextMask = newCap - 1;
        for (final int entry : slots) {
            if (entry != 0) {
                insertHashEntry(next, nextMask, entry);
            }
        }
        insertHashEntry(next, nextMask, encoded);
        this.dirtyOverlay = new DirtyOverlay(next, false, curCount + 1, ov.version + 1, ov.octantMask | oBit);
    }

    private static void insertHashEntry(final int[] table, final int mask, final int entry) {
        final int pos12 = (entry >>> 19) - 1;
        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
        while (table[slot] != 0) {
            slot = (slot + 1) & mask;
        }
        table[slot] = entry;
    }

    private static int resolveGlobalPaletteBits(final IdMap<BlockState> globalMap) {
        if (globalMap != null) {
            final int size = Math.max(2, globalMap.size());
            return 32 - Integer.numberOfLeadingZeros(size - 1);
        }
        int bits = cachedGlobalBits;
        if (bits <= 0) {
            final int regSize = Math.max(2, Block.BLOCK_STATE_REGISTRY.size());
            bits = 32 - Integer.numberOfLeadingZeros(regSize - 1);
            cachedGlobalBits = bits;
        }
        return bits;
    }

    private static int xyToHilbert2D16(int x, int z) {
        int d = 0;
        for (int s = 8; s > 0; s >>= 1) {
            final int rx = (x & s) != 0 ? 1 : 0;
            final int rz = (z & s) != 0 ? 1 : 0;
            d += s * s * ((3 * rx) ^ rz);
            if (rz == 0) {
                if (rx == 1) {
                    x = s - 1 - x;
                    z = s - 1 - z;
                }
                final int t = x;
                x = z;
                z = t;
            }
        }
        return d;
    }

    private static int xyzToOctreeHilbert12(final int x, final int y, final int z) {
        final int octX = (x >>> 2) & 3;
        final int octY = (y >>> 2) & 3;
        final int octZ = (z >>> 2) & 3;
        final int octant6 = (octY << 4) | xyToHilbert2D4(octX, octZ);
        final int lx = x & 3;
        final int ly = y & 3;
        final int lz = z & 3;
        final int local6 = (ly << 4) | xyToHilbert2D4(lx, lz);
        return (octant6 << 6) | local6;
    }

    private static int xyToHilbert2D4(int x, int z) {
        int d = 0;
        for (int s = 2; s > 0; s >>= 1) {
            final int rx = (x & s) != 0 ? 1 : 0;
            final int rz = (z & s) != 0 ? 1 : 0;
            d += s * s * ((3 * rx) ^ rz);
            if (rz == 0) {
                if (rx == 1) {
                    x = s - 1 - x;
                    z = s - 1 - z;
                }
                final int t = x;
                x = z;
                z = t;
            }
        }
        return d;
    }

    public static void clearThreadLocalScratch() {
        WIRE_SCRATCH.remove();
    }
}
