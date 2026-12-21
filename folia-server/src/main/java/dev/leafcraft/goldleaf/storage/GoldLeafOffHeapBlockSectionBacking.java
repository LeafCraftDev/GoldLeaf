package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import dev.leafcraft.goldleaf.compute.SectionVoxelTileArena;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import io.github.dailystruggle.anvil.LcaDeltaRoaringReadIndex;
import io.github.dailystruggle.anvil.LcaBlockSection;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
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
 * Zero-copy off-heap {@link ColdSectionBackingSpi} backed directly by an `.lca` Delta-Roaring
 * slice inside an OpenCL DMA-pinned {@link GoldLeafActivePinnedArena.ActiveSlab}
 * ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-017}, {@code S-002}).
 *
 * <p>Eliminates all intermediate {@code byte[]} allocations and {@code DirectByteBuffer.get(...)}
 * copies during GPU worldgen data activation. All reads, counts, ticking-coordinate scans, vanilla
 * wire encoding, and {@code LCA_NET_V1} wire exports operate directly over absolute offsets in the
 * pinned {@link ByteBuffer} plus a lazily allocated 4-byte sparse dirty overlay.</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-017, goldleaf-ADR-030, goldleaf-ADR-031, goldleaf-ADR-040, goldleaf-ADR-045, anvil-api-ADR-007
 * @trace S-002, S-004, S-005, F-001
 */
public final class GoldLeafOffHeapBlockSectionBacking implements ColdSectionBackingSpi<BlockState> {

    public static final int SECTION_VOXELS = LcaBlockSection.SECTION_VOXELS;
    private static final int LCAS_WIRE_STATE_ID_MASK = 0x7FFFF;

    /* Unified 8-byte OffHeapDirtyOverlay bit layout (goldleaf-ADR-045 §3.1, matching GL_DIRTY64_*). */
    static final int DIRTY64_POS_SHIFT = 48;
    static final int DIRTY64_FLAGS_SHIFT = 44;
    static final int DIRTY64_LIGHT_SHIFT = 36;
    static final long DIRTY64_COND_OPAQUE_BIT = 1L << 35;
    static final long DIRTY64_STATE_MASK = 0xFFFF_FFFFL;

    private static final ValueLayout.OfLong LONG_LE_ALIGNED = ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle SEG_LONG_LE_VH = LONG_LE_ALIGNED.varHandle();
    private static final VarHandle RELEASER_SLICE_VH;
    private static final VarHandle RELEASER_DIRTY_VH;
    private static final VarHandle RELEASER_AUX_VH;
    private static final VarHandle OVERLAY_COUNT_VH;
    private static final VarHandle OVERLAY_FROZEN_EPOCH_VH;
    private static final VarHandle OVERLAY_BLOOM0_VH;
    private static final VarHandle OVERLAY_BLOOM1_VH;
    private static final VarHandle OVERLAY_BLOOM2_VH;
    private static final VarHandle OVERLAY_BLOOM3_VH;

    static {
        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();
            RELEASER_SLICE_VH = lookup.findVarHandle(OffHeapReleaserState.class, "activeSliceView", SlabSliceView.class);
            RELEASER_DIRTY_VH = lookup.findVarHandle(OffHeapReleaserState.class, "dirtyOverlay", OffHeapDirtyOverlay.class);
            RELEASER_AUX_VH = lookup.findVarHandle(OffHeapReleaserState.class, "nativeVoxelAux", NativeVoxelAuxHolder.class);
            OVERLAY_COUNT_VH = lookup.findVarHandle(OffHeapDirtyOverlay.class, "count", int.class);
            OVERLAY_FROZEN_EPOCH_VH = lookup.findVarHandle(OffHeapDirtyOverlay.class, "frozenEpoch", long.class);
            OVERLAY_BLOOM0_VH = lookup.findVarHandle(OffHeapDirtyOverlay.class, "bloom0", long.class);
            OVERLAY_BLOOM1_VH = lookup.findVarHandle(OffHeapDirtyOverlay.class, "bloom1", long.class);
            OVERLAY_BLOOM2_VH = lookup.findVarHandle(OffHeapDirtyOverlay.class, "bloom2", long.class);
            OVERLAY_BLOOM3_VH = lookup.findVarHandle(OffHeapDirtyOverlay.class, "bloom3", long.class);
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Bounded power-of-two {@link NativeOffHeapAllocator.SegmentPool} backing 8-byte pooled
     * {@link OffHeapDirtyOverlay} tables ({@code 64 B} linear = 8 slots up to {@code 32 KiB} hash = 4,096 slots).
     */
    private static final NativeOffHeapAllocator.SegmentPool DIRTY_OVERLAY_POOL =
        new NativeOffHeapAllocator.SegmentPool(64L, 32_768L, 1024, 32L * 1024L * 1024L, 64L);

    static {
        NativeOffHeapAllocator.registerReclaimHook(DIRTY_OVERLAY_POOL::trimIdleBytes);
    }

    static final int CURVE_YZX = 0;
    static final int CURVE_H3 = 1;
    static final int CURVE_Y_H2 = 2;
    static final int CURVE_XZY = 3;

    public static final int BLOCK_MODE_DELTA_ROARING = 1;
    public static final int BLOCK_MODE_FLAT_BITPACK = 2;
    public static final int BLOCK_MODE_DELTA_ROARING_FULL_MASK = 3;
    private static final short[] EMPTY_SHORTS = new short[0];
    private static final ThreadLocal<BackingScratch> THREAD_BACKING_SCRATCH =
        ThreadLocal.withInitial(BackingScratch::new);

    private static final class BackingScratch {
        boolean inUse;
        final int[] voxels = new int[SECTION_VOXELS];
        final int[] ordinals = new int[SECTION_VOXELS];
        final long[] octreeOut = new long[1];
        int[] palIds = new int[64];
        int[] hashKeys = new int[128];
        int[] hashVals = new int[128];
        int[] hashGen = new int[128];
        int hashEpoch;

        int nextHashEpoch() {
            int next = this.hashEpoch + 1;
            if (next == 0) {
                Arrays.fill(this.hashGen, 0);
                next = 1;
            }
            this.hashEpoch = next;
            return next;
        }

        void ensurePalCapacity(final int minCap) {
            if (this.palIds.length >= minCap) {
                return;
            }
            int nextCap = this.palIds.length;
            while (nextCap < minCap) {
                nextCap <<= 1;
            }
            this.palIds = Arrays.copyOf(this.palIds, nextCap);
        }

        int growHash(final int palLen) {
            final int newCap = this.hashKeys.length << 1;
            final int newMask = newCap - 1;
            final int[] nk = new int[newCap];
            final int[] nv = new int[newCap];
            final int[] ng = new int[newCap];
            for (int j = 0; j < palLen; j++) {
                final int id = this.palIds[j];
                int ns = (id * 0x9E3779B9) & newMask;
                while (ng[ns] == 1) {
                    ns = (ns + 1) & newMask;
                }
                ng[ns] = 1;
                nk[ns] = id;
                nv[ns] = j;
            }
            this.hashKeys = nk;
            this.hashVals = nv;
            this.hashGen = ng;
            this.hashEpoch = 1;
            return 1;
        }
    }

    private static BackingScratch acquireBackingScratch() {
        final BackingScratch tls = THREAD_BACKING_SCRATCH.get();
        if (!tls.inUse) {
            tls.inUse = true;
            return tls;
        }
        return new BackingScratch();
    }

    private static void releaseBackingScratch(final BackingScratch scratch) {
        scratch.inUse = false;
    }

    private static final long DIRTY_OVERLAY_TRIM_COOLDOWN_NANOS = 10_000_000L;
    private static final AtomicLong LAST_DIRTY_OVERLAY_TRIM_NANOS = new AtomicLong();

    private static NativeOffHeapAllocator.@Nullable NativeBlock tryAcquireDirtyOverlayBlock(final long byteSize) {
        NativeOffHeapAllocator.NativeBlock block = DIRTY_OVERLAY_POOL.tryAcquireBudgeted(byteSize);
        if (block != null) {
            return block;
        }
        // Proactively drain QSBR and trim clean CPU slabs (never GPU pinned slabs) before heap long[] fallback (goldleaf-ADR-053).
        final long now = System.nanoTime();
        final long prev = LAST_DIRTY_OVERLAY_TRIM_NANOS.get();
        if (now - prev >= DIRTY_OVERLAY_TRIM_COOLDOWN_NANOS
            && LAST_DIRTY_OVERLAY_TRIM_NANOS.compareAndSet(prev, now)) {
            QsbrReclaimer.tryAdvanceAndDrain(256);
            final long freed = GoldLeafActivePinnedArena.global().trimPooledSlabs(
                Math.max(byteSize, 8L * 1024L * 1024L), false
            );
            if (freed > 0L) {
                LAST_DIRTY_OVERLAY_TRIM_NANOS.compareAndSet(now, now - DIRTY_OVERLAY_TRIM_COOLDOWN_NANOS);
            }
            block = DIRTY_OVERLAY_POOL.tryAcquireBudgeted(byteSize);
        }
        return block;
    }

    static void resetDirtyOverlayTrimCooldownForTests() {
        LAST_DIRTY_OVERLAY_TRIM_NANOS.set(0L);
    }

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

    public static int octant6ForYzx(final int yzx) {
        return YZX_TO_OCTANT6[yzx];
    }

    /**
     * Computes the exact 64-bit {@code YZX_TO_OCTANT6} Hilbert-octant mask overlapped by a
     * section-local inclusive bounding box {@code [minLx..maxLx] x [minLy..maxLy] x [minLz..maxLz]}.
     */
    public static long octantBoxMask64(
        final int minLx,
        final int maxLx,
        final int minLy,
        final int maxLy,
        final int minLz,
        final int maxLz
    ) {
        final int ox0 = Math.max(0, minLx) >>> 2;
        final int ox1 = Math.min(15, maxLx) >>> 2;
        final int oy0 = Math.max(0, minLy) >>> 2;
        final int oy1 = Math.min(15, maxLy) >>> 2;
        final int oz0 = Math.max(0, minLz) >>> 2;
        final int oz1 = Math.min(15, maxLz) >>> 2;
        if (ox0 > ox1 || oy0 > oy1 || oz0 > oz1) {
            return 0L;
        }
        if (ox0 == 0 && ox1 == 3 && oy0 == 0 && oy1 == 3 && oz0 == 0 && oz1 == 3) {
            return -1L;
        }
        long mask = 0L;
        for (int oy = oy0; oy <= oy1; oy++) {
            final int yBase = oy << 10;
            for (int oz = oz0; oz <= oz1; oz++) {
                final int yzBase = yBase | (oz << 6);
                for (int ox = ox0; ox <= ox1; ox++) {
                    mask |= 1L << YZX_TO_OCTANT6[yzBase | (ox << 2)];
                }
            }
        }
        return mask;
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

        java.lang.ref.@Nullable WeakReference<GoldLeafOffHeapBlockSectionBacking> cachedDirtyOwner;
        @Nullable OffHeapDirtyOverlay cachedDirtyOverlay;
        int cachedDirtyVersion = -1;
        int cachedDistinctLen = -1;

        void invalidateDirtyCache() {
            this.cachedDirtyOwner = null;
            this.cachedDirtyOverlay = null;
            this.cachedDirtyVersion = -1;
            this.cachedDistinctLen = -1;
        }

        boolean matchesDirtyCache(
            final GoldLeafOffHeapBlockSectionBacking owner,
            final OffHeapDirtyOverlay overlay,
            final int dirtyVersion
        ) {
            final java.lang.ref.WeakReference<GoldLeafOffHeapBlockSectionBacking> ref = this.cachedDirtyOwner;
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
     * evacuation ({@code S-002}, {@code S-005}). Uses zero per-slice {@link Cleaner} registrations:
     * slab refcounts are managed deterministically on chunk unload or retired safely via
     * {@link QsbrReclaimer#retireAction(Runnable)} on replacement/evacuation ({@code goldleaf-ADR-053}).
     */
    private static final class SlabSliceView {
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab;
        final ByteBuffer slabBuf;
        final @Nullable MemorySegment directPayloadSeg;
        final boolean littleEndianBuf;
        final int payloadOffset;
        final int sliceBytes;
        final AtomicBoolean sliceReleased = new AtomicBoolean(false);

        SlabSliceView(
            final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
            final ByteBuffer slabBuf,
            final int payloadOffset,
            final int payloadLength
        ) {
            this(slab, slabBuf, payloadOffset, payloadLength, true);
        }

        SlabSliceView(
            final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
            final ByteBuffer slabBuf,
            final int payloadOffset,
            final int payloadLength,
            final boolean retainNow
        ) {
            this.slab = slab;
            this.slabBuf = Objects.requireNonNull(slabBuf, "slabBuf");
            this.littleEndianBuf = slabBuf.order() == ByteOrder.LITTLE_ENDIAN;
            this.payloadOffset = payloadOffset;
            this.sliceBytes = Math.max(0, payloadLength);
            this.directPayloadSeg = (slabBuf.isDirect() && this.sliceBytes > 0)
                ? MemorySegment.ofAddress(MemorySegment.ofBuffer(slabBuf).address() + payloadOffset).reinterpret(this.sliceBytes)
                : null;
            if (slab != null && retainNow) {
                slab.retainSliceManual(this.sliceBytes);
            }
        }

        void releaseSliceNow() {
            if (this.slab != null && this.sliceReleased.compareAndSet(false, true)) {
                this.slab.releaseSliceManual(this.sliceBytes);
            }
        }

        void retireSliceViaQsbr() {
            if (this.slab != null && !this.sliceReleased.get()) {
                QsbrReclaimer.retireAction(this::releaseSliceNow);
            }
        }
    }

    private static final int EVAC_SLOT_UNASSIGNED = -1;
    private static final int EVAC_SLOT_DETACHED = -2;

    private volatile SlabSliceView sliceView;
    private final Object gatherPinEvacLock = new Object();
    private final AtomicBoolean leaseReleased = new AtomicBoolean(false);
    private final AtomicInteger evacHandleSlotId = new AtomicInteger(EVAC_SLOT_UNASSIGNED);
    private final AtomicBoolean activeRepackEnqueued = new AtomicBoolean(false);
    private final Object nativeAuxLock = new Object();
    private final OffHeapReleaserState offHeapState = new OffHeapReleaserState();
    private final AtomicBoolean cleanerRegistered = new AtomicBoolean(false);
    private final AtomicBoolean standaloneCleanerDisarmed = new AtomicBoolean(false);
    private volatile Cleaner.@Nullable Cleanable offHeapCleanable;
    private volatile @Nullable GoldLeafChunkOffHeapLeaseGroup boundLeaseGroup;
    private volatile int boundLeaseSectionIndex = -1;

    private static final Cleaner OFF_HEAP_BACKING_CLEANER = Cleaner.create();
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final long DELTA_ROARING_AUX_HEADER_BYTES = 272L;

    /**
     * Indirect mutable holder consolidating slab slice, dirty overlay, and native aux reclamation
     * into one idempotent state object owned either by a chunk-level
     * {@link GoldLeafChunkOffHeapLeaseGroup} (zero per-section {@link Cleaner}) or at most one
     * standalone fallback {@link Cleaner} ({@code goldleaf-ADR-045}, {@code goldleaf-ADR-053}, {@code S-002}).
     */
    private static final class OffHeapReleaserState implements Runnable {
        volatile @Nullable SlabSliceView activeSliceView;
        volatile @Nullable OffHeapDirtyOverlay dirtyOverlay;
        volatile @Nullable NativeVoxelAuxHolder nativeVoxelAux;

        void retireAll(final boolean immediateSlabRelease) {
            final OffHeapDirtyOverlay ov = (OffHeapDirtyOverlay) RELEASER_DIRTY_VH.getAndSet(this, null);
            if (ov != null && ov.block != null) {
                QsbrReclaimer.retire(ov.block, DIRTY_OVERLAY_POOL);
            }
            final NativeVoxelAuxHolder aux = (NativeVoxelAuxHolder) RELEASER_AUX_VH.getAndSet(this, null);
            if (aux != null) {
                QsbrReclaimer.retire(aux.paletteFlagLut, null);
            }
            final SlabSliceView view = (SlabSliceView) RELEASER_SLICE_VH.getAndSet(this, null);
            if (view != null) {
                if (immediateSlabRelease) {
                    view.releaseSliceNow();
                } else {
                    view.retireSliceViaQsbr();
                }
            }
        }

        @Override
        public void run() {
            retireAll(false);
        }
    }

    private static final class StandaloneCleanerAction implements Runnable {
        private final OffHeapReleaserState state;
        private final AtomicBoolean disarmed;

        StandaloneCleanerAction(final OffHeapReleaserState state, final AtomicBoolean disarmed) {
            this.state = state;
            this.disarmed = disarmed;
        }

        @Override
        public void run() {
            if (!this.disarmed.get()) {
                this.state.retireAll(true);
            }
        }
    }

    private void ensureOffHeapCleanerRegistered() {
        if (this.boundLeaseGroup != null || this.leaseReleased.get()) {
            return;
        }
        if (this.cleanerRegistered.compareAndSet(false, true)) {
            if (this.boundLeaseGroup != null || this.leaseReleased.get()) {
                return;
            }
            this.offHeapCleanable = OFF_HEAP_BACKING_CLEANER.register(
                this,
                new StandaloneCleanerAction(this.offHeapState, this.standaloneCleanerDisarmed)
            );
        }
    }

    /**
     * Adopts this backing into a chunk-level {@link GoldLeafChunkOffHeapLeaseGroup}, immediately
     * disarming and unlinking any standalone per-section {@link Cleaner} ({@code goldleaf-ADR-053}, {@code S-002}).
     */
    public void adoptIntoChunkLeaseGroup(
        final @Nullable GoldLeafChunkOffHeapLeaseGroup group,
        final int sectionIndex
    ) {
        if (group == null || sectionIndex < 0 || this.leaseReleased.get()) {
            return;
        }
        final GoldLeafChunkOffHeapLeaseGroup prevGroup = this.boundLeaseGroup;
        final int prevIdx = this.boundLeaseSectionIndex;
        if (prevGroup == group && prevIdx == sectionIndex) {
            return;
        }
        this.boundLeaseGroup = group;
        this.boundLeaseSectionIndex = sectionIndex;
        if (prevGroup != null && prevIdx >= 0) {
            prevGroup.clearSectionLease(prevIdx, this.offHeapState);
        }
        group.bindSectionLease(sectionIndex, this.offHeapState);
        final Cleaner.Cleanable cleanable = this.offHeapCleanable;
        if (cleanable != null) {
            this.standaloneCleanerDisarmed.set(true);
            this.offHeapCleanable = null;
            cleanable.clean();
        }
    }

    /**
     * Reusable output view populated by {@link #tryPinForNativeRead(NativeLiveFlatView)} for direct
     * zero-copy C11 {@code GlLiveSectionDesc} ABI v2 binding ({@code goldleaf-ADR-030},
     * {@code goldleaf-ADR-040}, {@code goldleaf-ADR-045}, {@code DSN-2}).
     */
    public static final class NativeLiveFlatView {
        public long payloadAddr;
        public long paletteFlagsAddr;
        public long dirtyEntriesAddr;
        public int dirtyCount;
        public int dirtySlotCap;
        public int palLen;
        public int flatBits;
        public byte tileMode;
        public byte summaryMask;
        public byte dirtyIsLinear;
    }

    private static final class NativeVoxelAuxHolder {
        final NativeOffHeapAllocator.NativeBlock paletteFlagLut;
        final long paletteIdsByteOffset;
        final byte summaryMask;
        final byte uniformFlags4;

        NativeVoxelAuxHolder(
            final NativeOffHeapAllocator.NativeBlock paletteFlagLut,
            final long paletteIdsByteOffset,
            final byte summaryMask,
            final byte uniformFlags4
        ) {
            this.paletteFlagLut = paletteFlagLut;
            this.paletteIdsByteOffset = paletteIdsByteOffset;
            this.summaryMask = summaryMask;
            this.uniformFlags4 = uniformFlags4;
        }
    }

    public record OffHeapCompactionResult(
        @Nullable GoldLeafOffHeapBlockSectionBacking compactedBacking,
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
     * Unified 8-byte off-heap sparse dirty overlay ({@code 64 B} linear = 8 slots -> power-of-two
     * Fibonacci open-addressing hash starting at {@code 256 B} = 32 slots) backed by
     * {@link #DIRTY_OVERLAY_POOL} and reclaimed strictly via {@link QsbrReclaimer}
     * ({@code goldleaf-ADR-045}, {@code S-001}, {@code S-002}).
     *
     * <p>Hybrid zeroing: {@code 64 B} linear blocks skip zeroing on recycle (readers scan strictly
     * {@code [0..count)}); {@code >= 256 B} hash blocks are zeroed before publication.</p>
     */
    private static final class OffHeapDirtyOverlay {
        static final int LINEAR_CAP = 8;
        static final int INITIAL_HASH_CAP = 32;

        final NativeOffHeapAllocator.@Nullable NativeBlock block;
        final MemorySegment segment;
        final int slotCap;
        final boolean linear;
        volatile int count;
        volatile int version;
        volatile long octantMask;
        volatile long frozenEpoch;
        long bloom0;
        long bloom1;
        long bloom2;
        long bloom3;

        OffHeapDirtyOverlay(
            final NativeOffHeapAllocator.@Nullable NativeBlock block,
            final MemorySegment segment,
            final int slotCap,
            final boolean linear,
            final int count,
            final int version,
            final long octantMask,
            final long bloom0,
            final long bloom1,
            final long bloom2,
            final long bloom3
        ) {
            this.block = block;
            this.segment = segment;
            this.slotCap = slotCap;
            this.linear = linear;
            this.count = count;
            this.version = version;
            this.octantMask = octantMask;
            this.frozenEpoch = 0L;
            this.bloom0 = bloom0;
            this.bloom1 = bloom1;
            this.bloom2 = bloom2;
            this.bloom3 = bloom3;
        }

        static long bloomBitsForPos12(final int pos12) {
            final int h1 = (pos12 * 0x9E3779B9) >>> 26;
            final int h2 = ((pos12 ^ (pos12 >>> 5)) * 0x85EBCA6B) >>> 26;
            return (1L << h1) | (1L << h2);
        }

        static OffHeapDirtyOverlay createSingle(
            final NativeOffHeapAllocator.@Nullable NativeBlock block,
            final int slotCap,
            final boolean linear,
            final int count,
            final int version,
            final long octantMask,
            final int pos12
        ) {
            final MemorySegment seg = block != null ? block.segment() : MemorySegment.ofArray(new long[slotCap]);
            final long bits = bloomBitsForPos12(pos12);
            final int w = (pos12 >>> 10) & 3;
            return new OffHeapDirtyOverlay(
                block, seg, slotCap, linear, count, version, octantMask,
                w == 0 ? bits : 0L,
                w == 1 ? bits : 0L,
                w == 2 ? bits : 0L,
                w == 3 ? bits : 0L
            );
        }

        static OffHeapDirtyOverlay withAddedPos(
            final OffHeapDirtyOverlay prev,
            final NativeOffHeapAllocator.@Nullable NativeBlock block,
            final MemorySegment seg,
            final int slotCap,
            final boolean linear,
            final int count,
            final int version,
            final long octantMask,
            final int pos12
        ) {
            final long bits = bloomBitsForPos12(pos12);
            final int w = (pos12 >>> 10) & 3;
            return new OffHeapDirtyOverlay(
                block, seg, slotCap, linear, count, version, octantMask,
                w == 0 ? (prev.bloom0 | bits) : prev.bloom0,
                w == 1 ? (prev.bloom1 | bits) : prev.bloom1,
                w == 2 ? (prev.bloom2 | bits) : prev.bloom2,
                w == 3 ? (prev.bloom3 | bits) : prev.bloom3
            );
        }

        void markBloomRelease(final int pos12) {
            final long bits = bloomBitsForPos12(pos12);
            switch ((pos12 >>> 10) & 3) {
                case 0 -> OVERLAY_BLOOM0_VH.setRelease(this, this.bloom0 | bits);
                case 1 -> OVERLAY_BLOOM1_VH.setRelease(this, this.bloom1 | bits);
                case 2 -> OVERLAY_BLOOM2_VH.setRelease(this, this.bloom2 | bits);
                default -> OVERLAY_BLOOM3_VH.setRelease(this, this.bloom3 | bits);
            }
        }

        void markBloomWordsRelease(final long b0, final long b1, final long b2, final long b3) {
            if (b0 != 0L) {
                OVERLAY_BLOOM0_VH.setRelease(this, this.bloom0 | b0);
            }
            if (b1 != 0L) {
                OVERLAY_BLOOM1_VH.setRelease(this, this.bloom1 | b1);
            }
            if (b2 != 0L) {
                OVERLAY_BLOOM2_VH.setRelease(this, this.bloom2 | b2);
            }
            if (b3 != 0L) {
                OVERLAY_BLOOM3_VH.setRelease(this, this.bloom3 | b3);
            }
        }

        boolean mightContain(final int pos12) {
            if ((this.octantMask & (1L << YZX_TO_OCTANT6[pos12])) == 0L) {
                return false;
            }
            final long bits = bloomBitsForPos12(pos12);
            final long word = switch ((pos12 >>> 10) & 3) {
                case 0 -> (long) OVERLAY_BLOOM0_VH.getAcquire(this);
                case 1 -> (long) OVERLAY_BLOOM1_VH.getAcquire(this);
                case 2 -> (long) OVERLAY_BLOOM2_VH.getAcquire(this);
                default -> (long) OVERLAY_BLOOM3_VH.getAcquire(this);
            };
            return (word & bits) == bits;
        }

        long lookupEntry(final int pos12) {
            if (!mightContain(pos12)) {
                return 0L;
            }
            final MemorySegment seg = this.segment;
            final long key = (long) (pos12 + 1);
            if (this.linear) {
                final int n = Math.min((int) OVERLAY_COUNT_VH.getAcquire(this), this.slotCap);
                for (int i = 0; i < n; i++) {
                    final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) i << 3);
                    if ((entry >>> DIRTY64_POS_SHIFT) == key) {
                        return entry;
                    }
                }
                return 0L;
            }
            final int mask = this.slotCap - 1;
            int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
            for (int probes = 0; probes < this.slotCap; probes++) {
                final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) slot << 3);
                final long entryKey = entry >>> DIRTY64_POS_SHIFT;
                if (entryKey == 0L) {
                    return 0L;
                }
                if (entryKey == key) {
                    return entry;
                }
                slot = (slot + 1) & mask;
            }
            return 0L;
        }

        OffHeapDirtyOverlay copyToFreshBlock() {
            final long byteSize = (long) this.slotCap << 3;
            final NativeOffHeapAllocator.@Nullable NativeBlock fresh = tryAcquireDirtyOverlayBlock(byteSize);
            final MemorySegment dst = fresh != null ? fresh.segment() : MemorySegment.ofArray(new long[this.slotCap]);
            if (fresh != null && !this.linear) {
                dst.asSlice(0L, byteSize).fill((byte) 0);
            }
            final int n = (int) OVERLAY_COUNT_VH.getAcquire(this);
            final int limit = this.linear ? Math.min(n, this.slotCap) : this.slotCap;
            for (int i = 0; i < limit; i++) {
                final long entry = (long) SEG_LONG_LE_VH.getAcquire(this.segment, (long) i << 3);
                if (entry != 0L) {
                    SEG_LONG_LE_VH.set(dst, (long) i << 3, entry);
                }
            }
            return new OffHeapDirtyOverlay(
                fresh, dst, this.slotCap, this.linear, n, this.version, this.octantMask,
                (long) OVERLAY_BLOOM0_VH.getAcquire(this),
                (long) OVERLAY_BLOOM1_VH.getAcquire(this),
                (long) OVERLAY_BLOOM2_VH.getAcquire(this),
                (long) OVERLAY_BLOOM3_VH.getAcquire(this)
            );
        }
    }

    private byte activeSlabMask4;
    private final int activeWords;
    private long octreeMask64;
    private volatile BlockState[] palette;
    private volatile int[] paletteRuntimeIds;
    private final short[] containerOffsets;
    private int @Nullable [] precomputedPaletteVoxelCounts;
    private boolean allPaletteOpaqueNonEmitting;
    private boolean allPaletteTransparentNonEmitting;
    private boolean anyPaletteLightEmitting;
    private final int hotPromoteDirtyThreshold;
    private final int hotPromoteReadThreshold;
    private final IntFunction<BlockState> stateById;
    private final ToIntFunction<BlockState> idByState;
    private final @Nullable String worldId;

    private volatile @Nullable LcaDeltaRoaringReadIndex readIndex;
    private int deltaRoaringReadHits;
    private boolean hotReadPromoteReady;
    private volatile boolean outerRingReadOnly;
    private volatile boolean exclusiveFlatMutable;
    private volatile boolean protoChunkPromoEligible;
    private boolean octreeMaskDirty;
    private @Nullable BlockState lastWrittenState;
    private int lastWrittenOrd = -1;
    private static final int PROTO_DELTA_ROARING_PROMOTE_DIRTY_THRESHOLD = 8;

    private GoldLeafOffHeapBlockSectionBacking(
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
        this(
            slab, slabBuf, payloadOffset, payloadLength, curveId, blockMode, flatBits, octreeMask64,
            palette, paletteRuntimeIds, containerOffsets, precomputedPaletteVoxelCounts,
            hotPromoteDirtyThreshold, stateById, idByState, worldId, null, -1, true
        );
    }

    private GoldLeafOffHeapBlockSectionBacking(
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
        final @Nullable String worldId,
        final @Nullable GoldLeafChunkOffHeapLeaseGroup leaseGroup,
        final int leaseSectionIndex,
        final boolean retainSlabNow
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
        final SlabSliceView initialView = new SlabSliceView(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            retainSlabNow
        );
        this.sliceView = initialView;
        RELEASER_SLICE_VH.setRelease(this.offHeapState, initialView);
        if (leaseGroup != null && leaseSectionIndex >= 0) {
            this.boundLeaseGroup = leaseGroup;
            this.boundLeaseSectionIndex = leaseSectionIndex;
            leaseGroup.bindSectionLease(leaseSectionIndex, this.offHeapState);
        } else if (slab != null) {
            ensureOffHeapCleanerRegistered();
        }
    }

    /**
     * Validates and activates a zero-copy off-heap `.lca` Delta-Roaring section directly over
     * {@code slabBuf[payloadOffset .. payloadOffset + payloadLength)}. Allocates zero {@code byte[]}
     * copies and retains a {@link Cleaner}-managed safe-memory-reclamation lease on {@code slab}.
     *
     * @return activated backing, or {@code null} if the payload header/containers fail validation
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFromOffHeap(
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

    public static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFromOffHeap(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int curveId,
        final int blockMode,
        final long octreeMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final @Nullable String worldId,
        final @Nullable GoldLeafChunkOffHeapLeaseGroup leaseGroup,
        final int leaseSectionIndex
    ) {
        return tryActivateFromOffHeapInternal(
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
            worldId,
            leaseGroup,
            leaseSectionIndex
        );
    }

    public static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFromOffHeap(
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
        return tryActivateFromOffHeapInternal(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            curveId,
            blockMode,
            octreeMask64,
            palette,
            paletteRuntimeIds,
            hotPromoteDirtyThreshold,
            stateById,
            idByState,
            worldId,
            null,
            -1
        );
    }

    private static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFromOffHeapInternal(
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
        final @Nullable String worldId,
        final @Nullable GoldLeafChunkOffHeapLeaseGroup leaseGroup,
        final int leaseSectionIndex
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
        final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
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
            worldId,
            leaseGroup,
            leaseSectionIndex,
            true
        );
        if (slab != null) {
            slab.registerEvacuableBacking(backing);
        }
        return backing;
    }

    /**
     * Validates and activates a zero-copy off-heap `.lca` Flat-Bitpack section directly over
     * {@code slabBuf[payloadOffset .. payloadOffset + payloadLength)} ({@code goldleaf-ADR-031} §2.1).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFlatBitpackFromOffHeap(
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
            worldId,
            null,
            -1
        );
    }

    public static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFlatBitpackFromOffHeap(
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
        return tryActivateFlatBitpackFromOffHeap(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            flatBits,
            octreeOccupancyMask64,
            palette,
            paletteRuntimeIds,
            worldId,
            null,
            -1
        );
    }

    public static @Nullable GoldLeafOffHeapBlockSectionBacking tryActivateFlatBitpackFromOffHeap(
        final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab,
        final ByteBuffer slabBuf,
        final int payloadOffset,
        final int payloadLength,
        final int flatBits,
        final long octreeOccupancyMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final @Nullable String worldId,
        final @Nullable GoldLeafChunkOffHeapLeaseGroup leaseGroup,
        final int leaseSectionIndex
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
        final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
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
            worldId,
            leaseGroup,
            leaseSectionIndex,
            true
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
     * Activates a zero-copy off-heap `.lca` (Delta-Roaring or FlatBitPack) section directly over
     * a disk-read off-heap {@link LcaBlockSection.OffHeapSectionSlice} ({@code goldleaf-ADR-030},
     * {@code anvil-api-ADR-007}). Allocates zero {@code byte[]} copies and retains a strong
     * reference to {@code slice.slabBuf()} until this backing is GC'd (zero {@code S-002} leak).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromDiskOffHeapSlice(
        final LcaBlockSection.OffHeapSectionSlice slice,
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

    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromDiskOffHeapSlice(
        final LcaBlockSection.OffHeapSectionSlice slice,
        final int hotPromoteDirtyThreshold,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId
    ) {
        // Zero-allocation view over LcaRegionReader's already-mapped disk buffer (slab == null):
        // never reject on NativeOffHeapAllocator.isOverGlobalBudget(), which would force fallback
        // to heap PalettedContainer + recalcBlockCounts() while freeing 0 off-heap bytes (S-002).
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
        return new GoldLeafOffHeapBlockSectionBacking(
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
     * Copies a validated {@link LcaBlockSection.OffHeapSectionSlice} (e.g. from a
     * {@link VramChunkTierCache} clean frame hit) directly into an unpinned
     * {@link GoldLeafActivePinnedArena.ActiveSlab} while preserving {@code paletteVoxelCounts}
     * and {@code containerOffsets} for O(paletteSize) cold construction without retaining the
     * source chunk-frame {@code byte[]} on the Java heap ({@code goldleaf-ADR-038},
     * {@code goldleaf-ADR-045}, {@code S-002}, {@code S-004}).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromOffHeapSectionSliceToActiveSlab(
        final LcaBlockSection.OffHeapSectionSlice slice,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        return fromOffHeapSectionSliceToActiveSlab(
            slice,
            resolveConfiguredHotPromoteThreshold(),
            Block::stateById,
            Block::getId,
            worldId,
            arena
        );
    }

    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromOffHeapSectionSliceToActiveSlab(
        final LcaBlockSection.OffHeapSectionSlice slice,
        final int hotPromoteDirtyThreshold,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (slice == null || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final int payloadLen = slice.payloadLength();
        final int payloadOff = slice.payloadOffset();
        final ByteBuffer srcBuf = slice.slabBuf();
        if (srcBuf == null || payloadLen <= 0 || payloadOff < 0 || payloadOff + payloadLen > srcBuf.capacity()) {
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
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, payloadLen);
        if (slab == null) {
            return null;
        }
        try {
            final int dstOff = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            MemorySegment.copy(
                MemorySegment.ofBuffer(srcBuf),
                payloadOff,
                MemorySegment.ofBuffer(slabBuf),
                dstOff,
                payloadLen
            );
            final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
                slab,
                slabBuf,
                dstOff,
                payloadLen,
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
            slab.commitBytes(payloadLen);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    /**
     * Fail-closed compact heap fallback for {@link #fromOffHeapSectionSliceToActiveSlab} when the
     * Global CAS Off-Heap Budget is saturated: copies only the section's exact compressed payload
     * ({@code ~200 B - 2 KiB}) into a dedicated {@code byte[]}-backed {@link ByteBuffer} (allocating
     * {@code 0} off-heap bytes) while preserving {@code paletteVoxelCounts} and sparse
     * {@link LcaNativeChunkDescriptor} residency without {@code recalcBlockCounts()} ({@code S-002},
     * {@code S-004}).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromCompactHeapSectionSlice(
        final LcaBlockSection.OffHeapSectionSlice slice,
        final @Nullable String worldId
    ) {
        if (slice == null) {
            return null;
        }
        final int payloadLen = slice.payloadLength();
        final int payloadOff = slice.payloadOffset();
        final ByteBuffer srcBuf = slice.slabBuf();
        if (srcBuf == null || payloadLen <= 0 || payloadOff < 0 || payloadOff + payloadLen > srcBuf.capacity()) {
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
            palette[i] = Block.stateById(runtimeIds[i]);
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
        final byte[] exactCopy = new byte[payloadLen];
        srcBuf.get(payloadOff, exactCopy, 0, payloadLen);
        return new GoldLeafOffHeapBlockSectionBacking(
            null,
            ByteBuffer.wrap(exactCopy),
            0,
            payloadLen,
            slice.curveId() & 3,
            bMode,
            fBits,
            slice.octreeMask64(),
            palette,
            runtimeIds,
            offsets,
            slice.paletteVoxelCounts(),
            resolveConfiguredHotPromoteThreshold(),
            Block::stateById,
            Block::getId,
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

    int ensureEvacHandleSlot() {
        final int cur = this.evacHandleSlotId.get();
        if (cur >= 0) {
            return cur;
        }
        if (cur == EVAC_SLOT_DETACHED || this.leaseReleased.get()) {
            return -1;
        }
        final int allocated = GoldLeafActivePinnedArena.OFFHEAP_EVAC_HANDLE_TABLE.allocateSlot(this);
        if (this.evacHandleSlotId.compareAndSet(EVAC_SLOT_UNASSIGNED, allocated)) {
            if (this.leaseReleased.get()) {
                detachFromEvacuationRegistry();
                return -1;
            }
            return allocated;
        }
        GoldLeafActivePinnedArena.OFFHEAP_EVAC_HANDLE_TABLE.freeSlot(allocated, this);
        final int winner = this.evacHandleSlotId.get();
        return winner >= 0 ? winner : -1;
    }

    void detachFromEvacuationRegistry() {
        final int prev = this.evacHandleSlotId.getAndSet(EVAC_SLOT_DETACHED);
        if (prev >= 0) {
            GoldLeafActivePinnedArena.OFFHEAP_EVAC_HANDLE_TABLE.freeSlot(prev, this);
        }
    }

    @Override
    public void onDetachedFromContainer() {
        synchronized (this.gatherPinEvacLock) {
            if (!this.leaseReleased.compareAndSet(false, true)) {
                return;
            }
        }
        detachFromEvacuationRegistry();
        clearBoundChunkLeaseSlot();
        this.offHeapState.retireAll(false);
        disarmStandaloneCleaner();
    }

    private void clearBoundChunkLeaseSlot() {
        final GoldLeafChunkOffHeapLeaseGroup group = this.boundLeaseGroup;
        final int idx = this.boundLeaseSectionIndex;
        this.boundLeaseGroup = null;
        this.boundLeaseSectionIndex = -1;
        if (group != null && idx >= 0) {
            group.clearSectionLease(idx, this.offHeapState);
        }
    }

    private void disarmStandaloneCleaner() {
        final Cleaner.Cleanable cleanable = this.offHeapCleanable;
        this.offHeapCleanable = null;
        if (cleanable != null) {
            this.standaloneCleanerDisarmed.set(true);
            cleanable.clean();
        }
    }

    /**
     * Lock-free off-tick sparse-slab evacuation helper called by
     * {@link GoldLeafActivePinnedArena#evacuateSparseSlabs}: copies this section's immutable
     * `.lca` payload direct-to-direct into {@code destSlab} and atomically swaps
     * {@link #sliceView} so the old sparse slab can recycle on the next QSBR epoch once in-flight
     * readers finish ({@code goldleaf-ADR-053}, {@code S-002}, {@code S-005}).
     */
    boolean tryEvacuateFromSlab(
        final GoldLeafActivePinnedArena.ActiveSlab expectedOldSlab,
        final GoldLeafActivePinnedArena.ActiveSlab destSlab
    ) {
        if (this.payloadLength <= 0 || destSlab == expectedOldSlab || this.leaseReleased.get()) {
            return false;
        }
        final SlabSliceView displacedView;
        synchronized (this.gatherPinEvacLock) {
            if (this.leaseReleased.get() || this.activeGatherWritePins > 0 || this.exclusiveFlatMutable) {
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
            final SlabSliceView nextView = new SlabSliceView(destSlab, destBuf, newOffset, this.payloadLength, true);
            this.sliceView = nextView;
            RELEASER_SLICE_VH.setRelease(this.offHeapState, nextView);
            destSlab.registerEvacuableBacking(this);
            displacedView = oldView;
        }
        displacedView.retireSliceViaQsbr();
        return true;
    }

    /**
     * Returns {@code true} in O(1) when every block state in this clean section is fully opaque
     * ({@code lightBlock == 15}), non-shape-occluding, and non-light-emitting.
     */
    @Override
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
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        return ov != null ? ov.slotCap : 0;
    }

    /**
     * Stamps {@code frozenEpoch = max(frozenEpoch, leaseEpoch)} atomically on the current dirty
     * overlay for a queued async lease ({@code goldleaf-ADR-045} ZCR-03).
     *
     * @return the stamped epoch, or {@code 0L} if this section currently has no dirty overlay
     */
    public long stampFrozenEpochForLease(final long leaseEpoch) {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        if (ov == null) {
            return 0L;
        }
        return stampOverlayFrozenEpochCas(ov, leaseEpoch);
    }

    private static long stampOverlayFrozenEpochCas(final OffHeapDirtyOverlay ov, final long leaseEpoch) {
        while (true) {
            final long cur = (long) OVERLAY_FROZEN_EPOCH_VH.getAcquire(ov);
            if (leaseEpoch <= cur) {
                return cur;
            }
            if (OVERLAY_FROZEN_EPOCH_VH.compareAndSet(ov, cur, leaseEpoch)) {
                return leaseEpoch;
            }
        }
    }

    /**
     * Immutable zero-copy off-heap wire-lease snapshot of a single section captured under a
     * chunk-level {@link QsbrReclaimer.EpochPinCounter} ({@code goldleaf-ADR-045} ZCR-04, Fork 2).
     * Holds a strong {@link SlabSliceView} reference and an active {@link #tryPinForGatherWrite()}
     * I/O pin until {@link #release()} is invoked ({@code S-002}).
     */
    public static final class WireLeaseSlot {
        public final GoldLeafOffHeapBlockSectionBacking owner;
        @SuppressWarnings("unused")
        private final SlabSliceView pinnedSliceView;
        public final long payloadAddr;
        public final int payloadLen;
        public final long nativePaletteIdsAddr;
        public final int[] paletteRuntimeIds;
        public final short[] containerOffsets;
        public final long dirtyEntriesAddr;
        public final int dirtySlotCap;
        public final boolean dirtyIsLinear;
        public final long octreeMask64;
        public final int blockMode;
        public final int flatBits;
        public final int curveId;

        WireLeaseSlot(
            final GoldLeafOffHeapBlockSectionBacking owner,
            final SlabSliceView pinnedSliceView,
            final long payloadAddr,
            final int payloadLen,
            final long nativePaletteIdsAddr,
            final int[] paletteRuntimeIds,
            final short[] containerOffsets,
            final long dirtyEntriesAddr,
            final int dirtySlotCap,
            final boolean dirtyIsLinear,
            final long octreeMask64,
            final int blockMode,
            final int flatBits,
            final int curveId
        ) {
            this.owner = owner;
            this.pinnedSliceView = pinnedSliceView;
            this.payloadAddr = payloadAddr;
            this.payloadLen = payloadLen;
            this.nativePaletteIdsAddr = nativePaletteIdsAddr;
            this.paletteRuntimeIds = paletteRuntimeIds;
            this.containerOffsets = containerOffsets;
            this.dirtyEntriesAddr = dirtyEntriesAddr;
            this.dirtySlotCap = dirtySlotCap;
            this.dirtyIsLinear = dirtyIsLinear;
            this.octreeMask64 = octreeMask64;
            this.blockMode = blockMode;
            this.flatBits = flatBits;
            this.curveId = curveId;
        }

        public void release() {
            this.owner.releaseGatherWritePin();
        }
    }

    /**
     * Captures a zero-{@code snapshotCopy()}, zero-{@code Cleaner} off-heap wire lease slot for
     * {@code gl_lca_encode_chunk_sections_direct} ({@code goldleaf-ADR-045} ZCR-04, Fork 2,
     * {@code S-002}).
     *
     * <p>Pins the backing {@link GoldLeafActivePinnedArena.ActiveSlab} via
     * {@link #tryPinForGatherWrite()}, stamps {@code frozenEpoch} on any live dirty overlay so
     * concurrent region-thread edits CoW-clone onto a fresh block instead of mutating in place,
     * and reuses {@code nativeVoxelAux} palette IDs if already allocated without eagerly creating
     * persistent off-heap aux memory for visual-only sections (Fork 2).</p>
     *
     * @param leaseEpoch epoch of the caller's active {@link QsbrReclaimer.EpochPinCounter}
     * @return pinned {@link WireLeaseSlot}, or {@code null} fail-closed if released or unpinnable
     */
    public @Nullable WireLeaseSlot tryCaptureWireLeaseSlot(final long leaseEpoch) {
        if (this.leaseReleased.get()) {
            return null;
        }
        if (!tryPinForGatherWrite()) {
            return null;
        }
        boolean success = false;
        try {
            if (this.leaseReleased.get()) {
                return null;
            }
            final SlabSliceView view = this.sliceView;
            if (view == null || view.slabBuf == null || !view.slabBuf.isDirect()) {
                return null;
            }
            final long payloadAddr = MemorySegment.ofBuffer(view.slabBuf).address() + view.payloadOffset;
            final NativeVoxelAuxHolder aux = this.offHeapState.nativeVoxelAux;
            final long nativePaletteAddr = aux != null
                ? aux.paletteFlagLut.segment().address() + aux.paletteIdsByteOffset
                : 0L;
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            long dirtyAddr = 0L;
            int dirtyCap = 0;
            boolean dirtyLin = true;
            if (ov != null) {
                stampOverlayFrozenEpochCas(ov, leaseEpoch);
                final int ovCount = (int) OVERLAY_COUNT_VH.getAcquire(ov);
                if (ovCount > 0) {
                    if (!ov.segment.isNative()) {
                        return null;
                    }
                    dirtyAddr = ov.segment.address();
                    dirtyLin = ov.linear;
                    dirtyCap = dirtyLin ? Math.min(ovCount, ov.slotCap) : ov.slotCap;
                }
            }
            final WireLeaseSlot slot = new WireLeaseSlot(
                this,
                view,
                payloadAddr,
                this.payloadLength,
                nativePaletteAddr,
                this.paletteRuntimeIds,
                this.containerOffsets,
                dirtyAddr,
                dirtyCap,
                dirtyLin,
                this.octreeMask64,
                this.blockMode & 3,
                this.flatBits & 0xFF,
                this.curveId & 3
            );
            success = true;
            return slot;
        } finally {
            if (!success) {
                releaseGatherWritePin();
            }
        }
    }

    /**
     * Pure-Java Tier-0 wire fallback for an active {@link WireLeaseSlot} that reads strictly from
     * the lease's frozen {@code dirtyEntriesAddr} overlay (rather than {@code owner}'s live
     * overlay) so point-in-time {@code ZCR-03} snapshot semantics hold even when native FFM is
     * disabled ({@code S-001}, {@code S-004}).
     */
    public static void writeVanillaFromLeaseSlot(
        final WireLeaseSlot slot,
        final FriendlyByteBuf out,
        final IdMap<BlockState> globalMap
    ) {
        final int globalBits = Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(2, globalMap.size()) - 1));
        if (slot.dirtyEntriesAddr == 0L || slot.dirtySlotCap <= 0) {
            slot.owner.writeCleanWire(out, globalBits);
            return;
        }
        final int[] voxels = slot.owner.unpackCleanBaseRuntimeVoxels();
        final MemorySegment dirtySeg = MemorySegment.ofAddress(slot.dirtyEntriesAddr)
            .reinterpret((long) slot.dirtySlotCap << 3);
        final VarHandle longAcquireVh = ValueLayout.JAVA_LONG.varHandle();
        for (int i = 0; i < slot.dirtySlotCap; i++) {
            final long entry = (long) longAcquireVh.getAcquire(dirtySeg, (long) i << 3);
            final int pos12 = ((int) (entry >>> DIRTY64_POS_SHIFT)) - 1;
            if (pos12 >= 0 && pos12 < SECTION_VOXELS) {
                voxels[pos12] = (int) (entry & DIRTY64_STATE_MASK);
            }
        }
        writeMaterializedVoxelsVanilla(voxels, out, globalBits);
    }

    private int[] unpackCleanBaseRuntimeVoxels() {
        final int[] ordinals = new int[SECTION_VOXELS];
        materializeOrdinals(ordinals);
        final int[] ids = this.paletteRuntimeIds;
        final int palLen = ids.length;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int ord = ordinals[i];
            ordinals[i] = ids[ord >= 0 && ord < palLen ? ord : 0];
        }
        return ordinals;
    }

    private static void writeMaterializedVoxelsVanilla(
        final int[] voxels4096,
        final FriendlyByteBuf out,
        final int globalBits
    ) {
        final int[] distinct = new int[256];
        final int[] ordinals = new int[SECTION_VOXELS];
        int distinctLen = 0;
        boolean overflow = false;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int id = voxels4096[i];
            int found = -1;
            for (int k = 0; k < distinctLen; k++) {
                if (distinct[k] == id) {
                    found = k;
                    break;
                }
            }
            if (found < 0) {
                if (distinctLen >= 256) {
                    overflow = true;
                    break;
                }
                found = distinctLen++;
                distinct[found] = id;
            }
            ordinals[i] = found;
        }
        if (!overflow) {
            if (distinctLen == 1) {
                out.writeByte(0);
                out.writeVarInt(distinct[0]);
                return;
            }
            final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(distinctLen - 1));
            out.writeByte(bits);
            out.writeVarInt(distinctLen);
            for (int k = 0; k < distinctLen; k++) {
                out.writeVarInt(distinct[k]);
            }
            writePackedIntsBE(ordinals, bits, out);
            return;
        }
        out.writeByte(globalBits);
        writePackedIntsBE(voxels4096, globalBits, out);
    }

    private static void writePackedIntsBE(final int[] vals4096, final int bits, final FriendlyByteBuf out) {
        final int entriesPerLong = 64 / bits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        final long mask = bits >= 32 ? 0xFFFF_FFFFL : ((1L << bits) - 1L);
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                word |= (((long) vals4096[idx]) & mask) << shift;
                shift += bits;
            }
            out.writeLong(word);
        }
    }

    /** Deterministically drains all pooled dirty overlay blocks on shutdown ({@code S-002}). */
    public static void drainDirtyOverlayPoolForShutdown() {
        DIRTY_OVERLAY_POOL.drainAll();
    }

    public static long dirtyOverlayPoolBytesForTest() {
        return DIRTY_OVERLAY_POOL.pooledBytes();
    }

    public boolean isDirtyOverlayLinearForTest() {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        return ov != null && ov.linear;
    }

    public long dirtyOverlayAddressForTest() {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        return ov != null ? ov.segment.address() : 0L;
    }

    public long dirtyOverlayFrozenEpochForTest() {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        return ov != null ? (long) OVERLAY_FROZEN_EPOCH_VH.getAcquire(ov) : 0L;
    }

    public long nativeVoxelAuxPaletteIdsAddressForTest() {
        final NativeVoxelAuxHolder aux = this.offHeapState.nativeVoxelAux;
        return aux != null ? aux.paletteFlagLut.segment().address() + aux.paletteIdsByteOffset : 0L;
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
        final boolean qsbrEntered = this.offHeapState.dirtyOverlay != null && QsbrReclaimer.enterAdHocRead();
        try {
            if (allSame) {
                Arrays.fill(outVoxelInfo, secBase, secBase + SECTION_VOXELS, firstPacked);
            } else if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK
                && packFlatLightVoxelsFast(this.sliceView, this.flatBits & 0xFF, this.payloadLength, lut, palLen, outVoxelInfo, secBase)) {
                // Bulk-copied once from DirectByteBuffer slab into L1 byte[] and unpacked directly.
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
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov != null) {
                final int ovCount = (int) OVERLAY_COUNT_VH.getAcquire(ov);
                if (ovCount > 0) {
                    final MemorySegment seg = ov.segment;
                    final int limit = ov.linear ? Math.min(ovCount, ov.slotCap) : ov.slotCap;
                    for (int i = 0; i < limit; i++) {
                        final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) i << 3);
                        final int pos12 = (int) (entry >>> DIRTY64_POS_SHIFT) - 1;
                        if (pos12 < 0 || pos12 >= SECTION_VOXELS) {
                            continue;
                        }
                        if ((entry & DIRTY64_COND_OPAQUE_BIT) != 0L) {
                            return -1;
                        }
                        final int lightHint8 = (int) ((entry >>> DIRTY64_LIGHT_SHIFT) & 0xFFL);
                        if ((lightHint8 & 0xF0) != 0) {
                            hasEmission = true;
                        }
                        outVoxelInfo[secBase + pos12] = (byte) lightHint8;
                    }
                }
            }
        } finally {
            if (qsbrEntered) {
                QsbrReclaimer.exitToQuiescent();
            }
        }
        return hasEmission ? 1 : 0;
    }

    private static boolean packFlatLightVoxelsFast(
        final SlabSliceView view,
        final int bits,
        final int payloadLength,
        final byte[] lut,
        final int palLen,
        final byte[] outVoxelInfo,
        final int secBase
    ) {
        if (bits != 4 && bits != 8 && bits != 2 && bits != 1) {
            return false;
        }
        final int requiredBytes = (SECTION_VOXELS * bits + 7) >>> 3;
        if (payloadLength < requiredBytes) {
            return false;
        }
        final WireScratch scratch = WIRE_SCRATCH.get();
        final byte[] raw = scratch.ensurePayloadCapacity(requiredBytes);
        view.slabBuf.get(view.payloadOffset, raw, 0, requiredBytes);
        if (bits == 4) {
            if (palLen >= 16) {
                for (int bi = 0, vi = secBase; bi < 2048; bi++, vi += 2) {
                    final int b = raw[bi] & 0xFF;
                    outVoxelInfo[vi] = lut[b & 0x0F];
                    outVoxelInfo[vi + 1] = lut[b >>> 4];
                }
            } else {
                for (int bi = 0, vi = secBase; bi < 2048; bi++, vi += 2) {
                    final int b = raw[bi] & 0xFF;
                    final int o0 = b & 0x0F;
                    final int o1 = b >>> 4;
                    outVoxelInfo[vi] = lut[o0 < palLen ? o0 : 0];
                    outVoxelInfo[vi + 1] = lut[o1 < palLen ? o1 : 0];
                }
            }
            return true;
        }
        if (bits == 8) {
            if (palLen >= 256) {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    outVoxelInfo[secBase + i] = lut[raw[i] & 0xFF];
                }
            } else {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    final int o = raw[i] & 0xFF;
                    outVoxelInfo[secBase + i] = lut[o < palLen ? o : 0];
                }
            }
            return true;
        }
        if (bits == 2) {
            for (int bi = 0, vi = secBase; bi < 1024; bi++, vi += 4) {
                final int b = raw[bi] & 0xFF;
                final int o0 = b & 3;
                final int o1 = (b >>> 2) & 3;
                final int o2 = (b >>> 4) & 3;
                final int o3 = b >>> 6;
                outVoxelInfo[vi] = lut[o0 < palLen ? o0 : 0];
                outVoxelInfo[vi + 1] = lut[o1 < palLen ? o1 : 0];
                outVoxelInfo[vi + 2] = lut[o2 < palLen ? o2 : 0];
                outVoxelInfo[vi + 3] = lut[o3 < palLen ? o3 : 0];
            }
            return true;
        }
        final byte l0 = lut[0];
        final byte l1 = palLen > 1 ? lut[1] : l0;
        for (int bIdx = 0; bIdx < 512; bIdx++) {
            final int b = raw[bIdx] & 0xFF;
            final int base = secBase + (bIdx << 3);
            outVoxelInfo[base] = (b & 1) != 0 ? l1 : l0;
            outVoxelInfo[base + 1] = (b & 2) != 0 ? l1 : l0;
            outVoxelInfo[base + 2] = (b & 4) != 0 ? l1 : l0;
            outVoxelInfo[base + 3] = (b & 8) != 0 ? l1 : l0;
            outVoxelInfo[base + 4] = (b & 16) != 0 ? l1 : l0;
            outVoxelInfo[base + 5] = (b & 32) != 0 ? l1 : l0;
            outVoxelInfo[base + 6] = (b & 64) != 0 ? l1 : l0;
            outVoxelInfo[base + 7] = (b & 128) != 0 ? l1 : l0;
        }
        return true;
    }

    public BlockState[] paletteRef() {
        return this.palette;
    }

    public boolean isUniformCleanBase() {
        return this.palette.length == 1 && this.offHeapState.dirtyOverlay == null;
    }

    /**
     * Batch-applies solid non-ticking ore replacements on the single-writer region/worldgen thread,
     * resolving base voxels via precomputed {@code paletteReplacementIds} and avoiding per-voxel
     * {@code BlockState} indirection ({@code goldleaf-ADR-030}, {@code goldleaf-ADR-045}).
     *
     * @return number of voxels mutated
     */
    public int applyMappedOreBatch(
        final int[] pos12Buf,
        final int count,
        final int[] paletteReplacementIds,
        final java.util.function.IntUnaryOperator dirtyStateIdMapper
    ) {
        if (count <= 0) {
            return 0;
        }
        final int palLen = this.palette.length;
        final OffHeapDirtyOverlay initialOv = this.offHeapState.dirtyOverlay;
        if (this.exclusiveFlatMutable && initialOv == null && (this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            return applyMappedOreBatchExclusiveFlat(pos12Buf, count, paletteReplacementIds, dirtyStateIdMapper, palLen);
        }
        if (palLen == 1 && initialOv == null) {
            final int replId = paletteReplacementIds[0];
            if (replId < 0) {
                return 0;
            }
            final BlockState replState = this.stateById.apply(replId);
            if (count > OffHeapDirtyOverlay.LINEAR_CAP) {
                int cap = OffHeapDirtyOverlay.INITIAL_HASH_CAP;
                while ((count + 1) * 4 >= cap * 3 && cap < 4096) {
                    cap <<= 1;
                }
                final long byteSize = (long) cap << 3;
                final NativeOffHeapAllocator.@Nullable NativeBlock block = tryAcquireDirtyOverlayBlock(byteSize);
                final MemorySegment seg = block != null ? block.segment() : MemorySegment.ofArray(new long[cap]);
                if (block != null) {
                    seg.asSlice(0L, byteSize).fill((byte) 0);
                }
                final int mask = cap - 1;
                final long metaBits = packDirtyMetaBits(replId, replState);
                long oMask = 0L;
                long b0 = 0L;
                long b1 = 0L;
                long b2 = 0L;
                long b3 = 0L;
                int inserted = 0;
                for (int i = 0; i < count; i++) {
                    final int pos12 = pos12Buf[i] & 0xFFF;
                    final long key = (long) (pos12 + 1);
                    final long encoded = (key << DIRTY64_POS_SHIFT) | metaBits;
                    int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
                    while (true) {
                        final long cur = (long) SEG_LONG_LE_VH.get(seg, (long) slot << 3);
                        final long curKey = cur >>> DIRTY64_POS_SHIFT;
                        if (curKey == 0L) {
                            SEG_LONG_LE_VH.set(seg, (long) slot << 3, encoded);
                            inserted++;
                            oMask |= 1L << YZX_TO_OCTANT6[pos12];
                            final long bBits = OffHeapDirtyOverlay.bloomBitsForPos12(pos12);
                            switch ((pos12 >>> 10) & 3) {
                                case 0 -> b0 |= bBits;
                                case 1 -> b1 |= bBits;
                                case 2 -> b2 |= bBits;
                                default -> b3 |= bBits;
                            }
                            break;
                        }
                        if (curKey == key) {
                            SEG_LONG_LE_VH.set(seg, (long) slot << 3, encoded);
                            break;
                        }
                        slot = (slot + 1) & mask;
                    }
                }
                if (block != null) {
                    ensureOffHeapCleanerRegistered();
                }
                RELEASER_DIRTY_VH.setVolatile(
                    this.offHeapState,
                    new OffHeapDirtyOverlay(block, seg, cap, false, inserted, 1, oMask, b0, b1, b2, b3)
                );
                return inserted;
            }
            for (int i = 0; i < count; i++) {
                putDirty(pos12Buf[i] & 0xFFF, replId, replState);
            }
            return count;
        }
        // Pre-size hash overlay on clean multi-palette sections to eliminate 8 -> 32 -> 64 rehash cascades
        final long baseOctMask = this.octreeMask64;
        final int majReplId = paletteReplacementIds[0];
        if (initialOv == null && count > OffHeapDirtyOverlay.LINEAR_CAP) {
            int firstMatchIdx = -1;
            int firstReplId = -1;
            for (int i = 0; i < count; i++) {
                final int pos12 = pos12Buf[i] & 0xFFF;
                final int replId;
                if ((baseOctMask & (1L << YZX_TO_OCTANT6[pos12])) == 0L) {
                    replId = majReplId;
                } else {
                    final int ord = queryVoxelOrdinal(pos12);
                    replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
                }
                if (replId >= 0) {
                    firstMatchIdx = i;
                    firstReplId = replId;
                    break;
                }
            }
            if (firstMatchIdx < 0) {
                return 0;
            }
            final int remaining = count - firstMatchIdx;
            if (remaining > OffHeapDirtyOverlay.LINEAR_CAP) {
                int cap = OffHeapDirtyOverlay.INITIAL_HASH_CAP;
                while ((remaining + 1) * 4 >= cap * 3 && cap < 8192) {
                    cap <<= 1;
                }
                final long byteSize = (long) cap << 3;
                final NativeOffHeapAllocator.@Nullable NativeBlock block = tryAcquireDirtyOverlayBlock(byteSize);
                final MemorySegment seg = block != null ? block.segment() : MemorySegment.ofArray(new long[cap]);
                if (block != null) {
                    seg.asSlice(0L, byteSize).fill((byte) 0);
                }
                final int mask = cap - 1;
                int lastReplId = firstReplId;
                long lastMetaBits = packDirtyMetaBits(firstReplId, this.stateById.apply(firstReplId));
                long oMask = 0L;
                long b0 = 0L;
                long b1 = 0L;
                long b2 = 0L;
                long b3 = 0L;
                int inserted = 0;
                int mutated = 0;
                for (int i = firstMatchIdx; i < count; i++) {
                    final int pos12 = pos12Buf[i] & 0xFFF;
                    final long oBit = 1L << YZX_TO_OCTANT6[pos12];
                    final long key = (long) (pos12 + 1);
                    int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
                    long existing = 0L;
                    if ((oMask & oBit) != 0L) {
                        while (true) {
                            final long cur = (long) SEG_LONG_LE_VH.get(seg, (long) slot << 3);
                            final long curKey = cur >>> DIRTY64_POS_SHIFT;
                            if (curKey == 0L) {
                                break;
                            }
                            if (curKey == key) {
                                existing = cur;
                                break;
                            }
                            slot = (slot + 1) & mask;
                        }
                    } else {
                        while ((long) SEG_LONG_LE_VH.get(seg, (long) slot << 3) != 0L) {
                            slot = (slot + 1) & mask;
                        }
                    }
                    final int replId;
                    if (existing != 0L) {
                        replId = dirtyStateIdMapper.applyAsInt((int) existing);
                    } else if (i == firstMatchIdx) {
                        replId = firstReplId;
                    } else if ((baseOctMask & oBit) == 0L) {
                        replId = majReplId;
                    } else {
                        final int ord = queryVoxelOrdinal(pos12);
                        replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
                    }
                    if (replId >= 0) {
                        final long metaBits;
                        if (replId == lastReplId) {
                            metaBits = lastMetaBits;
                        } else {
                            lastReplId = replId;
                            lastMetaBits = packDirtyMetaBits(replId, this.stateById.apply(replId));
                            metaBits = lastMetaBits;
                        }
                        SEG_LONG_LE_VH.set(seg, (long) slot << 3, (key << DIRTY64_POS_SHIFT) | metaBits);
                        if (existing == 0L) {
                            inserted++;
                            oMask |= oBit;
                            final long bBits = OffHeapDirtyOverlay.bloomBitsForPos12(pos12);
                            switch ((pos12 >>> 10) & 3) {
                                case 0 -> b0 |= bBits;
                                case 1 -> b1 |= bBits;
                                case 2 -> b2 |= bBits;
                                default -> b3 |= bBits;
                            }
                        }
                        mutated++;
                    }
                }
                if (block != null) {
                    ensureOffHeapCleanerRegistered();
                }
                RELEASER_DIRTY_VH.setVolatile(
                    this.offHeapState,
                    new OffHeapDirtyOverlay(block, seg, cap, false, inserted, 1, oMask, b0, b1, b2, b3)
                );
                return mutated;
            }
            int mutated = 0;
            for (int i = firstMatchIdx; i < count; i++) {
                final int pos12 = pos12Buf[i] & 0xFFF;
                final long oBit = 1L << YZX_TO_OCTANT6[pos12];
                final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
                final int replId;
                if (ov != null && (ov.octantMask & oBit) != 0L) {
                    final long dirtyEntry = ov.lookupEntry(pos12);
                    if (dirtyEntry != 0L) {
                        replId = dirtyStateIdMapper.applyAsInt((int) dirtyEntry);
                    } else if ((baseOctMask & oBit) == 0L) {
                        replId = majReplId;
                    } else {
                        final int ord = queryVoxelOrdinal(pos12);
                        replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
                    }
                } else if (i == firstMatchIdx) {
                    replId = firstReplId;
                } else if ((baseOctMask & oBit) == 0L) {
                    replId = majReplId;
                } else {
                    final int ord = queryVoxelOrdinal(pos12);
                    replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
                }
                if (replId >= 0) {
                    putDirty(pos12, replId, this.stateById.apply(replId));
                    mutated++;
                }
            }
            return mutated;
        }
        int mutated = 0;
        for (int i = 0; i < count; i++) {
            final int pos12 = pos12Buf[i] & 0xFFF;
            final long oBit = 1L << YZX_TO_OCTANT6[pos12];
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            final int replId;
            if (ov != null && (ov.octantMask & oBit) != 0L) {
                final long dirtyEntry = ov.lookupEntry(pos12);
                if (dirtyEntry != 0L) {
                    replId = dirtyStateIdMapper.applyAsInt((int) dirtyEntry);
                } else if ((baseOctMask & oBit) == 0L) {
                    replId = majReplId;
                } else {
                    final int ord = queryVoxelOrdinal(pos12);
                    replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
                }
            } else if ((baseOctMask & oBit) == 0L) {
                replId = majReplId;
            } else {
                final int ord = queryVoxelOrdinal(pos12);
                replId = (ord >= 0 && ord < palLen) ? paletteReplacementIds[ord] : -1;
            }
            if (replId >= 0) {
                putDirty(pos12, replId, this.stateById.apply(replId));
                mutated++;
            }
        }
        return mutated;
    }

    /**
     * Returns a zero-copy {@link ByteBuffer} slice of this section's `.lca` payload.
     */
    public ByteBuffer sliceDirectPayloadBuffer() {
        final SlabSliceView view = this.sliceView;
        return view.slabBuf.slice(view.payloadOffset, this.payloadLength);
    }

    /**
     * Batch-applies an ordered sequence of worldgen ore-vein section runs onto this backing in one
     * pass ({@code goldleaf-ADR-053}, {@code goldleaf-ADR-045}). Pre-sizes (or single-jump grows)
     * the {@link OffHeapDirtyOverlay} once upfront for {@code existingCount + totalCandidates} so
     * multi-ore sections never suffer {@code 8 -> 16 -> 32 -> 64 -> 128} rehash cascades, while
     * evaluating every voxel strictly in vanilla vein order.
     *
     * @return number of voxels mutated
     */
    public int applyCoalescedOreRuns(
        final int[] pos12Flat,
        final int[] runOffsets,
        final int[] runLengths,
        final int[] runVeinIndices,
        final int runCount,
        final int totalCandidates,
        final int[][] veinPalReplIds,
        final java.util.function.IntBinaryOperator dirtyStateIdMapperByVein
    ) {
        if (runCount <= 0 || totalCandidates <= 0) {
            return 0;
        }
        final int palLen = this.palette.length;
        final OffHeapDirtyOverlay initialOv = this.offHeapState.dirtyOverlay;
        if (this.exclusiveFlatMutable && initialOv == null && (this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            return applyCoalescedOreRunsExclusiveFlat(
                pos12Flat, runOffsets, runLengths, runVeinIndices, runCount, veinPalReplIds, dirtyStateIdMapperByVein, palLen
            );
        }
        final int existingCount = initialOv != null ? initialOv.count : 0;
        final int upperBound = Math.min(SECTION_VOXELS, existingCount + totalCandidates);
        final long baseOctMask = this.octreeMask64;

        if (upperBound <= OffHeapDirtyOverlay.LINEAR_CAP) {
            int mutated = 0;
            for (int r = 0; r < runCount; r++) {
                final int off = runOffsets[r];
                final int end = off + runLengths[r];
                final int veinIdx = runVeinIndices[r];
                final int[] palRepl = veinPalReplIds[veinIdx];
                final int majRepl = palRepl[0];
                for (int k = off; k < end; k++) {
                    final int pos12 = pos12Flat[k] & 0xFFF;
                    final long oBit = 1L << YZX_TO_OCTANT6[pos12];
                    final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
                    final int replId;
                    if (ov != null && (ov.octantMask & oBit) != 0L) {
                        final long dirtyEntry = ov.lookupEntry(pos12);
                        if (dirtyEntry != 0L) {
                            replId = dirtyStateIdMapperByVein.applyAsInt(veinIdx, (int) dirtyEntry);
                        } else if ((baseOctMask & oBit) == 0L) {
                            replId = majRepl;
                        } else {
                            final int ord = queryVoxelOrdinal(pos12);
                            replId = (ord >= 0 && ord < palLen) ? palRepl[ord] : -1;
                        }
                    } else if ((baseOctMask & oBit) == 0L) {
                        replId = majRepl;
                    } else {
                        final int ord = queryVoxelOrdinal(pos12);
                        replId = (ord >= 0 && ord < palLen) ? palRepl[ord] : -1;
                    }
                    if (replId >= 0) {
                        putDirty(pos12, replId, this.stateById.apply(replId));
                        mutated++;
                    }
                }
            }
            return mutated;
        }

        // Fast path: existing unfrozen hash overlay already has enough headroom for all candidates in-place.
        if (initialOv != null && !initialOv.linear && (upperBound + 1) * 4 < initialOv.slotCap * 3) {
            final long frozen = (long) OVERLAY_FROZEN_EPOCH_VH.getAcquire(initialOv);
            if (frozen == 0L || frozen < QsbrReclaimer.cachedSafeEpoch()) {
                if (frozen != 0L) {
                    OVERLAY_FROZEN_EPOCH_VH.setRelease(initialOv, 0L);
                }
                final MemorySegment seg = initialOv.segment;
                final int mask = initialOv.slotCap - 1;
                int inserted = initialOv.count;
                long oMask = initialOv.octantMask;
                long nb0 = 0L;
                long nb1 = 0L;
                long nb2 = 0L;
                long nb3 = 0L;
                int lastReplId = -1;
                long lastMetaBits = 0L;
                int mutated = 0;
                for (int r = 0; r < runCount; r++) {
                    final int off = runOffsets[r];
                    final int end = off + runLengths[r];
                    final int veinIdx = runVeinIndices[r];
                    final int[] palRepl = veinPalReplIds[veinIdx];
                    final int majRepl = palRepl[0];
                    for (int k = off; k < end; k++) {
                        final int pos12 = pos12Flat[k] & 0xFFF;
                        final long oBit = 1L << YZX_TO_OCTANT6[pos12];
                        final long key = (long) (pos12 + 1);
                        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
                        long existing = 0L;
                        if ((oMask & oBit) != 0L) {
                            while (true) {
                                final long cur = (long) SEG_LONG_LE_VH.get(seg, (long) slot << 3);
                                final long curKey = cur >>> DIRTY64_POS_SHIFT;
                                if (curKey == 0L) {
                                    break;
                                }
                                if (curKey == key) {
                                    existing = cur;
                                    break;
                                }
                                slot = (slot + 1) & mask;
                            }
                        } else {
                            while ((long) SEG_LONG_LE_VH.get(seg, (long) slot << 3) != 0L) {
                                slot = (slot + 1) & mask;
                            }
                        }
                        final int replId;
                        if (existing != 0L) {
                            replId = dirtyStateIdMapperByVein.applyAsInt(veinIdx, (int) existing);
                        } else if ((baseOctMask & oBit) == 0L) {
                            replId = majRepl;
                        } else {
                            final int ord = queryVoxelOrdinal(pos12);
                            replId = (ord >= 0 && ord < palLen) ? palRepl[ord] : -1;
                        }
                        if (replId >= 0) {
                            final long metaBits;
                            if (replId == lastReplId) {
                                metaBits = lastMetaBits;
                            } else {
                                lastReplId = replId;
                                lastMetaBits = packDirtyMetaBits(replId, this.stateById.apply(replId));
                                metaBits = lastMetaBits;
                            }
                            SEG_LONG_LE_VH.setRelease(seg, (long) slot << 3, (key << DIRTY64_POS_SHIFT) | metaBits);
                            if (existing == 0L) {
                                inserted++;
                                oMask |= oBit;
                                final long bBits = OffHeapDirtyOverlay.bloomBitsForPos12(pos12);
                                switch ((pos12 >>> 10) & 3) {
                                    case 0 -> nb0 |= bBits;
                                    case 1 -> nb1 |= bBits;
                                    case 2 -> nb2 |= bBits;
                                    default -> nb3 |= bBits;
                                }
                            }
                            mutated++;
                        }
                    }
                }
                if (mutated > 0) {
                    if (inserted != initialOv.count) {
                        OVERLAY_COUNT_VH.setRelease(initialOv, inserted);
                    }
                    initialOv.markBloomWordsRelease(nb0, nb1, nb2, nb3);
                    if (oMask != initialOv.octantMask) {
                        initialOv.octantMask = oMask; // NOSONAR java:S3078 single-writer confined to worldgen/region thread
                    }
                    initialOv.version = initialOv.version + 1; // NOSONAR java:S3078 single-writer confined to worldgen/region thread
                }
                return mutated;
            }
        }

        // Single-jump allocation/growth: verify at least one match exists before acquiring a block.
        int firstRun = -1;
        int firstIdx = -1;
        int firstReplId = -1;
        outerFind:
        for (int r = 0; r < runCount; r++) {
            final int off = runOffsets[r];
            final int end = off + runLengths[r];
            final int veinIdx = runVeinIndices[r];
            final int[] palRepl = veinPalReplIds[veinIdx];
            final int majRepl = palRepl[0];
            for (int k = off; k < end; k++) {
                final int pos12 = pos12Flat[k] & 0xFFF;
                final long oBit = 1L << YZX_TO_OCTANT6[pos12];
                final int replId;
                if (initialOv != null && (initialOv.octantMask & oBit) != 0L) {
                    final long dirtyEntry = initialOv.lookupEntry(pos12);
                    if (dirtyEntry != 0L) {
                        replId = dirtyStateIdMapperByVein.applyAsInt(veinIdx, (int) dirtyEntry);
                    } else if ((baseOctMask & oBit) == 0L) {
                        replId = majRepl;
                    } else {
                        final int ord = queryVoxelOrdinal(pos12);
                        replId = (ord >= 0 && ord < palLen) ? palRepl[ord] : -1;
                    }
                } else if ((baseOctMask & oBit) == 0L) {
                    replId = majRepl;
                } else {
                    final int ord = queryVoxelOrdinal(pos12);
                    replId = (ord >= 0 && ord < palLen) ? palRepl[ord] : -1;
                }
                if (replId >= 0) {
                    firstRun = r;
                    firstIdx = k;
                    firstReplId = replId;
                    break outerFind;
                }
            }
        }
        if (firstRun < 0) {
            return 0;
        }

        int cap = OffHeapDirtyOverlay.INITIAL_HASH_CAP;
        while ((upperBound + 1) * 4 >= cap * 3 && cap < 8192) {
            cap <<= 1;
        }
        final long byteSize = (long) cap << 3;
        final NativeOffHeapAllocator.@Nullable NativeBlock block = tryAcquireDirtyOverlayBlock(byteSize);
        final MemorySegment seg = block != null ? block.segment() : MemorySegment.ofArray(new long[cap]);
        if (block != null) {
            seg.asSlice(0L, byteSize).fill((byte) 0);
        }
        final int mask = cap - 1;
        int inserted = 0;
        long oMask = 0L;
        long b0 = 0L;
        long b1 = 0L;
        long b2 = 0L;
        long b3 = 0L;
        int nextVersion = 1;
        if (initialOv != null) {
            final MemorySegment oldSeg = initialOv.segment;
            final int oldCount = initialOv.count;
            final int oldLimit = initialOv.linear ? Math.min(oldCount, initialOv.slotCap) : initialOv.slotCap;
            for (int i = 0; i < oldLimit; i++) {
                final long entry = (long) SEG_LONG_LE_VH.get(oldSeg, (long) i << 3);
                if ((entry >>> DIRTY64_POS_SHIFT) != 0L) {
                    insertHashEntry64(seg, mask, entry);
                }
            }
            inserted = oldCount;
            oMask = initialOv.octantMask;
            b0 = initialOv.bloom0;
            b1 = initialOv.bloom1;
            b2 = initialOv.bloom2;
            b3 = initialOv.bloom3;
            nextVersion = initialOv.version + 1;
        }

        int lastReplId = firstReplId;
        long lastMetaBits = packDirtyMetaBits(firstReplId, this.stateById.apply(firstReplId));
        int mutated = 0;
        for (int r = firstRun; r < runCount; r++) {
            final int off = (r == firstRun) ? firstIdx : runOffsets[r];
            final int end = runOffsets[r] + runLengths[r];
            final int veinIdx = runVeinIndices[r];
            final int[] palRepl = veinPalReplIds[veinIdx];
            final int majRepl = palRepl[0];
            for (int k = off; k < end; k++) {
                final int pos12 = pos12Flat[k] & 0xFFF;
                final long oBit = 1L << YZX_TO_OCTANT6[pos12];
                final long key = (long) (pos12 + 1);
                int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
                long existing = 0L;
                if ((oMask & oBit) != 0L) {
                    while (true) {
                        final long cur = (long) SEG_LONG_LE_VH.get(seg, (long) slot << 3);
                        final long curKey = cur >>> DIRTY64_POS_SHIFT;
                        if (curKey == 0L) {
                            break;
                        }
                        if (curKey == key) {
                            existing = cur;
                            break;
                        }
                        slot = (slot + 1) & mask;
                    }
                } else {
                    while ((long) SEG_LONG_LE_VH.get(seg, (long) slot << 3) != 0L) {
                        slot = (slot + 1) & mask;
                    }
                }
                final int replId;
                if (existing != 0L) {
                    replId = dirtyStateIdMapperByVein.applyAsInt(veinIdx, (int) existing);
                } else if (r == firstRun && k == firstIdx) {
                    replId = firstReplId;
                } else if ((baseOctMask & oBit) == 0L) {
                    replId = majRepl;
                } else {
                    final int ord = queryVoxelOrdinal(pos12);
                    replId = (ord >= 0 && ord < palLen) ? palRepl[ord] : -1;
                }
                if (replId >= 0) {
                    final long metaBits;
                    if (replId == lastReplId) {
                        metaBits = lastMetaBits;
                    } else {
                        lastReplId = replId;
                        lastMetaBits = packDirtyMetaBits(replId, this.stateById.apply(replId));
                        metaBits = lastMetaBits;
                    }
                    SEG_LONG_LE_VH.set(seg, (long) slot << 3, (key << DIRTY64_POS_SHIFT) | metaBits);
                    if (existing == 0L) {
                        inserted++;
                        oMask |= oBit;
                        final long bBits = OffHeapDirtyOverlay.bloomBitsForPos12(pos12);
                        switch ((pos12 >>> 10) & 3) {
                            case 0 -> b0 |= bBits;
                            case 1 -> b1 |= bBits;
                            case 2 -> b2 |= bBits;
                            default -> b3 |= bBits;
                        }
                    }
                    mutated++;
                }
            }
        }
        if (block != null) {
            ensureOffHeapCleanerRegistered();
        }
        RELEASER_DIRTY_VH.setVolatile(
            this.offHeapState,
            new OffHeapDirtyOverlay(block, seg, cap, false, inserted, nextVersion, oMask, b0, b1, b2, b3)
        );
        if (initialOv != null && initialOv.block != null) {
            QsbrReclaimer.retire(initialOv.block, DIRTY_OVERLAY_POOL);
        }
        return mutated;
    }

    /**
     * Returns {@code true} if this off-heap slice's wire layout is strictly compatible with
     * on-disk {@code .lca} CBIT T6b validation for zero-copy gather-writes.
     *
     * <p>Active in-memory C11 {@code BLOCK_MODE_FLAT_BITPACK} slabs pad {@code flatBits} to
     * power-of-2 widths ({@code 1, 2, 4, 8, 12}) for branchless SIMD reads, whereas the on-disk
     * {@code .lca} format requires exact {@code ceilLog2(paletteLen)}. When padded, callers fall
     * back cleanly to {@link #toMaterializedLcaSection()} ({@code goldleaf-ADR-040}, {@code S-004}).</p>
     */
    public boolean isFlatBitpack() {
        return (this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK;
    }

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
     * Emits a zero-copy {@link LcaBlockSection.DirectSectionRef} for ordered vectored
     * {@code FileChannel.write(ByteBuffer[])} gather writes ({@code goldleaf-ADR-030}). Performs
     * zero {@code byte[]} allocations or copies.
     */
    public LcaBlockSection.DirectSectionRef toDirectSectionRef() {
        recomputeFlatOctreeMask64IfDirty();
        final SlabSliceView view = this.sliceView;
        return new LcaBlockSection.DirectSectionRef(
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
     * {@link LcaBlockSection.DirectSectionRef} and return {@code true}.
     */
    public boolean tryPinForGatherWrite() {
        synchronized (this.gatherPinEvacLock) {
            if (this.leaseReleased.get()) {
                return false;
            }
            this.exclusiveFlatMutable = false;
            this.protoChunkPromoEligible = false;
            recomputeFlatOctreeMask64IfDirty();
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
            // Single volatile capture on owning region TickThread binds C11 directly to the live
            // 8-byte pooled OffHeapDirtyOverlay under QSBR with zero mirror copy (goldleaf-ADR-045).
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            final int ovCount = ov != null ? (int) OVERLAY_COUNT_VH.getAcquire(ov) : 0;
            if (aux.uniformFlags4 >= 0 && ovCount == 0) {
                outView.payloadAddr = 0L;
                outView.paletteFlagsAddr = 0L;
                outView.dirtyEntriesAddr = 0L;
                outView.dirtyCount = 0;
                outView.dirtySlotCap = 0;
                outView.dirtyIsLinear = 0;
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
            outView.dirtyCount = ovCount;
            if (ov != null && ovCount > 0) {
                if (!ov.segment.isNative()) {
                    return false;
                }
                outView.dirtyEntriesAddr = ov.segment.address();
                outView.dirtySlotCap = ov.linear ? Math.min(ovCount, ov.slotCap) : ov.slotCap;
                outView.dirtyIsLinear = ov.linear ? (byte) 1 : (byte) 0;
            } else {
                outView.dirtyEntriesAddr = 0L;
                outView.dirtySlotCap = 0;
                outView.dirtyIsLinear = 0;
            }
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
        NativeVoxelAuxHolder aux = this.offHeapState.nativeVoxelAux;
        if (aux != null) {
            return aux;
        }
        synchronized (this.nativeAuxLock) {
            aux = this.offHeapState.nativeVoxelAux;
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
            final long paletteIdsByteOffset = deltaRoaringMode
                ? (DELTA_ROARING_AUX_HEADER_BYTES + (long) diffCount * 4L)
                : 256L;
            final long blockBytes = paletteIdsByteOffset + (long) palLen * 4L;
            final NativeOffHeapAllocator.@Nullable NativeBlock lut =
                NativeOffHeapAllocator.tryAllocateZeroed(blockBytes, 64L, false);
            if (lut == null) {
                return null;
            }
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
            for (int i = 0; i < palLen; i++) {
                seg.set(INT_LE, paletteIdsByteOffset + (long) i * 4L, this.paletteRuntimeIds[i]);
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
            aux = new NativeVoxelAuxHolder(lut, paletteIdsByteOffset, summary, uniformFlags4);
            ensureOffHeapCleanerRegistered();
            RELEASER_AUX_VH.setVolatile(this.offHeapState, aux);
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
        recomputeFlatOctreeMask64IfDirty();
        return this.octreeMask64;
    }

    /**
     * Returns the 64-bit {@code YZX_TO_OCTANT6} mask of {@code 4x4x4} octants that currently have
     * at least one entry in the sparse dirty overlay, or {@code 0L} when clean.
     */
    public long dirtyOctantMask64() {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        return ov != null ? ov.octantMask : 0L;
    }

    @Override
    public long nonUniformOctantMask64() {
        return octreeMask64() | dirtyOctantMask64();
    }

    @Override
    public @Nullable BlockState uniformStateInBox(
        final int minLx,
        final int maxLx,
        final int minLy,
        final int maxLy,
        final int minLz,
        final int maxLz
    ) {
        final long boxMask = octantBoxMask64(minLx, maxLx, minLy, maxLy, minLz, maxLz);
        if (boxMask == 0L) {
            return null;
        }
        return (boxMask & nonUniformOctantMask64()) == 0L ? this.palette[0] : null;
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
     * Materializes an {@link LcaBlockSection} wrapper on demand for {@code anvil-api:1.0.0}
     * disk serialization ({@code writeFreshChunkDirect}) by slicing only the compact Mode A
     * payload bytes (zero voxel decompression or re-encoding).
     */
    public @Nullable LcaBlockSection toMaterializedLcaSection() {
        return toMaterializedLcaSection(null);
    }

    public @Nullable LcaBlockSection toMaterializedLcaSection(
        final LcaBlockSection.@Nullable EncodeScratch encodeScratch
    ) {
        TOTAL_MATERIALIZED_COPIES.incrementAndGet();
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final BackingScratch ws = acquireBackingScratch();
            try {
                materializeOrdinals(ws.voxels);
                return LcaBlockSection.encodeFromPrePalettedOrdinals(ws.voxels, this.paletteRuntimeIds, encodeScratch);
            } finally {
                releaseBackingScratch(ws);
            }
        }
        final SlabSliceView view = this.sliceView;
        final byte[] compactCopy = new byte[this.payloadLength];
        view.slabBuf.get(view.payloadOffset, compactCopy, 0, this.payloadLength);
        return LcaBlockSection.fromPreEncodedDeltaRoaring(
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
     * {@link LcaBlockSection}.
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
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov == null) {
                return new int[0];
            }
            final int count = (int) OVERLAY_COUNT_VH.getAcquire(ov);
            if (count <= 0) {
                return new int[0];
            }
            final MemorySegment seg = ov.segment;
            final int limit = ov.linear ? Math.min(count, ov.slotCap) : ov.slotCap;
            final int[] out = new int[count];
            int n = 0;
            for (int i = 0; i < limit; i++) {
                final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) i << 3);
                final int key = (int) (entry >>> DIRTY64_POS_SHIFT);
                if (key != 0) {
                    if (n == out.length) {
                        return Arrays.copyOf(out, n);
                    }
                    final int stateId = (int) entry;
                    out[n++] = (key << 19) | (stateId & LCAS_WIRE_STATE_ID_MASK);
                }
            }
            return n == out.length ? out : Arrays.copyOf(out, n);
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
    }

    /**
     * Unpacks all 4,096 runtime block-state IDs (including any active dirty overlay entries)
     * into caller-owned {@code dst4096} with zero heap allocations ({@code goldleaf-ADR-045},
     * {@code S-004}).
     */
    public void unpackRuntimeVoxelsInto(final int[] dst4096) {
        if (!materializeDirtyMergedVoxelsInto(dst4096)) {
            materializeRuntimeVoxelsInto(null, dst4096);
        }
    }

    /**
     * Lock-free, torn-free snapshot of base voxels merged with the active {@link OffHeapDirtyOverlay}
     * into caller-owned {@code dst4096} ({@code goldleaf-ADR-045} ZCR-03, {@code S-004}, {@code S-005}).
     *
     * <p>Pins the thread in QSBR, stamps {@code frozenEpoch} via CAS so concurrent writers CoW-clone
     * instead of mutating in place, and re-verifies overlay identity/version/count before returning.
     * Returns {@code false} if no dirty entries exist.</p>
     */
    boolean materializeDirtyMergedVoxelsInto(final int[] dst4096) {
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            while (true) {
                final OffHeapDirtyOverlay ov0 =
                    (OffHeapDirtyOverlay) RELEASER_DIRTY_VH.getVolatile(this.offHeapState);
                if (ov0 == null) {
                    return false;
                }
                final int c0 = (int) OVERLAY_COUNT_VH.getAcquire(ov0);
                if (c0 == 0) {
                    return false;
                }
                final int v0 = ov0.version;
                stampOverlayFrozenEpochCas(ov0, QsbrReclaimer.currentEpoch());
                if (RELEASER_DIRTY_VH.getVolatile(this.offHeapState) != ov0
                    || ov0.version != v0
                    || (int) OVERLAY_COUNT_VH.getAcquire(ov0) != c0) {
                    continue;
                }
                materializeRuntimeVoxelsInto(ov0, dst4096);
                if (RELEASER_DIRTY_VH.getVolatile(this.offHeapState) == ov0
                    && ov0.version == v0
                    && (int) OVERLAY_COUNT_VH.getAcquire(ov0) == c0) {
                    return true;
                }
            }
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
    }

    int @Nullable [] snapshotDirtyMergedVoxels() {
        final int[] dst = new int[SECTION_VOXELS];
        return materializeDirtyMergedVoxelsInto(dst) ? dst : null;
    }

    public @Nullable OffHeapCompactionResult promoteToOffHeapFlatBitPack(
        final GoldLeafActivePinnedArena arena
    ) {
        final BackingScratch ws = acquireBackingScratch();
        try {
            if (!materializeDirtyMergedVoxelsInto(ws.voxels)) {
                materializeRuntimeVoxelsInto(null, ws.voxels);
            }
            return encodeFlatBitPackToActiveSlabWithScratch(
                ws.voxels,
                arena,
                this.stateById,
                this.idByState,
                this.worldId,
                ws
            );
        } finally {
            releaseBackingScratch(ws);
        }
    }

    public @Nullable OffHeapCompactionResult compactDirtyToOffHeapSlabOffThread(
        final GoldLeafActivePinnedArena arena
    ) {
        final BackingScratch ws = acquireBackingScratch();
        try {
            if (!materializeDirtyMergedVoxelsInto(ws.voxels)) {
                return null;
            }
            return encodeFlatBitPackToActiveSlabWithScratch(
                ws.voxels,
                arena,
                this.stateById,
                this.idByState,
                this.worldId,
                ws
            );
        } finally {
            releaseBackingScratch(ws);
        }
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
        final BackingScratch ws = acquireBackingScratch();
        try {
            return encodeFlatBitPackToActiveSlabWithScratch(
                runtimeVoxels4096, arena, stateById, idByState, worldId, ws
            );
        } finally {
            releaseBackingScratch(ws);
        }
    }

    private static @Nullable OffHeapCompactionResult encodeFlatBitPackToActiveSlabWithScratch(
        final int[] runtimeVoxels4096,
        final GoldLeafActivePinnedArena arena,
        final IntFunction<BlockState> stateById,
        final ToIntFunction<BlockState> idByState,
        final @Nullable String worldId,
        final BackingScratch ws
    ) {
        if (runtimeVoxels4096 == null || runtimeVoxels4096.length != SECTION_VOXELS || arena == null) {
            return null;
        }
        final int firstId = runtimeVoxels4096[0];
        boolean allUniform = true;
        for (int i = 1; i < SECTION_VOXELS; i++) {
            if (runtimeVoxels4096[i] != firstId) {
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

        // Build compact distinct palette + 4,096 YZX ordinals using reusable epoch-stamped BackingScratch
        final int[] ordinals = ws.ordinals;
        int[] palIds = ws.palIds;
        int palLen = 0;
        int hashEpoch = ws.nextHashEpoch();
        int[] hashKeys = ws.hashKeys;
        int[] hashVals = ws.hashVals;
        int[] hashGen = ws.hashGen;
        int hashMask = hashKeys.length - 1;

        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int id = runtimeVoxels4096[i];
            int slot = (id * 0x9E3779B9) & hashMask;
            int ord = -1;
            while (true) {
                if (hashGen[slot] == hashEpoch) {
                    if (hashKeys[slot] == id) {
                        ord = hashVals[slot];
                        break;
                    }
                    slot = (slot + 1) & hashMask;
                } else {
                    ord = palLen++;
                    if (ord == palIds.length) {
                        ws.ensurePalCapacity(ord + 1);
                        palIds = ws.palIds;
                    }
                    palIds[ord] = id;
                    hashGen[slot] = hashEpoch;
                    hashKeys[slot] = id;
                    hashVals[slot] = ord;
                    if (palLen * 2 >= hashKeys.length) {
                        hashEpoch = ws.growHash(palLen);
                        hashKeys = ws.hashKeys;
                        hashVals = ws.hashVals;
                        hashGen = ws.hashGen;
                        hashMask = hashKeys.length - 1;
                    }
                    break;
                }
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
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, requiredBytes);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            final long[] octreeOut = ws.octreeOut;
            octreeOut[0] = 0L;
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
            final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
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

    /**
     * Activates a 2-bit ({@code 1,024 B}) GPU terrain writeback section directly into an off-heap
     * {@link GoldLeafActivePinnedArena.ActiveSlab} with zero Java-heap {@code byte[]} allocations
     * ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code S-002}, {@code S-004}).
     *
     * @return unified off-heap backing, or {@code null} fail-closed if inputs are invalid or
     *         {@code arena} is over its off-heap budget
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromPacked2BitWordsToActiveSlab(
        final int[] words256,
        final BlockState[] palette,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (words256 == null || words256.length != 256
            || palette == null || palette.length < 2 || palette.length > 4
            || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final int[] runtimeIds = resolvePaletteRuntimeIds(palette);
        if (runtimeIds == null) {
            return null;
        }
        final int requiredBytes = 1024;
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, requiredBytes);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            final MemorySegment dstSeg = MemorySegment.ofBuffer(slabBuf);
            long octreeMask = 0L;
            for (int w = 0; w < 256; w++) {
                final int word = words256[w];
                dstSeg.set(INT_LE, (long) payloadOffset + ((long) w << 2), word);
                if (word != 0) {
                    final int yzBase = w << 4;
                    int rem = word;
                    for (int lx = 0; lx < 16 && rem != 0; lx++, rem >>>= 2) {
                        if ((rem & 3) != 0) {
                            octreeMask |= 1L << YZX_TO_OCTANT6[yzBase | lx];
                        }
                    }
                }
            }
            slab.commitBytes(requiredBytes);
            final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
                slab,
                slabBuf,
                payloadOffset,
                requiredBytes,
                CURVE_YZX,
                BLOCK_MODE_FLAT_BITPACK,
                2,
                octreeMask,
                palette.clone(),
                runtimeIds,
                EMPTY_SHORTS,
                null,
                resolveConfiguredHotPromoteThreshold(),
                Block::stateById,
                Block::getId,
                worldId
            );
            slab.registerEvacuableBacking(backing);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    /**
     * Activates a 4-bit ({@code 2,048 B}) GPU surface writeback section directly into an off-heap
     * {@link GoldLeafActivePinnedArena.ActiveSlab} with zero Java-heap {@code byte[]} allocations
     * ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code S-002}, {@code S-004}).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromPacked4BitLongsToActiveSlab(
        final long[] longs256,
        final BlockState[] palette,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (longs256 == null || longs256.length != 256
            || palette == null || palette.length < 2 || palette.length > 16
            || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final int[] runtimeIds = resolvePaletteRuntimeIds(palette);
        if (runtimeIds == null) {
            return null;
        }
        final int requiredBytes = 2048;
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, requiredBytes);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            final MemorySegment dstSeg = MemorySegment.ofBuffer(slabBuf);
            long octreeMask = 0L;
            for (int w = 0; w < 256; w++) {
                final long word = longs256[w];
                dstSeg.set(LONG_LE, (long) payloadOffset + ((long) w << 3), word);
                if (word != 0L) {
                    final int yzBase = w << 4;
                    long rem = word;
                    for (int lx = 0; lx < 16 && rem != 0L; lx++, rem >>>= 4) {
                        if ((rem & 0xFL) != 0L) {
                            octreeMask |= 1L << YZX_TO_OCTANT6[yzBase | lx];
                        }
                    }
                }
            }
            slab.commitBytes(requiredBytes);
            final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
                slab,
                slabBuf,
                payloadOffset,
                requiredBytes,
                CURVE_YZX,
                BLOCK_MODE_FLAT_BITPACK,
                4,
                octreeMask,
                palette.clone(),
                runtimeIds,
                EMPTY_SHORTS,
                null,
                resolveConfiguredHotPromoteThreshold(),
                Block::stateById,
                Block::getId,
                worldId
            );
            slab.registerEvacuableBacking(backing);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    /**
     * Copies a GPU-packed {@code BLOCK_MODE_FLAT_BITPACK} slice from {@code srcBuf} directly into
     * an off-heap {@link GoldLeafActivePinnedArena.ActiveSlab} with zero Java-heap {@code byte[]}
     * allocations ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code S-002}, {@code S-004}).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromOffHeapFlatBufferToActiveSlab(
        final ByteBuffer srcBuf,
        final int srcOffset,
        final int flatBits,
        final BlockState[] palette,
        final long octreeOccupancyMask64,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        return fromOffHeapFlatBufferToActiveSlab(
            srcBuf,
            srcOffset,
            flatBits,
            palette,
            octreeOccupancyMask64 >= 0L,
            octreeOccupancyMask64,
            worldId,
            arena
        );
    }

    /**
     * Copies a {@code BLOCK_MODE_FLAT_BITPACK} slice from {@code srcBuf} directly into an
     * unpinned ({@code deviceIndex = -1}) off-heap {@link GoldLeafActivePinnedArena.ActiveSlab}
     * with an explicit {@code hasOctreeOccupancyMask} flag so full 64-bit masks with bit 63 set
     * never trigger a redundant 4,096-voxel rescan ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code S-001}, {@code S-002}).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromOffHeapFlatBufferToActiveSlab(
        final ByteBuffer srcBuf,
        final int srcOffset,
        final int flatBits,
        final BlockState[] palette,
        final boolean hasOctreeOccupancyMask,
        final long octreeOccupancyMask64,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (srcBuf == null || palette == null || palette.length < 2
            || flatBits < 1 || flatBits > 12
            || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final int requiredBytes = (SECTION_VOXELS * flatBits + 7) >>> 3;
        if (srcOffset < 0 || srcOffset + requiredBytes > srcBuf.capacity()) {
            return null;
        }
        final int[] runtimeIds = resolvePaletteRuntimeIds(palette);
        if (runtimeIds == null) {
            return null;
        }
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, requiredBytes);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            MemorySegment.copy(
                MemorySegment.ofBuffer(srcBuf),
                srcOffset,
                MemorySegment.ofBuffer(slabBuf),
                payloadOffset,
                requiredBytes
            );
            final long octreeMask = hasOctreeOccupancyMask
                ? octreeOccupancyMask64
                : computeFlatBitpackOctreeMask(slabBuf, payloadOffset, requiredBytes, flatBits);
            slab.commitBytes(requiredBytes);
            final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
                slab,
                slabBuf,
                payloadOffset,
                requiredBytes,
                CURVE_YZX,
                BLOCK_MODE_FLAT_BITPACK,
                flatBits,
                octreeMask,
                palette.clone(),
                runtimeIds,
                EMPTY_SHORTS,
                null,
                resolveConfiguredHotPromoteThreshold(),
                Block::stateById,
                Block::getId,
                worldId
            );
            slab.registerEvacuableBacking(backing);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    /**
     * Allocates a fresh off-heap {@code BLOCK_MODE_FLAT_BITPACK} slice inside {@code arena}
     * initialized to {@code uniformState} with voxel {@code pos12} set to {@code newState},
     * keeping uniform/air sections off-heap on first mutation ({@code goldleaf-ADR-045}, {@code S-004}).
     *
     * <p>Unpublished {@code ProtoChunk} sections ({@code exclusiveMutable = true}) allocate a
     * 4-bit (2 KiB) exclusive in-place writable slice so {@code FEATURES} can add up to 16 states
     * with {@code dirtyOverlay == null}; published {@code LevelChunk} sections allocate a tight
     * sealed 1-bit (512 B) slice.</p>
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromUniformToActiveSlab(
        final BlockState uniformState,
        final BlockState newState,
        final int pos12,
        final boolean exclusiveMutable,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (uniformState == null || newState == null || uniformState == newState
            || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final int idx = pos12 & 0xFFF;
        final int bits = exclusiveMutable ? 4 : 1;
        final int requiredBytes = (SECTION_VOXELS * bits) >>> 3;
        final BlockState[] pal = new BlockState[] { uniformState, newState };
        final int[] runtimeIds = resolvePaletteRuntimeIds(pal);
        if (runtimeIds == null) {
            return null;
        }
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, requiredBytes);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            MemorySegment.ofBuffer(slabBuf).asSlice(payloadOffset, requiredBytes).fill((byte) 0);
            if (bits == 4) {
                final int bOff = payloadOffset + (idx >>> 1);
                slabBuf.put(bOff, (byte) ((idx & 1) == 0 ? 1 : 0x10));
            } else {
                final int bOff = payloadOffset + (idx >>> 3);
                slabBuf.put(bOff, (byte) (1 << (idx & 7)));
            }
            final long octreeMask = 1L << YZX_TO_OCTANT6[idx];
            slab.commitBytes(requiredBytes);
            final GoldLeafOffHeapBlockSectionBacking backing = new GoldLeafOffHeapBlockSectionBacking(
                slab,
                slabBuf,
                payloadOffset,
                requiredBytes,
                CURVE_YZX,
                BLOCK_MODE_FLAT_BITPACK,
                bits,
                octreeMask,
                pal,
                runtimeIds,
                EMPTY_SHORTS,
                null,
                resolveConfiguredHotPromoteThreshold(),
                Block::stateById,
                Block::getId,
                worldId
            );
            if (exclusiveMutable) {
                backing.markExclusiveFlatMutable();
            }
            slab.registerEvacuableBacking(backing);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    /**
     * Marks this unpublished {@code ProtoChunk} flat-bitpack backing as single-writer in-place
     * mutable until {@link #sealExclusiveFlatMutable()} or any snapshot/wire/gather escape.
     */
    public void markExclusiveFlatMutable() {
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK && !this.leaseReleased.get()) {
            this.exclusiveFlatMutable = true;
            this.protoChunkPromoEligible = true;
        }
    }

    /**
     * Marks this unpublished {@code ProtoChunk} compressed Delta-Roaring backing eligible for
     * synchronous off-heap promotion to an exclusive flat slice on heavy decoration writes.
     */
    public void markProtoChunkPromoEligible() {
        if (!this.leaseReleased.get()) {
            this.protoChunkPromoEligible = true;
        }
    }

    public boolean isExclusiveFlatMutable() {
        return this.exclusiveFlatMutable;
    }

    public boolean isProtoChunkPromoEligible() {
        return this.protoChunkPromoEligible;
    }

    /**
     * Copies an encoded `.lca` section payload directly from {@link LcaBlockSection.EncodedPayloadResult}
     * into an unpinned ({@code deviceIndex = -1}) off-heap
     * {@link GoldLeafActivePinnedArena.ActiveSlab} and validates/activates it as a strictly
     * immutable backing with zero intermediate {@link LcaBlockSection} or frame {@code byte[]}
     * allocations ({@code goldleaf-ADR-045}, {@code S-002}, {@code S-004}).
     */
    @SuppressWarnings("java:S2583") // Block.stateById() is @NullMarked but returns null for invalid/corrupt runtime IDs
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromEncodedPayloadToActiveSlab(
        final LcaBlockSection.EncodedPayloadResult encoded,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (encoded == null || encoded.payloadBuf == null || encoded.payloadLength <= 0
            || encoded.payloadOffset < 0
            || encoded.payloadOffset + encoded.payloadLength > encoded.payloadBuf.length
            || encoded.paletteRuntimeIds == null || encoded.paletteRuntimeIds.length < 2
            || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final int[] runtimeIds = encoded.paletteRuntimeIds;
        final BlockState[] palette = new BlockState[runtimeIds.length];
        for (int i = 0; i < runtimeIds.length; i++) {
            final BlockState st = Block.stateById(runtimeIds[i]);
            if (st == null) {
                return null;
            }
            palette[i] = st;
        }
        final int payloadLen = encoded.payloadLength;
        final int blockMode = encoded.blockMode & 3;
        if (blockMode == BLOCK_MODE_FLAT_BITPACK && (encoded.curveId & 3) != CURVE_YZX) {
            return null;
        }
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, payloadLen);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            MemorySegment.copy(
                encoded.payloadBuf,
                encoded.payloadOffset,
                MemorySegment.ofBuffer(slabBuf),
                ValueLayout.JAVA_BYTE,
                payloadOffset,
                payloadLen
            );
            final GoldLeafOffHeapBlockSectionBacking backing;
            if (blockMode == BLOCK_MODE_FLAT_BITPACK) {
                backing = tryActivateFlatBitpackFromOffHeap(
                    slab,
                    slabBuf,
                    payloadOffset,
                    payloadLen,
                    encoded.flatBits,
                    encoded.octreeMask64,
                    palette,
                    runtimeIds,
                    worldId
                );
            } else {
                backing = tryActivateFromOffHeap(
                    slab,
                    slabBuf,
                    payloadOffset,
                    payloadLen,
                    encoded.curveId,
                    blockMode,
                    encoded.octreeMask64,
                    palette,
                    runtimeIds,
                    worldId
                );
            }
            if (backing == null) {
                return null;
            }
            slab.commitBytes(payloadLen);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    /**
     * Copies a pre-encoded {@code BLOCK_MODE_DELTA_ROARING*} slice from {@code srcBuf} directly
     * into an off-heap {@link GoldLeafActivePinnedArena.ActiveSlab} and validates/activates it
     * without allocating a heap {@code byte[]} or legacy {@code GoldLeafDirectBlockSectionBacking}
     * ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code S-002}, {@code S-004}).
     */
    public static @Nullable GoldLeafOffHeapBlockSectionBacking fromOffHeapDeltaRoaringToActiveSlab(
        final ByteBuffer srcBuf,
        final int srcOffset,
        final int payloadLength,
        final int curveId,
        final int blockMode,
        final long octreeOccupancyMask64,
        final BlockState[] palette,
        final int[] paletteRuntimeIds,
        final @Nullable String worldId,
        final GoldLeafActivePinnedArena arena
    ) {
        if (srcBuf == null || payloadLength <= 0 || srcOffset < 0 || srcOffset + payloadLength > srcBuf.capacity()
            || palette == null || paletteRuntimeIds == null
            || palette.length < 2 || palette.length != paletteRuntimeIds.length
            || arena == null || arena.isOverOffHeapBudget()) {
            return null;
        }
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, payloadLength);
        if (slab == null) {
            return null;
        }
        try {
            final int payloadOffset = slab.bumpCursor();
            final ByteBuffer slabBuf = slab.buffer();
            MemorySegment.copy(
                MemorySegment.ofBuffer(srcBuf),
                srcOffset,
                MemorySegment.ofBuffer(slabBuf),
                payloadOffset,
                payloadLength
            );
            final GoldLeafOffHeapBlockSectionBacking backing = tryActivateFromOffHeap(
                slab,
                slabBuf,
                payloadOffset,
                payloadLength,
                curveId,
                blockMode,
                octreeOccupancyMask64,
                palette.clone(),
                paletteRuntimeIds.clone(),
                worldId
            );
            if (backing == null) {
                return null;
            }
            slab.commitBytes(payloadLength);
            arena.recordZeroCopySectionActivated();
            return backing;
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    private static int @Nullable [] resolvePaletteRuntimeIds(final BlockState[] palette) {
        final int[] ids = new int[palette.length];
        for (int i = 0; i < palette.length; i++) {
            final BlockState st = palette[i];
            if (st == null) {
                return null;
            }
            ids[i] = Block.getId(st);
        }
        return ids;
    }

    /**
     * Expands a clean {@code BLOCK_MODE_FLAT_BITPACK} off-heap section ({@code flatBits} in
     * {@code 1..4}) directly from its {@link GoldLeafActivePinnedArena.ActiveSlab} into a
     * {@code long[256]} 4-bit row array for GPU wire encoding without intermediate {@code byte[]}
     * copies ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code ZCR-07}).
     *
     * @return expanded 4-bit rows, or {@code null} fail-closed if dirty or incompatible
     */
    public long @Nullable [] extractFlatBitpackTo4BitLongs() {
        if ((this.blockMode & 3) != BLOCK_MODE_FLAT_BITPACK || dirtyCount() != 0) {
            return null;
        }
        final int bpv = this.flatBits & 0xFF;
        if (bpv < 1 || bpv > 4) {
            return null;
        }
        final SlabSliceView view = this.sliceView;
        final MemorySegment seg = MemorySegment.ofBuffer(view.slabBuf);
        final long baseOff = view.payloadOffset;
        final long[] longs = new long[256];
        if (bpv == 4) {
            for (int w = 0; w < 256; w++) {
                longs[w] = seg.get(LONG_LE, baseOff + ((long) w << 3));
            }
            return longs;
        }
        if (bpv == 2) {
            for (int w = 0; w < 256; w++) {
                longs[w] = dev.leafcraft.goldleaf.worldgen.CompactSectionWritebackApplier.spread2To4(
                    seg.get(INT_LE, baseOff + ((long) w << 2))
                );
            }
            return longs;
        }
        if (bpv == 1) {
            for (int w = 0; w < 256; w++) {
                final int bits16 = Short.toUnsignedInt(seg.get(SHORT_LE, baseOff + ((long) w << 1)));
                long acc = 0L;
                for (int i = 0; i < 16; i++) {
                    if (((bits16 >>> i) & 1) != 0) {
                        acc |= (1L << (i << 2));
                    }
                }
                longs[w] = acc;
            }
            return longs;
        }
        // bpv == 3
        final int requiredBytes = (SECTION_VOXELS * 3) >>> 3;
        for (int w = 0; w < 256; w++) {
            final int rowBitBase = w * 48;
            long acc = 0L;
            for (int px = 0; px < 16; px++) {
                final int bitPos = rowBitBase + px * 3;
                final int byteIdx = bitPos >>> 3;
                final int shift = bitPos & 7;
                int raw = Byte.toUnsignedInt(seg.get(ValueLayout.JAVA_BYTE, baseOff + byteIdx)) >>> shift;
                if (shift + 3 > 8 && byteIdx + 1 < requiredBytes) {
                    raw |= Byte.toUnsignedInt(seg.get(ValueLayout.JAVA_BYTE, baseOff + byteIdx + 1)) << (8 - shift);
                }
                acc |= ((long) (raw & 7)) << (px << 2);
            }
            longs[w] = acc;
        }
        return longs;
    }

    /**
     * @deprecated Legacy heap {@link GoldLeafDirectBlockSectionBacking} compaction path retained
     *             only for legacy unit tests; production callers must use
     *             {@link #compactDirtyToOffHeapSlabOffThread(GoldLeafActivePinnedArena)}
     *             ({@code goldleaf-ADR-045} {@code ZCR-01}).
     */
    @Deprecated(forRemoval = false)
    public GoldLeafDirectBlockSectionBacking.@Nullable CompactionResult compactDirtyOffThread() {
        final int[] voxels;
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
                return null;
            }
            voxels = materializeRuntimeVoxels(ov);
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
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
            return new GoldLeafDirectBlockSectionBacking.CompactionResult(
                null,
                uniformState != null ? uniformState : this.palette[0]
            );
        }
        final GoldLeafDirectBlockSectionBacking compacted = GoldLeafDirectBlockSectionBacking.fromRuntimeVoxels(
            voxels,
            this.worldId,
            this.stateById,
            this.idByState
        );
        if (compacted == null) {
            return null;
        }
        return new GoldLeafDirectBlockSectionBacking.CompactionResult(compacted, compacted.uniformFallback());
    }

    public int @Nullable [] extractCleanDictVoxels(final int[] paletteDictIds) {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        if (ov != null && (int) OVERLAY_COUNT_VH.getAcquire(ov) > 0) {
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
        // Clean-octant + blocked 256-bit Bloom QSBR bypass: skip enterAdHocRead/exitToQuiescent
        // when no overlay exists or the single-word acquire Bloom check rejects pos12 on heap fields
        // (zero off-heap overlay memory touched on bypass; release-acquire ordered with writes, S-002).
        final OffHeapDirtyOverlay fastOv = this.offHeapState.dirtyOverlay;
        if (fastOv != null && fastOv.mightContain(pos12)) {
            final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
            try {
                final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
                if (ov != null) {
                    final long overrideEntry = ov.lookupEntry(pos12);
                    if (overrideEntry != 0L) {
                        final BlockState st = this.stateById.apply((int) overrideEntry);
                        return st != null ? st : this.palette[0];
                    }
                }
            } finally {
                if (qsbrEntered) {
                    QsbrReclaimer.exitToQuiescent();
                }
            }
        }
        final BlockState[] pal = this.palette;
        if (pal.length == 1) {
            return pal[0];
        }
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            if (!this.exclusiveFlatMutable && !this.octreeMaskDirty
                && ((this.octreeMask64 >>> YZX_TO_OCTANT6[pos12]) & 1L) == 0L) {
                return pal[0];
            }
            final int ord = readFlatOrdinal(pos12);
            return ord < pal.length ? pal[ord] : pal[0];
        }
        final int ord = queryVoxelOrdinal(pos12);
        return (ord >= 0 && ord < pal.length)
            ? pal[ord]
            : (pal.length > 0 ? pal[0] : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
    }

    @Override
    public void set(final int x, final int y, final int z, final BlockState value) {
        setByIndex(((y & 15) << 8) | ((z & 15) << 4) | (x & 15), value);
    }

    @Override
    public void setByIndex(final int index, final BlockState value) {
        Objects.requireNonNull(value, "value");
        final int pos12 = index & 0xFFF;
        if (this.exclusiveFlatMutable && tryWriteExclusiveFlat(pos12, value)) {
            return;
        }
        final int newId = this.idByState.applyAsInt(value);
        putDirty(pos12, newId, value);
    }

    @Override
    public BlockState getAndSet(final int x, final int y, final int z, final BlockState value) {
        Objects.requireNonNull(value, "value");
        final int pos12 = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        if (this.exclusiveFlatMutable) {
            final BlockState fused = tryGetAndSetExclusiveFlat(pos12, value);
            if (fused != null) {
                return fused;
            }
        }
        final BlockState previous = getByIndex(pos12);
        if (previous == value) {
            return previous;
        }
        final int newId = this.idByState.applyAsInt(value);
        putDirty(pos12, newId, value);
        return previous;
    }

    private void updateLightHintsForAppendedState(final BlockState value) {
        final int lightBlock = value.getLightDampening();
        final int emission = value.getLightEmission();
        final boolean shapeOccludes = value.useShapeForLightOcclusion()
            || ((ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState) value).starlight$isConditionallyFullOpaque();
        if (emission > 0) {
            this.anyPaletteLightEmitting = true;
            this.allPaletteOpaqueNonEmitting = false;
            this.allPaletteTransparentNonEmitting = false;
        }
        if (lightBlock != 15 || shapeOccludes) {
            this.allPaletteOpaqueNonEmitting = false;
        }
        if (lightBlock != 0 || shapeOccludes) {
            this.allPaletteTransparentNonEmitting = false;
        }
    }

    private int resolveOrAppendExclusiveFlatOrd(final BlockState value, final int maxEntries) {
        if (value == this.lastWrittenState && this.lastWrittenOrd >= 0) {
            return this.lastWrittenOrd;
        }
        final BlockState[] pal = this.palette;
        for (int i = 0; i < pal.length; i++) {
            if (pal[i] == value) {
                this.lastWrittenState = value;
                this.lastWrittenOrd = i;
                return i;
            }
        }
        if (pal.length >= maxEntries) {
            return -1;
        }
        final int newId = this.idByState.applyAsInt(value);
        final int newLen = pal.length + 1;
        final BlockState[] nextPal = Arrays.copyOf(pal, newLen);
        final int[] nextIds = Arrays.copyOf(this.paletteRuntimeIds, newLen);
        nextPal[pal.length] = value;
        nextIds[pal.length] = newId;
        this.paletteRuntimeIds = nextIds;
        this.palette = nextPal;
        updateLightHintsForAppendedState(value);
        this.lastWrittenState = value;
        this.lastWrittenOrd = pal.length;
        return pal.length;
    }

    private int resolveOrAppendExclusiveFlatOrdById(final int stateId, final int maxEntries) {
        final int[] ids = this.paletteRuntimeIds;
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == stateId) {
                return i;
            }
        }
        if (ids.length >= maxEntries) {
            return -1;
        }
        final BlockState value = this.stateById.apply(stateId);
        if (value == null) {
            return -1;
        }
        final BlockState[] pal = this.palette;
        final int newLen = pal.length + 1;
        final BlockState[] nextPal = Arrays.copyOf(pal, newLen);
        final int[] nextIds = Arrays.copyOf(ids, newLen);
        nextPal[pal.length] = value;
        nextIds[pal.length] = stateId;
        this.paletteRuntimeIds = nextIds;
        this.palette = nextPal;
        updateLightHintsForAppendedState(value);
        this.lastWrittenState = value;
        this.lastWrittenOrd = pal.length;
        return pal.length;
    }

    private int writeFlatOrdinalReturningOld(final int pos12, final int bits, final int ord) {
        final SlabSliceView view = this.sliceView;
        final MemorySegment seg = view.directPayloadSeg;
        final int oldOrd;
        if (seg != null) {
            if (bits == 4) {
                final long bOff = pos12 >>> 1;
                final int shift = (pos12 & 1) << 2;
                final int cur = seg.get(ValueLayout.JAVA_BYTE, bOff) & 0xFF;
                oldOrd = (cur >>> shift) & 0xF;
                if (oldOrd != ord) {
                    seg.set(ValueLayout.JAVA_BYTE, bOff, (byte) ((cur & ~(0xF << shift)) | (ord << shift)));
                }
            } else if (bits == 8) {
                oldOrd = seg.get(ValueLayout.JAVA_BYTE, pos12) & 0xFF;
                if (oldOrd != ord) {
                    seg.set(ValueLayout.JAVA_BYTE, pos12, (byte) ord);
                }
            } else if (bits == 2) {
                final long bOff = pos12 >>> 2;
                final int shift = (pos12 & 3) << 1;
                final int cur = seg.get(ValueLayout.JAVA_BYTE, bOff) & 0xFF;
                oldOrd = (cur >>> shift) & 3;
                if (oldOrd != ord) {
                    seg.set(ValueLayout.JAVA_BYTE, bOff, (byte) ((cur & ~(3 << shift)) | (ord << shift)));
                }
            } else if (bits == 1) {
                final long bOff = pos12 >>> 3;
                final int shift = pos12 & 7;
                final int cur = seg.get(ValueLayout.JAVA_BYTE, bOff) & 0xFF;
                oldOrd = (cur >>> shift) & 1;
                if (oldOrd != ord) {
                    seg.set(ValueLayout.JAVA_BYTE, bOff, (byte) ((cur & ~(1 << shift)) | (ord << shift)));
                }
            } else {
                final int bitPos = pos12 * 3;
                final long bOff = bitPos >>> 3;
                final int bitOff = bitPos & 7;
                final int cur0 = seg.get(ValueLayout.JAVA_BYTE, bOff) & 0xFF;
                if (bitOff + 3 <= 8) {
                    oldOrd = (cur0 >>> bitOff) & 7;
                    if (oldOrd != ord) {
                        seg.set(ValueLayout.JAVA_BYTE, bOff, (byte) ((cur0 & ~(7 << bitOff)) | (ord << bitOff)));
                    }
                } else {
                    final int cur1 = seg.get(ValueLayout.JAVA_BYTE, bOff + 1) & 0xFF;
                    oldOrd = ((cur0 >>> bitOff) | (cur1 << (8 - bitOff))) & 7;
                    if (oldOrd != ord) {
                        final int lowMask = (1 << (8 - bitOff)) - 1;
                        seg.set(ValueLayout.JAVA_BYTE, bOff, (byte) ((cur0 & ~(lowMask << bitOff)) | ((ord & lowMask) << bitOff)));
                        final int hiBits = 3 - (8 - bitOff);
                        final int hiMask = (1 << hiBits) - 1;
                        seg.set(ValueLayout.JAVA_BYTE, bOff + 1, (byte) ((cur1 & ~hiMask) | (ord >>> (8 - bitOff))));
                    }
                }
            }
        } else {
            final ByteBuffer buf = view.slabBuf;
            final int base = view.payloadOffset;
            if (bits == 4) {
                final int bOff = base + (pos12 >>> 1);
                final int shift = (pos12 & 1) << 2;
                final int cur = buf.get(bOff) & 0xFF;
                oldOrd = (cur >>> shift) & 0xF;
                if (oldOrd != ord) {
                    buf.put(bOff, (byte) ((cur & ~(0xF << shift)) | (ord << shift)));
                }
            } else if (bits == 8) {
                oldOrd = buf.get(base + pos12) & 0xFF;
                if (oldOrd != ord) {
                    buf.put(base + pos12, (byte) ord);
                }
            } else if (bits == 2) {
                final int bOff = base + (pos12 >>> 2);
                final int shift = (pos12 & 3) << 1;
                final int cur = buf.get(bOff) & 0xFF;
                oldOrd = (cur >>> shift) & 3;
                if (oldOrd != ord) {
                    buf.put(bOff, (byte) ((cur & ~(3 << shift)) | (ord << shift)));
                }
            } else if (bits == 1) {
                final int bOff = base + (pos12 >>> 3);
                final int shift = pos12 & 7;
                final int cur = buf.get(bOff) & 0xFF;
                oldOrd = (cur >>> shift) & 1;
                if (oldOrd != ord) {
                    buf.put(bOff, (byte) ((cur & ~(1 << shift)) | (ord << shift)));
                }
            } else {
                final int bitPos = pos12 * 3;
                final int bOff = base + (bitPos >>> 3);
                final int bitOff = bitPos & 7;
                final int cur0 = buf.get(bOff) & 0xFF;
                if (bitOff + 3 <= 8) {
                    oldOrd = (cur0 >>> bitOff) & 7;
                    if (oldOrd != ord) {
                        buf.put(bOff, (byte) ((cur0 & ~(7 << bitOff)) | (ord << bitOff)));
                    }
                } else {
                    final int cur1 = buf.get(bOff + 1) & 0xFF;
                    oldOrd = ((cur0 >>> bitOff) | (cur1 << (8 - bitOff))) & 7;
                    if (oldOrd != ord) {
                        final int lowMask = (1 << (8 - bitOff)) - 1;
                        buf.put(bOff, (byte) ((cur0 & ~(lowMask << bitOff)) | ((ord & lowMask) << bitOff)));
                        final int hiBits = 3 - (8 - bitOff);
                        final int hiMask = (1 << hiBits) - 1;
                        buf.put(bOff + 1, (byte) ((cur1 & ~hiMask) | (ord >>> (8 - bitOff))));
                    }
                }
            }
        }
        if (ord != 0) {
            this.octreeMask64 |= 1L << YZX_TO_OCTANT6[pos12];
            this.activeSlabMask4 = (byte) ((this.activeSlabMask4 & 0xFF) | (1 << (pos12 >>> 10)));
        } else if (oldOrd != 0) {
            this.octreeMaskDirty = true;
        }
        this.precomputedPaletteVoxelCounts = null;
        return oldOrd;
    }

    private @Nullable BlockState tryGetAndSetExclusiveFlat(final int pos12, final BlockState value) {
        if (this.offHeapState.dirtyOverlay != null || (this.blockMode & 3) != BLOCK_MODE_FLAT_BITPACK) {
            return null;
        }
        final int bits = this.flatBits & 0xFF;
        if (bits != 4 && bits != 8 && bits != 2 && bits != 1 && bits != 3) {
            return null;
        }
        final SlabSliceView view = this.sliceView;
        final MemorySegment seg = view.directPayloadSeg;
        if (seg != null && bits == 4) {
            final long bOff = pos12 >>> 1;
            final int shift = (pos12 & 1) << 2;
            final int cur = seg.get(ValueLayout.JAVA_BYTE, bOff) & 0xFF;
            final int oldOrd = (cur >>> shift) & 0xF;
            final BlockState[] pal = this.palette;
            final BlockState prev = oldOrd < pal.length ? pal[oldOrd] : pal[0];
            if (prev == value) {
                return prev;
            }
            final int ord = resolveOrAppendExclusiveFlatOrd(value, 16);
            if (ord < 0) {
                return null;
            }
            seg.set(ValueLayout.JAVA_BYTE, bOff, (byte) ((cur & ~(0xF << shift)) | (ord << shift)));
            if (ord != 0) {
                this.octreeMask64 |= 1L << YZX_TO_OCTANT6[pos12];
                this.activeSlabMask4 = (byte) ((this.activeSlabMask4 & 0xFF) | (1 << (pos12 >>> 10)));
            } else if (oldOrd != 0) {
                this.octreeMaskDirty = true;
            }
            this.precomputedPaletteVoxelCounts = null;
            return prev;
        }
        if (seg != null && bits == 8) {
            final int oldOrd = seg.get(ValueLayout.JAVA_BYTE, pos12) & 0xFF;
            final BlockState[] pal = this.palette;
            final BlockState prev = oldOrd < pal.length ? pal[oldOrd] : pal[0];
            if (prev == value) {
                return prev;
            }
            final int ord = resolveOrAppendExclusiveFlatOrd(value, 256);
            if (ord < 0) {
                return null;
            }
            seg.set(ValueLayout.JAVA_BYTE, pos12, (byte) ord);
            if (ord != 0) {
                this.octreeMask64 |= 1L << YZX_TO_OCTANT6[pos12];
                this.activeSlabMask4 = (byte) ((this.activeSlabMask4 & 0xFF) | (1 << (pos12 >>> 10)));
            } else if (oldOrd != 0) {
                this.octreeMaskDirty = true;
            }
            this.precomputedPaletteVoxelCounts = null;
            return prev;
        }
        final BlockState[] palBefore = this.palette;
        final int oldOrdPeek = readFlatOrdinal(pos12);
        final BlockState prev = oldOrdPeek < palBefore.length ? palBefore[oldOrdPeek] : palBefore[0];
        if (prev == value) {
            return prev;
        }
        final int ord = resolveOrAppendExclusiveFlatOrd(value, 1 << bits);
        if (ord < 0) {
            return null;
        }
        writeFlatOrdinalReturningOld(pos12, bits, ord);
        return prev;
    }

    private boolean tryWriteExclusiveFlat(final int pos12, final BlockState value) {
        if (this.offHeapState.dirtyOverlay != null || (this.blockMode & 3) != BLOCK_MODE_FLAT_BITPACK) {
            return false;
        }
        final int bits = this.flatBits & 0xFF;
        if (bits != 4 && bits != 8 && bits != 2 && bits != 1 && bits != 3) {
            return false;
        }
        final int ord = resolveOrAppendExclusiveFlatOrd(value, 1 << bits);
        if (ord < 0) {
            return false;
        }
        writeFlatOrdinalReturningOld(pos12, bits, ord);
        return true;
    }

    private int applyMappedOreBatchExclusiveFlat(
        final int[] pos12Buf,
        final int count,
        final int[] paletteReplacementIds,
        final java.util.function.IntUnaryOperator dirtyStateIdMapper,
        final int origPalLen
    ) {
        final int bits = this.flatBits & 0xFF;
        final int maxEntries = (bits >= 1 && bits <= 8) ? (1 << bits) : 0;
        if (maxEntries == 0) {
            return 0;
        }
        int lastReplId = -1;
        int lastReplOrd = -1;
        int mutated = 0;
        boolean spilled = false;
        for (int i = 0; i < count; i++) {
            final int pos12 = pos12Buf[i] & 0xFFF;
            final int replId;
            if (spilled) {
                final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
                final long dirtyEntry = ov != null ? ov.lookupEntry(pos12) : 0L;
                if (dirtyEntry != 0L) {
                    replId = dirtyStateIdMapper.applyAsInt((int) dirtyEntry);
                } else {
                    final int curOrd = readFlatOrdinal(pos12);
                    replId = curOrd < origPalLen
                        ? paletteReplacementIds[curOrd]
                        : dirtyStateIdMapper.applyAsInt(this.paletteRuntimeIds[curOrd]);
                }
            } else {
                final int curOrd = readFlatOrdinal(pos12);
                replId = curOrd < origPalLen
                    ? paletteReplacementIds[curOrd]
                    : dirtyStateIdMapper.applyAsInt(this.paletteRuntimeIds[curOrd]);
            }
            if (replId < 0) {
                continue;
            }
            if (!spilled) {
                final int replOrd;
                if (replId == lastReplId) {
                    replOrd = lastReplOrd;
                } else {
                    replOrd = resolveOrAppendExclusiveFlatOrdById(replId, maxEntries);
                    if (replOrd >= 0) {
                        lastReplId = replId;
                        lastReplOrd = replOrd;
                    }
                }
                if (replOrd >= 0) {
                    writeFlatOrdinalReturningOld(pos12, bits, replOrd);
                    mutated++;
                    continue;
                }
                spilled = true;
            }
            putDirty(pos12, replId, this.stateById.apply(replId));
            mutated++;
        }
        return mutated;
    }

    private int applyCoalescedOreRunsExclusiveFlat(
        final int[] pos12Flat,
        final int[] runOffsets,
        final int[] runLengths,
        final int[] runVeinIndices,
        final int runCount,
        final int[][] veinPalReplIds,
        final java.util.function.IntBinaryOperator dirtyStateIdMapperByVein,
        final int origPalLen
    ) {
        final int bits = this.flatBits & 0xFF;
        final int maxEntries = (bits >= 1 && bits <= 8) ? (1 << bits) : 0;
        if (maxEntries == 0) {
            return 0;
        }
        int lastReplId = -1;
        int lastReplOrd = -1;
        int mutated = 0;
        boolean spilled = false;
        for (int r = 0; r < runCount; r++) {
            final int off = runOffsets[r];
            final int end = off + runLengths[r];
            final int veinIdx = runVeinIndices[r];
            final int[] palRepl = veinPalReplIds[veinIdx];
            for (int k = off; k < end; k++) {
                final int pos12 = pos12Flat[k] & 0xFFF;
                final int replId;
                if (spilled) {
                    final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
                    final long dirtyEntry = ov != null ? ov.lookupEntry(pos12) : 0L;
                    if (dirtyEntry != 0L) {
                        replId = dirtyStateIdMapperByVein.applyAsInt(veinIdx, (int) dirtyEntry);
                    } else {
                        final int curOrd = readFlatOrdinal(pos12);
                        replId = curOrd < origPalLen
                            ? palRepl[curOrd]
                            : dirtyStateIdMapperByVein.applyAsInt(veinIdx, this.paletteRuntimeIds[curOrd]);
                    }
                } else {
                    final int curOrd = readFlatOrdinal(pos12);
                    replId = curOrd < origPalLen
                        ? palRepl[curOrd]
                        : dirtyStateIdMapperByVein.applyAsInt(veinIdx, this.paletteRuntimeIds[curOrd]);
                }
                if (replId < 0) {
                    continue;
                }
                if (!spilled) {
                    final int replOrd;
                    if (replId == lastReplId) {
                        replOrd = lastReplOrd;
                    } else {
                        replOrd = resolveOrAppendExclusiveFlatOrdById(replId, maxEntries);
                        if (replOrd >= 0) {
                            lastReplId = replId;
                            lastReplOrd = replOrd;
                        }
                    }
                    if (replOrd >= 0) {
                        writeFlatOrdinalReturningOld(pos12, bits, replOrd);
                        mutated++;
                        continue;
                    }
                    spilled = true;
                }
                putDirty(pos12, replId, this.stateById.apply(replId));
                mutated++;
            }
        }
        return mutated;
    }

    private void recomputeFlatOctreeMask64IfDirty() {
        if (!this.octreeMaskDirty || (this.blockMode & 3) != BLOCK_MODE_FLAT_BITPACK) {
            return;
        }
        final SlabSliceView view = this.sliceView;
        final int bits = this.flatBits & 0xFF;
        final int payLen = this.payloadLength;
        final WireScratch scratch = WIRE_SCRATCH.get();
        final byte[] raw = scratch.ensurePayloadCapacity(payLen);
        view.slabBuf.get(view.payloadOffset, raw, 0, payLen);
        long mask = 0L;
        if (bits == 4 && payLen >= 2048) {
            for (int bi = 0, i = 0; bi < 2048; bi++, i += 2) {
                final int b = raw[bi] & 0xFF;
                if ((b & 0x0F) != 0) {
                    mask |= 1L << YZX_TO_OCTANT6[i];
                }
                if ((b >>> 4) != 0) {
                    mask |= 1L << YZX_TO_OCTANT6[i + 1];
                }
            }
        } else if (bits == 8 && payLen >= SECTION_VOXELS) {
            for (int i = 0; i < SECTION_VOXELS; i++) {
                if (raw[i] != 0) {
                    mask |= 1L << YZX_TO_OCTANT6[i];
                }
            }
        } else {
            scratch.invalidateDirtyCache();
            unpackFlatBytesToOrdinals(raw, bits, payLen, this.paletteRuntimeIds.length, scratch.ordinals);
            final int[] ords = scratch.ordinals;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                if (ords[i] != 0) {
                    mask |= 1L << YZX_TO_OCTANT6[i];
                }
            }
        }
        this.octreeMask64 = mask;
        int sm = 0;
        for (int octY = 0; octY < 4; octY++) {
            if (((mask >>> (octY << 4)) & 0xFFFFL) != 0L) {
                sm |= (1 << octY);
            }
        }
        this.activeSlabMask4 = (byte) sm;
        this.octreeMaskDirty = false;
    }

    @Override
    public boolean maybeHas(final Predicate<BlockState> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        for (final BlockState st : this.palette) {
            if (predicate.test(st)) {
                return true;
            }
        }
        if (this.offHeapState.dirtyOverlay == null) {
            return false;
        }
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov != null) {
                final int ovCount = (int) OVERLAY_COUNT_VH.getAcquire(ov);
                final MemorySegment seg = ov.segment;
                final int limit = ov.linear ? Math.min(ovCount, ov.slotCap) : ov.slotCap;
                for (int i = 0; i < limit; i++) {
                    final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) i << 3);
                    if ((entry >>> DIRTY64_POS_SHIFT) != 0L) {
                        final BlockState st = this.stateById.apply((int) entry);
                        if (st != null && predicate.test(st)) {
                            return true;
                        }
                    }
                }
            }
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
        return false;
    }

    @Override
    public void count(final PalettedContainer.CountConsumer<BlockState> output) {
        Objects.requireNonNull(output, "output");
        final int palLen = this.palette.length;
        if (this.offHeapState.dirtyOverlay == null) {
            if (this.precomputedPaletteVoxelCounts != null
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
            for (int i = 0; i < palLen; i++) {
                if (counts[i] > 0) {
                    output.accept(this.palette[i], counts[i]);
                }
            }
            return;
        }
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            final int ovCount = ov != null ? (int) OVERLAY_COUNT_VH.getAcquire(ov) : 0;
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

            final MemorySegment seg = ov.segment;
            final int limit = ov.linear ? Math.min(ovCount, ov.slotCap) : ov.slotCap;
            for (int s = 0; s < limit; s++) {
                final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) s << 3);
                final int key = (int) (entry >>> DIRTY64_POS_SHIFT);
                if (key == 0) {
                    continue;
                }
                final int pos12 = key - 1;
                final int newId = (int) entry;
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
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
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
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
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
                    final BackingScratch ws = acquireBackingScratch();
                    try {
                        final int[] ordinals = ws.ordinals;
                        materializeOrdinals(ordinals);
                        for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
                            final int ord = ordinals[yzx];
                            if (ord < palLen && matching[ord]) {
                                pos12Consumer.accept(yzx);
                            }
                        }
                    } finally {
                        releaseBackingScratch(ws);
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
            final BackingScratch ws = acquireBackingScratch();
            try {
                final int[] voxels = ws.voxels;
                materializeRuntimeVoxelsInto(ov, voxels);
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    final BlockState st = this.stateById.apply(voxels[i]);
                    if (st != null && predicate.test(st)) {
                        pos12Consumer.accept(i);
                    }
                }
            } finally {
                releaseBackingScratch(ws);
            }
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
    }

    @Override
    public int getSerializedSize(final IdMap<BlockState> globalMap) {
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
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
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
    }

    @Override
    public int getSerializedSize(final IdMap<BlockState> globalMap, final BlockState @Nullable [] presetValues) {
        if (presetValues == null || presetValues.length == 0) {
            return getSerializedSize(globalMap);
        }
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            final WireScratch scratch = WIRE_SCRATCH.get();
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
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
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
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
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            final WireScratch scratch = WIRE_SCRATCH.get();
            final boolean needPalette = chunkPacketInfo != null;
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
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
            final long globalMask = globalBits >= 32 ? DIRTY64_STATE_MASK : ((1L << globalBits) - 1L);
            int idx = 0;
            for (int w = 0; w < numLongs; w++) {
                long word = 0L;
                int shift = 0;
                for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                    word |= (((long) voxels[idx]) & globalMask) << shift;
                    shift += globalBits;
                }
                buffer.writeLong(word);
            }
            return true;
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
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
        final long globalMask = globalBits >= 32 ? DIRTY64_STATE_MASK : ((1L << globalBits) - 1L);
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
                word |= (((long) stateId) & globalMask) << shift;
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
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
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
            final long globalMask = globalBits >= 32 ? DIRTY64_STATE_MASK : ((1L << globalBits) - 1L);
            int idx = 0;
            for (int w = 0; w < numLongs; w++) {
                long word = 0L;
                int shift = 0;
                for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                    word |= (((long) voxels[idx]) & globalMask) << shift;
                    shift += globalBits;
                }
                buffer.writeLong(word);
            }
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
    }

    private int prepareDirtyWire(final WireScratch scratch, final OffHeapDirtyOverlay overlay, final int currentVersion) {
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
        final MemorySegment seg = overlay.segment;
        final int ovCount = (int) OVERLAY_COUNT_VH.getAcquire(overlay);
        final int limit = overlay.linear ? Math.min(ovCount, overlay.slotCap) : overlay.slotCap;
        for (int i = 0; i < limit; i++) {
            final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) i << 3);
            final int pos12 = (int) (entry >>> DIRTY64_POS_SHIFT) - 1;
            if (pos12 >= 0 && pos12 < SECTION_VOXELS) {
                voxels[pos12] = (int) entry;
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
        final BackingScratch ws = acquireBackingScratch();
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov == null || (int) OVERLAY_COUNT_VH.getAcquire(ov) == 0) {
                final int[] ordinals = ws.ordinals;
                materializeOrdinals(ordinals);
                final int palLen = this.palette.length;
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    final int ord = ordinals[i];
                    destination.set(i, this.palette[ord < palLen ? ord : 0]);
                }
                return;
            }
            final int[] voxels = ws.voxels;
            materializeRuntimeVoxelsInto(ov, voxels);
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
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
            releaseBackingScratch(ws);
        }
    }

    @Override
    public int dirtyCount() {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        return ov != null ? (int) OVERLAY_COUNT_VH.getAcquire(ov) : 0;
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
    public void sealExclusiveFlatMutable() {
        if (this.exclusiveFlatMutable || this.protoChunkPromoEligible || this.octreeMaskDirty) {
            synchronized (this.gatherPinEvacLock) {
                this.exclusiveFlatMutable = false;
                this.protoChunkPromoEligible = false;
                recomputeFlatOctreeMask64IfDirty();
            }
        }
    }

    @Override
    public boolean shouldPromoteToExclusiveFlatOffHeap() {
        if (!this.protoChunkPromoEligible || this.leaseReleased.get()) {
            return false;
        }
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            return this.offHeapState.dirtyOverlay != null && (this.flatBits & 0xFF) < 8;
        }
        return dirtyCount() >= PROTO_DELTA_ROARING_PROMOTE_DIRTY_THRESHOLD;
    }

    @Override
    public @Nullable ColdSectionBackingSpi<BlockState> tryPromoteToExclusiveFlatOffHeap() {
        return promoteToExclusiveFlatOffHeap(GoldLeafActivePinnedArena.global());
    }

    public @Nullable GoldLeafOffHeapBlockSectionBacking promoteToExclusiveFlatOffHeap(
        final GoldLeafActivePinnedArena arena
    ) {
        if (arena == null || arena.isOverOffHeapBudget() || this.leaseReleased.get()) {
            return null;
        }
        final BackingScratch ws = acquireBackingScratch();
        try {
            if (!materializeDirtyMergedVoxelsInto(ws.voxels)) {
                materializeRuntimeVoxelsInto(null, ws.voxels);
            }
            final int[] vox = ws.voxels;
            final int[] ords = ws.ordinals;
            final int epoch = ws.nextHashEpoch();
            int[] hk = ws.hashKeys;
            int[] hv = ws.hashVals;
            int[] hg = ws.hashGen;
            int mask = hk.length - 1;
            int palLen = 0;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int id = vox[i];
                int slot = (id * 0x9E3779B9) & mask;
                int ord = -1;
                while (hg[slot] == epoch) {
                    if (hk[slot] == id) {
                        ord = hv[slot];
                        break;
                    }
                    slot = (slot + 1) & mask;
                }
                if (ord < 0) {
                    if (palLen >= 256) {
                        return null;
                    }
                    ws.ensurePalCapacity(palLen + 1);
                    ws.palIds[palLen] = id;
                    if ((palLen + 1) * 2 >= hk.length) {
                        ws.growHash(palLen + 1);
                        hk = ws.hashKeys;
                        hv = ws.hashVals;
                        hg = ws.hashGen;
                        mask = hk.length - 1;
                    } else {
                        hg[slot] = epoch;
                        hk[slot] = id;
                        hv[slot] = palLen;
                    }
                    ord = palLen++;
                }
                ords[i] = ord;
            }
            if (palLen < 2) {
                return null;
            }
            final int targetBits = palLen <= 16 ? 4 : 8;
            final int requiredBytes = (SECTION_VOXELS * targetBits) >>> 3;
            final BlockState[] nextPal = new BlockState[palLen];
            final int[] nextIds = new int[palLen];
            for (int k = 0; k < palLen; k++) {
                final int id = ws.palIds[k];
                final BlockState st = this.stateById.apply(id);
                if (st == null) {
                    return null;
                }
                nextPal[k] = st;
                nextIds[k] = id;
            }
            final GoldLeafActivePinnedArena.ActiveSlab slab = arena.tryCheckoutWriterSlab(-1, requiredBytes);
            if (slab == null) {
                return null;
            }
            try {
                final int payloadOffset = slab.bumpCursor();
                final ByteBuffer slabBuf = slab.buffer();
                long octreeMask = 0L;
                if (targetBits == 4) {
                    for (int i = 0; i < SECTION_VOXELS; i += 2) {
                        final int o0 = ords[i];
                        final int o1 = ords[i + 1];
                        slabBuf.put(payloadOffset + (i >>> 1), (byte) ((o0 & 0xF) | ((o1 & 0xF) << 4)));
                        if (o0 != 0) {
                            octreeMask |= 1L << YZX_TO_OCTANT6[i];
                        }
                        if (o1 != 0) {
                            octreeMask |= 1L << YZX_TO_OCTANT6[i + 1];
                        }
                    }
                } else {
                    for (int i = 0; i < SECTION_VOXELS; i++) {
                        final int o = ords[i];
                        slabBuf.put(payloadOffset + i, (byte) o);
                        if (o != 0) {
                            octreeMask |= 1L << YZX_TO_OCTANT6[i];
                        }
                    }
                }
                slab.commitBytes(requiredBytes);
                final GoldLeafOffHeapBlockSectionBacking promoted = new GoldLeafOffHeapBlockSectionBacking(
                    slab,
                    slabBuf,
                    payloadOffset,
                    requiredBytes,
                    CURVE_YZX,
                    BLOCK_MODE_FLAT_BITPACK,
                    targetBits,
                    octreeMask,
                    nextPal,
                    nextIds,
                    EMPTY_SHORTS,
                    null,
                    this.hotPromoteDirtyThreshold,
                    this.stateById,
                    this.idByState,
                    this.worldId
                );
                promoted.markExclusiveFlatMutable();
                final GoldLeafChunkOffHeapLeaseGroup group = this.boundLeaseGroup;
                final int secIdx = this.boundLeaseSectionIndex;
                if (group != null && secIdx >= 0) {
                    promoted.adoptIntoChunkLeaseGroup(group, secIdx);
                }
                slab.registerEvacuableBacking(promoted);
                arena.recordZeroCopySectionActivated();
                return promoted;
            } finally {
                arena.returnWriterSlab(slab);
            }
        } finally {
            releaseBackingScratch(ws);
        }
    }

    @Override
    public boolean shouldPromoteToHotMutable() {
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
        final int dirty = ov != null ? (int) OVERLAY_COUNT_VH.getAcquire(ov) : 0;
        if (ov != null && !ov.segment.isNative()) {
            // Keep small heap-spilled overlays (64-256 B, 0 B off-heap) cold under off-heap budget
            // pressure; only promote once dirty edits reach threshold or 2 KiB PalettedContainer
            // break-even so budget saturation never causes a dirty==1 PalettedContainer storm (S-002).
            final int effectiveThreshold = this.hotPromoteDirtyThreshold > 0
                ? this.hotPromoteDirtyThreshold
                : OffHeapDirtyOverlay.INITIAL_HASH_CAP;
            return dirty >= effectiveThreshold || ov.slotCap >= 256;
        }
        if (SectionLifecycleSpi.strictActiveLcaEnabled()) {
            return false;
        }
        final int threshold = this.hotPromoteDirtyThreshold;
        return threshold > 0 && dirty >= threshold;
    }

    @Override
    public boolean shouldPromoteOnHotRead() {
        if (SectionLifecycleSpi.strictActiveLcaEnabled()) {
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
    public @Nullable ColdSectionBackingSpi<BlockState> snapshotCopy() {
        sealExclusiveFlatMutable();
        final boolean qsbrEntered = QsbrReclaimer.enterAdHocRead();
        try {
            if (this.leaseReleased.get()) {
                return null;
            }
            final SlabSliceView view = this.sliceView;
            if (view.slab != null && !view.slab.tryRetainExistingSlice(this.payloadLength)) {
                return null;
            }
            final GoldLeafOffHeapBlockSectionBacking copy = new GoldLeafOffHeapBlockSectionBacking(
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
                this.worldId,
                null,
                -1,
                false
            );
            final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;
            if (ov != null && (int) OVERLAY_COUNT_VH.getAcquire(ov) > 0) {
                copy.ensureOffHeapCleanerRegistered();
                RELEASER_DIRTY_VH.setVolatile(copy.offHeapState, ov.copyToFreshBlock());
            }
            copy.readIndex = this.readIndex;
            return copy;
        } finally {
            QsbrReclaimer.exitAdHocRead(qsbrEntered);
        }
    }

    @Override
    public void releaseSnapshotLease() {
        synchronized (this.gatherPinEvacLock) {
            if (!this.leaseReleased.compareAndSet(false, true)) {
                return;
            }
        }
        detachFromEvacuationRegistry();
        clearBoundChunkLeaseSlot();
        this.offHeapState.retireAll(true);
        disarmStandaloneCleaner();
    }

    public int queryVoxelOrdinal(final int yzx) {
        final int pos12 = yzx & 0xFFF;
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            if (!this.exclusiveFlatMutable && !this.octreeMaskDirty
                && ((this.octreeMask64 >>> YZX_TO_OCTANT6[pos12]) & 1L) == 0L) {
                return 0;
            }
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
        if (!SectionLifecycleSpi.strictActiveLcaEnabled()) {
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
            final SlabSliceView view = this.sliceView;
            final int bits = this.flatBits & 0xFF;
            final int payLen = this.payloadLength;
            final WireScratch scratch = WIRE_SCRATCH.get();
            final byte[] raw = scratch.ensurePayloadCapacity(payLen);
            view.slabBuf.get(view.payloadOffset, raw, 0, payLen);
            if (bits == 4 && payLen >= 2048) {
                for (int bi = 0; bi < 2048; bi++) {
                    final int b = raw[bi] & 0xFF;
                    final int o0 = b & 0x0F;
                    final int o1 = b >>> 4;
                    outCounts[o0 < palLen ? o0 : 0]++;
                    outCounts[o1 < palLen ? o1 : 0]++;
                }
            } else if (bits == 8 && payLen >= SECTION_VOXELS) {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    final int o = raw[i] & 0xFF;
                    outCounts[o < palLen ? o : 0]++;
                }
            } else if (bits == 2 && payLen >= 1024) {
                for (int bi = 0; bi < 1024; bi++) {
                    final int b = raw[bi] & 0xFF;
                    final int o0 = b & 3;
                    final int o1 = (b >>> 2) & 3;
                    final int o2 = (b >>> 4) & 3;
                    final int o3 = b >>> 6;
                    outCounts[o0 < palLen ? o0 : 0]++;
                    outCounts[o1 < palLen ? o1 : 0]++;
                    outCounts[o2 < palLen ? o2 : 0]++;
                    outCounts[o3 < palLen ? o3 : 0]++;
                }
            } else if (bits == 1 && payLen >= 512) {
                int ones = 0;
                for (int bi = 0; bi < 512; bi++) {
                    ones += Integer.bitCount(raw[bi] & 0xFF);
                }
                if (palLen > 1) {
                    outCounts[0] = SECTION_VOXELS - ones;
                    outCounts[1] = ones;
                } else {
                    outCounts[0] = SECTION_VOXELS;
                }
            } else {
                long acc = 0L;
                int accBits = 0;
                int byteIdx = 0;
                final int mask = (1 << bits) - 1;
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    while (accBits < bits) {
                        final int b = byteIdx < payLen ? (raw[byteIdx++] & 0xFF) : 0;
                        acc |= ((long) b) << accBits;
                        accBits += 8;
                    }
                    final int ord = (int) acc & mask;
                    outCounts[ord < palLen ? ord : 0]++;
                    acc >>>= bits;
                    accBits -= bits;
                }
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

    void materializeOrdinalsInto(final short[] outYzx4096) {
        final WireScratch scratch = WIRE_SCRATCH.get();
        final int[] tmp = scratch.ordinals;
        materializeOrdinals(tmp, scratch);
        for (int i = 0; i < SECTION_VOXELS; i++) {
            outYzx4096[i] = (short) tmp[i];
        }
    }

    private void materializeOrdinals(final int[] outYzx4096, final WireScratch scratch) {
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final SlabSliceView view = this.sliceView;
            final int payLen = this.payloadLength;
            final byte[] raw = scratch.ensurePayloadCapacity(payLen);
            view.slabBuf.get(view.payloadOffset, raw, 0, payLen);
            unpackFlatBytesToOrdinals(raw, this.flatBits & 0xFF, payLen, this.paletteRuntimeIds.length, outYzx4096);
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

    private static void unpackFlatBytesToOrdinals(
        final byte[] raw,
        final int bits,
        final int payLen,
        final int palLen,
        final int[] outYzx4096
    ) {
        if (bits == 4 && payLen >= 2048) {
            if (palLen >= 16) {
                for (int bi = 0, vi = 0; bi < 2048; bi++, vi += 2) {
                    final int b = raw[bi] & 0xFF;
                    outYzx4096[vi] = b & 0x0F;
                    outYzx4096[vi + 1] = b >>> 4;
                }
            } else {
                for (int bi = 0, vi = 0; bi < 2048; bi++, vi += 2) {
                    final int b = raw[bi] & 0xFF;
                    final int o0 = b & 0x0F;
                    final int o1 = b >>> 4;
                    outYzx4096[vi] = o0 < palLen ? o0 : 0;
                    outYzx4096[vi + 1] = o1 < palLen ? o1 : 0;
                }
            }
            return;
        }
        if (bits == 8 && payLen >= SECTION_VOXELS) {
            if (palLen >= 256) {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    outYzx4096[i] = raw[i] & 0xFF;
                }
            } else {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    final int o = raw[i] & 0xFF;
                    outYzx4096[i] = o < palLen ? o : 0;
                }
            }
            return;
        }
        if (bits == 2 && payLen >= 1024) {
            for (int bi = 0, vi = 0; bi < 1024; bi++, vi += 4) {
                final int b = raw[bi] & 0xFF;
                final int o0 = b & 3;
                final int o1 = (b >>> 2) & 3;
                final int o2 = (b >>> 4) & 3;
                final int o3 = b >>> 6;
                outYzx4096[vi] = o0 < palLen ? o0 : 0;
                outYzx4096[vi + 1] = o1 < palLen ? o1 : 0;
                outYzx4096[vi + 2] = o2 < palLen ? o2 : 0;
                outYzx4096[vi + 3] = o3 < palLen ? o3 : 0;
            }
            return;
        }
        if (bits == 1 && payLen >= 512) {
            final int o1 = palLen > 1 ? 1 : 0;
            for (int bi = 0; bi < 512; bi++) {
                final int b = raw[bi] & 0xFF;
                final int base = bi << 3;
                outYzx4096[base] = (b & 1) != 0 ? o1 : 0;
                outYzx4096[base + 1] = (b & 2) != 0 ? o1 : 0;
                outYzx4096[base + 2] = (b & 4) != 0 ? o1 : 0;
                outYzx4096[base + 3] = (b & 8) != 0 ? o1 : 0;
                outYzx4096[base + 4] = (b & 16) != 0 ? o1 : 0;
                outYzx4096[base + 5] = (b & 32) != 0 ? o1 : 0;
                outYzx4096[base + 6] = (b & 64) != 0 ? o1 : 0;
                outYzx4096[base + 7] = (b & 128) != 0 ? o1 : 0;
            }
            return;
        }
        long acc = 0L;
        int accBits = 0;
        int byteIdx = 0;
        final int mask = (1 << bits) - 1;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            while (accBits < bits) {
                final int b = byteIdx < payLen ? (raw[byteIdx++] & 0xFF) : 0;
                acc |= ((long) b) << accBits;
                accBits += 8;
            }
            final int ord = (int) acc & mask;
            outYzx4096[i] = ord < palLen ? ord : 0;
            acc >>>= bits;
            accBits -= bits;
        }
    }

    private static void unpackFlatBytesToRuntimeIds(
        final byte[] raw,
        final int bits,
        final int payLen,
        final int[] palIds,
        final int[] dst4096
    ) {
        final int palLen = palIds.length;
        if (bits == 4 && payLen >= 2048) {
            if (palLen >= 16) {
                for (int bi = 0, vi = 0; bi < 2048; bi++, vi += 2) {
                    final int b = raw[bi] & 0xFF;
                    dst4096[vi] = palIds[b & 0x0F];
                    dst4096[vi + 1] = palIds[b >>> 4];
                }
            } else {
                for (int bi = 0, vi = 0; bi < 2048; bi++, vi += 2) {
                    final int b = raw[bi] & 0xFF;
                    final int o0 = b & 0x0F;
                    final int o1 = b >>> 4;
                    dst4096[vi] = palIds[o0 < palLen ? o0 : 0];
                    dst4096[vi + 1] = palIds[o1 < palLen ? o1 : 0];
                }
            }
            return;
        }
        if (bits == 8 && payLen >= SECTION_VOXELS) {
            if (palLen >= 256) {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    dst4096[i] = palIds[raw[i] & 0xFF];
                }
            } else {
                for (int i = 0; i < SECTION_VOXELS; i++) {
                    final int o = raw[i] & 0xFF;
                    dst4096[i] = palIds[o < palLen ? o : 0];
                }
            }
            return;
        }
        if (bits == 2 && payLen >= 1024) {
            for (int bi = 0, vi = 0; bi < 1024; bi++, vi += 4) {
                final int b = raw[bi] & 0xFF;
                final int o0 = b & 3;
                final int o1 = (b >>> 2) & 3;
                final int o2 = (b >>> 4) & 3;
                final int o3 = b >>> 6;
                dst4096[vi] = palIds[o0 < palLen ? o0 : 0];
                dst4096[vi + 1] = palIds[o1 < palLen ? o1 : 0];
                dst4096[vi + 2] = palIds[o2 < palLen ? o2 : 0];
                dst4096[vi + 3] = palIds[o3 < palLen ? o3 : 0];
            }
            return;
        }
        if (bits == 1 && payLen >= 512) {
            final int id0 = palIds[0];
            final int id1 = palLen > 1 ? palIds[1] : id0;
            for (int bi = 0; bi < 512; bi++) {
                final int b = raw[bi] & 0xFF;
                final int base = bi << 3;
                dst4096[base] = (b & 1) != 0 ? id1 : id0;
                dst4096[base + 1] = (b & 2) != 0 ? id1 : id0;
                dst4096[base + 2] = (b & 4) != 0 ? id1 : id0;
                dst4096[base + 3] = (b & 8) != 0 ? id1 : id0;
                dst4096[base + 4] = (b & 16) != 0 ? id1 : id0;
                dst4096[base + 5] = (b & 32) != 0 ? id1 : id0;
                dst4096[base + 6] = (b & 64) != 0 ? id1 : id0;
                dst4096[base + 7] = (b & 128) != 0 ? id1 : id0;
            }
            return;
        }
        long acc = 0L;
        int accBits = 0;
        int byteIdx = 0;
        final int mask = (1 << bits) - 1;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            while (accBits < bits) {
                final int b = byteIdx < payLen ? (raw[byteIdx++] & 0xFF) : 0;
                acc |= ((long) b) << accBits;
                accBits += 8;
            }
            final int ord = (int) acc & mask;
            dst4096[i] = palIds[ord < palLen ? ord : 0];
            acc >>>= bits;
            accBits -= bits;
        }
    }

    private int readFlatOrdinal(final int index) {
        final SlabSliceView view = this.sliceView;
        final int bits = this.flatBits & 0xFF;
        final ByteBuffer buf = view.slabBuf;
        final int base = view.payloadOffset;
        if (bits == 4) {
            return (buf.get(base + (index >>> 1)) >>> ((index & 1) << 2)) & 0xF;
        }
        if (bits == 8) {
            return buf.get(base + index) & 0xFF;
        }
        if (bits == 2) {
            return (buf.get(base + (index >>> 2)) >>> ((index & 3) << 1)) & 3;
        }
        if (bits == 1) {
            return (buf.get(base + (index >>> 3)) >>> (index & 7)) & 1;
        }
        final int bitPos = index * bits;
        final int byteIdx = bitPos >>> 3;
        final int bitOff = bitPos & 7;
        final int mask = (1 << bits) - 1;
        final int absOff = base + byteIdx;
        final int limit = base + this.payloadLength;
        if (absOff + 4 <= limit) {
            final int rawWord = buf.getInt(absOff);
            final int word = view.littleEndianBuf ? rawWord : Integer.reverseBytes(rawWord);
            return (word >>> bitOff) & mask;
        }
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
        final long globalMask = globalBits >= 32 ? DIRTY64_STATE_MASK : ((1L << globalBits) - 1L);
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                final int ord = ordinals[idx];
                final int stateId = this.paletteRuntimeIds[ord < palLen ? ord : 0];
                word |= (((long) stateId) & globalMask) << shift;
                shift += globalBits;
            }
            buffer.writeLong(word);
        }
    }

    private void writeCleanFlatBitpackWire(final FriendlyByteBuf buffer, final int globalBits, final int palLen) {
        final WireScratch scratch = WIRE_SCRATCH.get();
        scratch.invalidateDirtyCache();
        materializeOrdinals(scratch.ordinals, scratch);
        final int[] ordinals = scratch.ordinals;
        if (palLen <= 256) {
            writeIntOrdinalsWire(buffer, palLen, ordinals);
            return;
        }
        buffer.writeByte(globalBits);
        final int entriesPerLong = 64 / globalBits;
        final int numLongs = (SECTION_VOXELS + entriesPerLong - 1) / entriesPerLong;
        final long globalMask = globalBits >= 32 ? DIRTY64_STATE_MASK : ((1L << globalBits) - 1L);
        final int[] palIds = this.paletteRuntimeIds;
        int idx = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && idx < SECTION_VOXELS; e++, idx++) {
                final int ord = ordinals[idx];
                final int stateId = palIds[ord < palLen ? ord : 0];
                word |= (((long) stateId) & globalMask) << shift;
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

    void materializeRuntimeVoxelsInto(final @Nullable OffHeapDirtyOverlay overlay, final int[] dst4096) {
        final int[] palIds = this.paletteRuntimeIds;
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final SlabSliceView view = this.sliceView;
            final int payLen = this.payloadLength;
            final WireScratch scratch = WIRE_SCRATCH.get();
            final byte[] raw = scratch.ensurePayloadCapacity(payLen);
            view.slabBuf.get(view.payloadOffset, raw, 0, payLen);
            unpackFlatBytesToRuntimeIds(raw, this.flatBits & 0xFF, payLen, palIds, dst4096);
        } else {
            materializeOrdinals(dst4096);
            final int palLen = palIds.length;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = dst4096[i];
                dst4096[i] = palIds[ord < palLen ? ord : 0];
            }
        }
        if (overlay != null) {
            final MemorySegment seg = overlay.segment;
            final int ovCount = (int) OVERLAY_COUNT_VH.getAcquire(overlay);
            final int limit = overlay.linear ? Math.min(ovCount, overlay.slotCap) : overlay.slotCap;
            for (int i = 0; i < limit; i++) {
                final long entry = (long) SEG_LONG_LE_VH.getAcquire(seg, (long) i << 3);
                final int pos12 = (int) (entry >>> DIRTY64_POS_SHIFT) - 1;
                if (pos12 >= 0 && pos12 < SECTION_VOXELS) {
                    dst4096[pos12] = (int) entry;
                }
            }
        }
    }

    private int[] materializeRuntimeVoxels(final @Nullable OffHeapDirtyOverlay overlay) {
        final int[] dst = new int[SECTION_VOXELS];
        materializeRuntimeVoxelsInto(overlay, dst);
        return dst;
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

    private static long packDirtyMetaBits(final int stateId, final @Nullable BlockState state) {
        final int flags4;
        final int lightHint8;
        final long condOpaqueBit;
        if (state != null) {
            flags4 = SectionVoxelTileArena.classifyBlockState(state) & 0x0F;
            final int op = state.getLightDampening() & 0x0F;
            final int em = state.getLightEmission() & 0x0F;
            lightHint8 = (em << 4) | op;
            condOpaqueBit = ((ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState) state)
                .starlight$isConditionallyFullOpaque() ? DIRTY64_COND_OPAQUE_BIT : 0L;
        } else {
            flags4 = 0;
            lightHint8 = 0;
            condOpaqueBit = 0L;
        }
        return (((long) flags4) << DIRTY64_FLAGS_SHIFT)
            | (((long) lightHint8) << DIRTY64_LIGHT_SHIFT)
            | condOpaqueBit
            | (stateId & DIRTY64_STATE_MASK);
    }

    private void putDirty(final int pos12, final int stateId, final @Nullable BlockState state) {
        final long key = (long) (pos12 + 1);
        final long encoded = (key << DIRTY64_POS_SHIFT) | packDirtyMetaBits(stateId, state);
        final long oBit = 1L << YZX_TO_OCTANT6[pos12];
        final OffHeapDirtyOverlay ov = this.offHeapState.dirtyOverlay;

        if (ov == null) {
            // Hybrid zeroing (Fork 1): 64 B linear block skips zeroing; readers scan strictly [0..count).
            // Fails closed to a tiny heap long[] segment when the Global CAS Ledger is saturated (S-004).
            final NativeOffHeapAllocator.@Nullable NativeBlock block =
                tryAcquireDirtyOverlayBlock((long) OffHeapDirtyOverlay.LINEAR_CAP << 3);
            final OffHeapDirtyOverlay created = OffHeapDirtyOverlay.createSingle(
                block, OffHeapDirtyOverlay.LINEAR_CAP, true, 1, 1, oBit, pos12
            );
            SEG_LONG_LE_VH.set(created.segment, 0L, encoded);
            if (block != null) {
                ensureOffHeapCleanerRegistered();
            }
            this.exclusiveFlatMutable = false;
            RELEASER_DIRTY_VH.setVolatile(this.offHeapState, created);
            return;
        }

        // Epoch-gated frozenEpoch CoW (goldleaf-ADR-045 ZCR-03): zero CoW once frozenEpoch < cachedSafeEpoch.
        final long frozen = (long) OVERLAY_FROZEN_EPOCH_VH.getAcquire(ov);
        if (frozen != 0L) {
            if (frozen < QsbrReclaimer.cachedSafeEpoch()) {
                OVERLAY_FROZEN_EPOCH_VH.setRelease(ov, 0L);
            } else {
                putDirtyCoWClone(ov, pos12, key, encoded, oBit);
                return;
            }
        }

        final MemorySegment seg = ov.segment;
        if (ov.linear) {
            final int n = ov.count;
            for (int i = 0; i < n; i++) {
                final long cur = (long) SEG_LONG_LE_VH.get(seg, (long) i << 3);
                if ((cur >>> DIRTY64_POS_SHIFT) == key) {
                    SEG_LONG_LE_VH.setRelease(seg, (long) i << 3, encoded);
                    ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer confined to region TickThread
                    return;
                }
            }
            if (n < OffHeapDirtyOverlay.LINEAR_CAP) {
                SEG_LONG_LE_VH.setRelease(seg, (long) n << 3, encoded);
                OVERLAY_COUNT_VH.setRelease(ov, n + 1);
                ov.markBloomRelease(pos12);
                if ((ov.octantMask & oBit) == 0L) {
                    ov.octantMask |= oBit; // NOSONAR java:S3078 single-writer under synchronized(this)
                }
                ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer confined to region TickThread
                return;
            }
            // Spill 64 B linear block to zeroed 256 B (32-slot) Fibonacci hash table and retire old block via QSBR.
            final int hashCap = OffHeapDirtyOverlay.INITIAL_HASH_CAP;
            final long hashBytes = (long) hashCap << 3;
            final NativeOffHeapAllocator.@Nullable NativeBlock nextBlock = tryAcquireDirtyOverlayBlock(hashBytes);
            final MemorySegment nextSeg = nextBlock != null ? nextBlock.segment() : MemorySegment.ofArray(new long[hashCap]);
            if (nextBlock != null) {
                nextSeg.asSlice(0L, hashBytes).fill((byte) 0);
                ensureOffHeapCleanerRegistered();
            }
            final int nextMask = hashCap - 1;
            for (int i = 0; i < n; i++) {
                insertHashEntry64(nextSeg, nextMask, (long) SEG_LONG_LE_VH.get(seg, (long) i << 3));
            }
            insertHashEntry64(nextSeg, nextMask, encoded);
            RELEASER_DIRTY_VH.setVolatile(
                this.offHeapState,
                OffHeapDirtyOverlay.withAddedPos(ov, nextBlock, nextSeg, hashCap, false, n + 1, ov.version + 1, ov.octantMask | oBit, pos12)
            );
            if (ov.block != null) {
                QsbrReclaimer.retire(ov.block, DIRTY_OVERLAY_POOL);
            }
            return;
        }

        final int mask = ov.slotCap - 1;
        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
        while (true) {
            final long entry = (long) SEG_LONG_LE_VH.get(seg, (long) slot << 3);
            final long entryKey = entry >>> DIRTY64_POS_SHIFT;
            if (entryKey == 0L) {
                break;
            }
            if (entryKey == key) {
                SEG_LONG_LE_VH.setRelease(seg, (long) slot << 3, encoded);
                ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer confined to region TickThread
                return;
            }
            slot = (slot + 1) & mask;
        }

        final int curCount = ov.count;
        if ((curCount + 1) * 4 < ov.slotCap * 3) {
            SEG_LONG_LE_VH.setRelease(seg, (long) slot << 3, encoded);
            OVERLAY_COUNT_VH.setRelease(ov, curCount + 1);
            ov.markBloomRelease(pos12);
            if ((ov.octantMask & oBit) == 0L) {
                ov.octantMask |= oBit; // NOSONAR java:S3078 single-writer confined to region TickThread
            }
            ov.version = ov.version + 1; // NOSONAR java:S3078 single-writer confined to region TickThread
            return;
        }

        // Rehash to 2x capacity in a zeroed pooled NativeBlock (or heap fallback if over budget) and retire old block via QSBR.
        final int newCap = ov.slotCap << 1;
        final long newBytes = (long) newCap << 3;
        final NativeOffHeapAllocator.@Nullable NativeBlock nextBlock = tryAcquireDirtyOverlayBlock(newBytes);
        final MemorySegment nextSeg = nextBlock != null ? nextBlock.segment() : MemorySegment.ofArray(new long[newCap]);
        if (nextBlock != null) {
            nextSeg.asSlice(0L, newBytes).fill((byte) 0);
            ensureOffHeapCleanerRegistered();
        }
        final int nextMask = newCap - 1;
        for (int i = 0; i < ov.slotCap; i++) {
            final long entry = (long) SEG_LONG_LE_VH.get(seg, (long) i << 3);
            if ((entry >>> DIRTY64_POS_SHIFT) != 0L) {
                insertHashEntry64(nextSeg, nextMask, entry);
            }
        }
        insertHashEntry64(nextSeg, nextMask, encoded);
        RELEASER_DIRTY_VH.setVolatile(
            this.offHeapState,
            OffHeapDirtyOverlay.withAddedPos(ov, nextBlock, nextSeg, newCap, false, curCount + 1, ov.version + 1, ov.octantMask | oBit, pos12)
        );
        if (ov.block != null) {
            QsbrReclaimer.retire(ov.block, DIRTY_OVERLAY_POOL);
        }
    }

    private void putDirtyCoWClone(
        final OffHeapDirtyOverlay ov,
        final int pos12,
        final long key,
        final long encoded,
        final long oBit
    ) {
        final MemorySegment oldSeg = ov.segment;
        if (ov.linear) {
            final int n = ov.count;
            int existingIdx = -1;
            for (int i = 0; i < n; i++) {
                if (((long) SEG_LONG_LE_VH.get(oldSeg, (long) i << 3) >>> DIRTY64_POS_SHIFT) == key) {
                    existingIdx = i;
                    break;
                }
            }
            if (existingIdx >= 0 || n < OffHeapDirtyOverlay.LINEAR_CAP) {
                final NativeOffHeapAllocator.@Nullable NativeBlock nextBlock =
                    tryAcquireDirtyOverlayBlock((long) OffHeapDirtyOverlay.LINEAR_CAP << 3);
                final MemorySegment nextSeg = nextBlock != null
                    ? nextBlock.segment()
                    : MemorySegment.ofArray(new long[OffHeapDirtyOverlay.LINEAR_CAP]);
                if (nextBlock != null) {
                    ensureOffHeapCleanerRegistered();
                }
                for (int i = 0; i < n; i++) {
                    final long val = (i == existingIdx) ? encoded : (long) SEG_LONG_LE_VH.get(oldSeg, (long) i << 3);
                    SEG_LONG_LE_VH.set(nextSeg, (long) i << 3, val);
                }
                final int nextCount;
                if (existingIdx < 0) {
                    SEG_LONG_LE_VH.set(nextSeg, (long) n << 3, encoded);
                    nextCount = n + 1;
                } else {
                    nextCount = n;
                }
                RELEASER_DIRTY_VH.setVolatile(
                    this.offHeapState,
                    OffHeapDirtyOverlay.withAddedPos(ov, nextBlock, nextSeg, OffHeapDirtyOverlay.LINEAR_CAP, true, nextCount, ov.version + 1, ov.octantMask | oBit, pos12)
                );
                if (ov.block != null) {
                    QsbrReclaimer.retire(ov.block, DIRTY_OVERLAY_POOL);
                }
                return;
            }
            final int hashCap = OffHeapDirtyOverlay.INITIAL_HASH_CAP;
            final long hashBytes = (long) hashCap << 3;
            final NativeOffHeapAllocator.@Nullable NativeBlock nextBlock = tryAcquireDirtyOverlayBlock(hashBytes);
            final MemorySegment nextSeg = nextBlock != null ? nextBlock.segment() : MemorySegment.ofArray(new long[hashCap]);
            if (nextBlock != null) {
                nextSeg.asSlice(0L, hashBytes).fill((byte) 0);
                ensureOffHeapCleanerRegistered();
            }
            final int nextMask = hashCap - 1;
            for (int i = 0; i < n; i++) {
                insertHashEntry64(nextSeg, nextMask, (long) SEG_LONG_LE_VH.get(oldSeg, (long) i << 3));
            }
            insertHashEntry64(nextSeg, nextMask, encoded);
            RELEASER_DIRTY_VH.setVolatile(
                this.offHeapState,
                OffHeapDirtyOverlay.withAddedPos(ov, nextBlock, nextSeg, hashCap, false, n + 1, ov.version + 1, ov.octantMask | oBit, pos12)
            );
            if (ov.block != null) {
                QsbrReclaimer.retire(ov.block, DIRTY_OVERLAY_POOL);
            }
            return;
        }

        // Hash mode CoW clone: check whether pos12 already exists to decide count and capacity
        final int oldCap = ov.slotCap;
        final int oldMask = oldCap - 1;
        boolean exists = false;
        int probeSlot = ((pos12 * 0x9E3779B9) >>> 20) & oldMask;
        for (int p = 0; p < oldCap; p++) {
            final long cur = (long) SEG_LONG_LE_VH.get(oldSeg, (long) probeSlot << 3);
            final long curKey = cur >>> DIRTY64_POS_SHIFT;
            if (curKey == 0L) {
                break;
            }
            if (curKey == key) {
                exists = true;
                break;
            }
            probeSlot = (probeSlot + 1) & oldMask;
        }
        final int nextCount = exists ? ov.count : (ov.count + 1);
        final int nextCap = (!exists && nextCount * 4 >= oldCap * 3) ? (oldCap << 1) : oldCap;
        final long nextBytes = (long) nextCap << 3;
        final NativeOffHeapAllocator.@Nullable NativeBlock nextBlock = tryAcquireDirtyOverlayBlock(nextBytes);
        final MemorySegment nextSeg = nextBlock != null ? nextBlock.segment() : MemorySegment.ofArray(new long[nextCap]);
        if (nextBlock != null) {
            nextSeg.asSlice(0L, nextBytes).fill((byte) 0);
            ensureOffHeapCleanerRegistered();
        }
        final int nextMask = nextCap - 1;
        for (int i = 0; i < oldCap; i++) {
            final long entry = (long) SEG_LONG_LE_VH.get(oldSeg, (long) i << 3);
            final long eKey = entry >>> DIRTY64_POS_SHIFT;
            if (eKey != 0L && eKey != key) {
                insertHashEntry64(nextSeg, nextMask, entry);
            }
        }
        insertHashEntry64(nextSeg, nextMask, encoded);
        RELEASER_DIRTY_VH.setVolatile(
            this.offHeapState,
            OffHeapDirtyOverlay.withAddedPos(ov, nextBlock, nextSeg, nextCap, false, nextCount, ov.version + 1, ov.octantMask | oBit, pos12)
        );
        if (ov.block != null) {
            QsbrReclaimer.retire(ov.block, DIRTY_OVERLAY_POOL);
        }
    }

    private static void insertHashEntry64(final MemorySegment table, final int mask, final long entry) {
        final int pos12 = (int) (entry >>> DIRTY64_POS_SHIFT) - 1;
        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
        while (((long) SEG_LONG_LE_VH.get(table, (long) slot << 3) >>> DIRTY64_POS_SHIFT) != 0L) {
            slot = (slot + 1) & mask;
        }
        SEG_LONG_LE_VH.set(table, (long) slot << 3, entry);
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
        THREAD_BACKING_SCRATCH.remove();
    }
}
