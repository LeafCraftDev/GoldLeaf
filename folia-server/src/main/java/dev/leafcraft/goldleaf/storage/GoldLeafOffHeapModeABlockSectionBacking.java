package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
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
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-017
 * @trace S-002, S-004, F-001
 */
public final class GoldLeafOffHeapModeABlockSectionBacking implements ColdSectionBackingSpi<BlockState> {

    public static final int SECTION_VOXELS = LcaModeABlockSection.SECTION_VOXELS;
    private static final int STATE_ID_MASK = 0x7FFFF;
    private static final int INITIAL_DIRTY_TABLE_CAP = 16;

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

    private static final class ReadCache {
        private static final int SETS = 1024;
        private static final int WAYS = 4;
        private static final int SLOTS = SETS << 2; // 4,096 slots, 4-way set-associative (lazily allocated)
        private static final int RECENT_SETS = 512;
        private static final int PROMOTE_HIT_THRESHOLD = 8;

        private java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> @Nullable [] owners;
        private byte @Nullable [][] grids;
        private byte @Nullable [] evictWay;
        private final int[] recentHashes = new int[RECENT_SETS << 1];
        private final byte[] recentCounts = new byte[RECENT_SETS << 1];
        private final int[] chunkBase = new int[64];
        private byte[] payloadBytes = new byte[4096];
        private int recentToggle;
        private long promoteCount;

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

        byte @Nullable [] lookup(final GoldLeafOffHeapModeABlockSectionBacking owner) {
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking>[] own = this.owners;
            if (own == null) {
                return null;
            }
            final int h = System.identityHashCode(owner);
            final int base = ((h ^ (h >>> 16)) & (SETS - 1)) << 2;
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> r0 = own[base];
            if (r0 != null && r0.refersTo(owner)) {
                return this.grids[base];
            }
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> r1 = own[base + 1];
            if (r1 != null && r1.refersTo(owner)) {
                return this.grids[base + 1];
            }
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> r2 = own[base + 2];
            if (r2 != null && r2.refersTo(owner)) {
                return this.grids[base + 2];
            }
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> r3 = own[base + 3];
            if (r3 != null && r3.refersTo(owner)) {
                return this.grids[base + 3];
            }
            return null;
        }

        byte @Nullable [] tryPromote(final GoldLeafOffHeapModeABlockSectionBacking owner) {
            final int h = System.identityHashCode(owner);
            final int tag = h == 0 ? 1 : h;
            final int rBase = ((h ^ (h >>> 9)) & (RECENT_SETS - 1)) << 1;
            final int rSlot;
            if (this.recentHashes[rBase] == tag) {
                rSlot = rBase;
            } else if (this.recentHashes[rBase + 1] == tag) {
                rSlot = rBase + 1;
            } else {
                final int insertSlot;
                if (this.recentHashes[rBase] == 0) {
                    insertSlot = rBase;
                } else if (this.recentHashes[rBase + 1] == 0) {
                    insertSlot = rBase + 1;
                } else {
                    final int way = this.recentToggle & 1;
                    this.recentToggle++;
                    insertSlot = rBase + way;
                }
                this.recentHashes[insertSlot] = tag;
                this.recentCounts[insertSlot] = 1;
                return null;
            }
            final int hits = (this.recentCounts[rSlot] & 0xFF) + 1;
            if (hits < PROMOTE_HIT_THRESHOLD) {
                this.recentCounts[rSlot] = (byte) hits;
                return null;
            }
            this.recentHashes[rSlot] = 0;
            this.recentCounts[rSlot] = 0;
            java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking>[] own = this.owners;
            if (own == null) {
                @SuppressWarnings("unchecked")
                final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking>[] initOwners =
                    new java.lang.ref.WeakReference[SLOTS];
                own = initOwners;
                this.owners = own;
                this.grids = new byte[SLOTS][];
                this.evictWay = new byte[SETS];
            }
            final int set = (h ^ (h >>> 16)) & (SETS - 1);
            final int base = set << 2;
            int slot = -1;
            for (int w = 0; w < WAYS; w++) {
                final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> ref = own[base + w];
                if (ref == null || ref.refersTo(null)) {
                    slot = base + w;
                    break;
                }
            }
            if (slot < 0) {
                final int way = this.evictWay[set] & 3;
                this.evictWay[set] = (byte) ((way + 1) & 3);
                slot = base + way;
            }
            byte[] grid = this.grids[slot];
            if (grid == null) {
                grid = new byte[SECTION_VOXELS];
                this.grids[slot] = grid;
            }
            owner.materializeOrdinalBytes(grid, this);
            own[slot] = new java.lang.ref.WeakReference<>(owner);
            this.promoteCount++;
            return grid;
        }

        void clearForTest() {
            if (this.owners != null) {
                Arrays.fill(this.owners, null);
            }
            if (this.evictWay != null) {
                Arrays.fill(this.evictWay, (byte) 0);
            }
            Arrays.fill(this.recentHashes, 0);
            Arrays.fill(this.recentCounts, (byte) 0);
            this.promoteCount = 0L;
        }
    }

    private static final ThreadLocal<ReadCache> READ_CACHE = ThreadLocal.withInitial(ReadCache::new);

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
        int @Nullable [] cachedDirtyTable;
        int cachedDirtyCount = -1;
        int cachedDistinctLen = -1;

        void invalidateDirtyCache() {
            this.cachedDirtyOwner = null;
            this.cachedDirtyTable = null;
            this.cachedDirtyCount = -1;
            this.cachedDistinctLen = -1;
        }

        boolean matchesDirtyCache(
            final GoldLeafOffHeapModeABlockSectionBacking owner,
            final int[] table,
            final int dirtyCount
        ) {
            final java.lang.ref.WeakReference<GoldLeafOffHeapModeABlockSectionBacking> ref = this.cachedDirtyOwner;
            return ref != null
                && ref.refersTo(owner)
                && this.cachedDirtyTable == table
                && this.cachedDirtyCount == dirtyCount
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

    private final GoldLeafActivePinnedArena.@Nullable ActiveSlab slab;
    @SuppressWarnings("unused")
    private final Cleaner.@Nullable Cleanable slabLease;
    private final ByteBuffer slabBuf;
    private final boolean littleEndianBuf;
    private final int payloadOffset;
    private final int payloadLength;
    private final byte curveId;
    private final byte blockMode;
    private final byte flatBits;
    private final byte activeSlabMask4;
    private final long octreeMask64;
    private final BlockState[] palette;
    private final int[] paletteRuntimeIds;
    private final short[] containerOffsets;
    private final int @Nullable [] precomputedPaletteVoxelCounts;
    private final boolean allPaletteOpaqueNonEmitting;
    private final boolean allPaletteTransparentNonEmitting;
    private final boolean anyPaletteLightEmitting;
    private final int hotPromoteDirtyThreshold;
    private final IntFunction<BlockState> stateById;
    private final ToIntFunction<BlockState> idByState;
    private final @Nullable String worldId;

    private volatile int @Nullable [] dirtyTable;
    private final AtomicInteger dirtyCount = new AtomicInteger();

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
        this.slab = slab;
        this.slabBuf = Objects.requireNonNull(slabBuf, "slabBuf");
        this.littleEndianBuf = slabBuf.order() == ByteOrder.LITTLE_ENDIAN;
        this.payloadOffset = payloadOffset;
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
        this.stateById = Objects.requireNonNull(stateById, "stateById");
        this.idByState = Objects.requireNonNull(idByState, "idByState");
        this.worldId = worldId;
        this.slabLease = slab != null ? slab.retain(this) : null;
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
        return new GoldLeafOffHeapModeABlockSectionBacking(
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
        return new GoldLeafOffHeapModeABlockSectionBacking(
            slab,
            slabBuf,
            payloadOffset,
            payloadLength,
            CURVE_YZX,
            BLOCK_MODE_FLAT_BITPACK,
            flatBits,
            -1L,
            palette,
            paletteRuntimeIds,
            EMPTY_SHORTS,
            null,
            resolveConfiguredHotPromoteThreshold(),
            Block::stateById,
            Block::getId,
            worldId
        );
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
        if (counts == null || counts.length != this.palette.length || this.dirtyCount.get() != 0) {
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

    public GoldLeafActivePinnedArena.@Nullable ActiveSlab activeSlab() {
        return this.slab;
    }

    public int payloadOffset() {
        return this.payloadOffset;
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
        return this.slab == null;
    }

    /**
     * Returns {@code true} in O(1) when every block state in this clean section is fully opaque
     * ({@code lightBlock == 15}), non-shape-occluding, and non-light-emitting.
     */
    public boolean isAllOpaqueNonEmitting() {
        return this.allPaletteOpaqueNonEmitting && this.dirtyCount.get() == 0;
    }

    /**
     * Returns {@code true} in O(1) when every block state in this clean section is fully
     * transparent ({@code lightBlock == 0}), non-shape-occluding, and non-light-emitting.
     */
    public boolean isAllTransparentNonEmitting() {
        return this.allPaletteTransparentNonEmitting && this.dirtyCount.get() == 0;
    }

    /**
     * Returns {@code true} if any state in the base palette emits light or the section has dirty
     * edits that may have introduced a light emitter.
     */
    public boolean hasAnyLightEmitter() {
        return this.anyPaletteLightEmitting || this.dirtyCount.get() != 0;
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

    /**
     * Returns a zero-copy {@link ByteBuffer} slice of this section's Mode A payload.
     */
    public ByteBuffer sliceDirectPayloadBuffer() {
        return this.slabBuf.slice(this.payloadOffset, this.payloadLength);
    }

    /**
     * Emits a zero-copy {@link LcaModeABlockSection.DirectModeASectionRef} for ordered vectored
     * {@code FileChannel.write(ByteBuffer[])} gather writes ({@code goldleaf-ADR-030}). Performs
     * zero {@code byte[]} allocations or copies.
     */
    public LcaModeABlockSection.DirectModeASectionRef toDirectModeASectionRef() {
        return new LcaModeABlockSection.DirectModeASectionRef(
            this.curveId & 3,
            this.blockMode & 3,
            this.flatBits & 0xFF,
            this.octreeMask64,
            this.paletteRuntimeIds.length,
            this.slabBuf,
            this.payloadOffset,
            this.payloadLength
        );
    }

    /**
     * Pins the backing GPU slab (if any) for the duration of a vectored gather write
     * ({@code S-002}). Disk-read off-heap backings keep their {@link ByteBuffer} alive via
     * {@link LcaModeABlockSection.DirectModeASectionRef} and return {@code true}.
     */
    public boolean tryPinForGatherWrite() {
        final GoldLeafActivePinnedArena.ActiveSlab active = this.slab;
        return active == null || active.tryPinForIo();
    }

    /**
     * Releases the gather-write I/O pin acquired via {@link #tryPinForGatherWrite()}.
     */
    public void releaseGatherWritePin() {
        final GoldLeafActivePinnedArena.ActiveSlab active = this.slab;
        if (active != null) {
            active.releaseIoPin();
        }
    }

    public static long totalMaterializedCopiesForTest() {
        return TOTAL_MATERIALIZED_COPIES.get();
    }

    public static void resetMaterializedCopiesForTest() {
        TOTAL_MATERIALIZED_COPIES.set(0L);
    }

    public static long threadReadCachePromoteCountForTest() {
        return READ_CACHE.get().promoteCount;
    }

    public static void clearThreadReadCacheForTest() {
        READ_CACHE.get().clearForTest();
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
        final byte[] compactCopy = new byte[this.payloadLength];
        this.slabBuf.get(this.payloadOffset, compactCopy, 0, this.payloadLength);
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
        this.slabBuf.get(this.payloadOffset, out, pos, this.payloadLength);
        return out;
    }

    public int[] exportDirtyOverlayEntries() {
        final int[] table = this.dirtyTable;
        final int count = this.dirtyCount.get();
        if (table == null || count <= 0) {
            return new int[0];
        }
        final int[] out = new int[count];
        int n = 0;
        for (final int entry : table) {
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
        final int[] table = this.dirtyTable;
        if (table == null || this.dirtyCount.get() == 0) {
            return null;
        }
        return materializeRuntimeVoxels(table);
    }

    public synchronized GoldLeafModeABlockSectionBacking.@Nullable CompactionResult compactDirtyOffThread() {
        final int[] table = this.dirtyTable;
        if (table == null || this.dirtyCount.get() == 0) {
            return null;
        }
        final int[] voxels = materializeRuntimeVoxels(table);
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
        final int[] table = this.dirtyTable;
        if (table != null && this.dirtyCount.get() > 0) {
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
        final int[] table = this.dirtyTable;
        if (table != null) {
            final int overrideId = lookupDirty(table, pos12);
            if (overrideId >= 0) {
                final BlockState st = this.stateById.apply(overrideId);
                return st != null ? st : this.palette[0];
            }
        }
        final int ord = queryVoxelOrdinal(pos12);
        return this.palette[ord < this.palette.length ? ord : 0];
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
        final int[] table = this.dirtyTable;
        if (table != null) {
            for (final int entry : table) {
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
        final int[] table = this.dirtyTable;
        if ((table == null || this.dirtyCount.get() == 0)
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
        if (table == null || this.dirtyCount.get() == 0) {
            for (int i = 0; i < palLen; i++) {
                if (counts[i] > 0) {
                    output.accept(this.palette[i], counts[i]);
                }
            }
            return;
        }
        final int[] extraIds = new int[Math.max(4, this.dirtyCount.get())];
        final int[] extraCounts = new int[extraIds.length];
        int extraLen = 0;

        for (final int entry : table) {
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
        final int[] table = this.dirtyTable;
        if (table == null || this.dirtyCount.get() == 0) {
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
            final int limit = this.payloadOffset + this.payloadLength;
            for (int i = 0; i < this.containerOffsets.length; i++) {
                if (!matching[i + 1]) {
                    continue;
                }
                emitContainerCoordinates(
                    this.slabBuf,
                    this.littleEndianBuf,
                    this.payloadOffset + (this.containerOffsets[i] & 0x7FFF),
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
        final int[] voxels = materializeRuntimeVoxels(table);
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
        final int[] table = this.dirtyTable;
        final int currentDirty = table != null ? this.dirtyCount.get() : 0;
        if (table == null || currentDirty == 0) {
            return computeCleanWireSize(globalBits);
        }
        final WireScratch scratch = WIRE_SCRATCH.get();
        final int distinctLen = prepareDirtyWire(scratch, table, currentDirty);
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
    public void writeVanilla(final FriendlyByteBuf buffer, final IdMap<BlockState> globalMap) {
        final int globalBits = resolveGlobalPaletteBits(globalMap);
        final int[] table = this.dirtyTable;
        final int currentDirty = table != null ? this.dirtyCount.get() : 0;
        if (table == null || currentDirty == 0) {
            writeCleanWire(buffer, globalBits);
            return;
        }
        final WireScratch scratch = WIRE_SCRATCH.get();
        final int distinctLen = prepareDirtyWire(scratch, table, currentDirty);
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

    private int prepareDirtyWire(final WireScratch scratch, final int[] table, final int currentDirty) {
        if (scratch.matchesDirtyCache(this, table, currentDirty)) {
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
        for (final int entry : table) {
            if (entry != 0) {
                final int pos12 = (entry >>> 19) - 1;
                if (pos12 >= 0 && pos12 < SECTION_VOXELS) {
                    voxels[pos12] = entry & STATE_ID_MASK;
                }
            }
        }
        final int distinctLen = scratch.buildDistinctTable();
        scratch.cachedDirtyOwner = new java.lang.ref.WeakReference<>(this);
        scratch.cachedDirtyTable = table;
        scratch.cachedDirtyCount = currentDirty;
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
        final int[] table = this.dirtyTable;
        if (table == null || this.dirtyCount.get() == 0) {
            final int[] ordinals = new int[SECTION_VOXELS];
            materializeOrdinals(ordinals);
            final int palLen = this.palette.length;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = ordinals[i];
                destination.set(i, this.palette[ord < palLen ? ord : 0]);
            }
            return;
        }
        final int[] voxels = materializeRuntimeVoxels(table);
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
        return this.dirtyCount.get();
    }

    @Override
    public boolean shouldPromoteToHotMutable() {
        final int threshold = this.hotPromoteDirtyThreshold;
        return threshold > 0 && this.dirtyCount.get() >= threshold;
    }

    @Override
    public boolean tryDemoteCleanToCold() {
        return false;
    }

    @Override
    public synchronized ColdSectionBackingSpi<BlockState> snapshotCopy() {
        final GoldLeafOffHeapModeABlockSectionBacking copy = new GoldLeafOffHeapModeABlockSectionBacking(
            this.slab,
            this.slabBuf,
            this.payloadOffset,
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
        final int[] table = this.dirtyTable;
        final int currentDirtyCount = this.dirtyCount.get();
        if (table != null && currentDirtyCount > 0) {
            copy.dirtyTable = Arrays.copyOf(table, table.length);
            copy.dirtyCount.set(currentDirtyCount);
        }
        return copy;
    }

    @Override
    public void releaseSnapshotLease() {
        if (this.slabLease != null) {
            this.slabLease.clean();
        }
    }

    public int queryVoxelOrdinal(final int yzx) {
        final int pos12 = yzx & 0xFFF;
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final int ord = readFlatOrdinal(pos12);
            return ord < this.paletteRuntimeIds.length ? ord : 0;
        }
        if (((this.octreeMask64 >>> YZX_TO_OCTANT6[pos12]) & 1L) == 0L) {
            return 0;
        }
        final ReadCache cache = READ_CACHE.get();
        if (this.paletteRuntimeIds.length <= 256) {
            final byte[] cached = cache.lookup(this);
            if (cached != null) {
                return cached[pos12] & 0xFF;
            }
            final byte[] promoted = cache.tryPromote(this);
            if (promoted != null) {
                return promoted[pos12] & 0xFF;
            }
        }
        final int activeIdx = mapYzxToActiveCurveIdx(pos12);
        if (activeIdx < 0) {
            return 0;
        }
        final byte[] raw = copyPayloadToScratch(cache);
        final int limit = this.payloadLength;
        for (int i = 0; i < this.containerOffsets.length; i++) {
            final int off = this.containerOffsets[i] & 0x7FFF;
            if (containerContains(raw, off, limit, activeIdx)) {
                return i + 1;
            }
        }
        return 0;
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
        final int limit = this.payloadOffset + this.payloadLength;
        int minoritySum = 0;
        for (int i = 0; i < this.containerOffsets.length; i++) {
            final int c = countContainer(
                this.slabBuf,
                this.littleEndianBuf,
                this.payloadOffset + (this.containerOffsets[i] & 0x7FFF),
                limit
            );
            outCounts[i + 1] = c;
            minoritySum += c;
        }
        outCounts[0] = Math.max(0, SECTION_VOXELS - minoritySum);
    }

    private byte[] copyPayloadToScratch(final WireScratch scratch) {
        final byte[] raw = scratch.ensurePayloadCapacity(this.payloadLength);
        this.slabBuf.get(this.payloadOffset, raw, 0, this.payloadLength);
        return raw;
    }

    private byte[] copyPayloadToScratch(final ReadCache cache) {
        final byte[] raw = cache.ensurePayloadCapacity(this.payloadLength);
        this.slabBuf.get(this.payloadOffset, raw, 0, this.payloadLength);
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

    private void materializeOrdinalBytes(final byte[] outYzx4096, final ReadCache cache) {
        if ((this.blockMode & 3) == BLOCK_MODE_FLAT_BITPACK) {
            final int palLen = this.paletteRuntimeIds.length;
            for (int i = 0; i < SECTION_VOXELS; i++) {
                final int ord = readFlatOrdinal(i);
                outYzx4096[i] = (byte) (ord < palLen ? ord : 0);
            }
            return;
        }
        Arrays.fill(outYzx4096, (byte) 0);
        final int cId = this.curveId & 3;
        final int[] curveToYzx = CURVE_TO_YZX[cId];
        final int[] chunkBase = fillChunkBase(cId, this.octreeMask64, cache.chunkBase);
        final int chunkShift = (cId == CURVE_H3) ? 6 : 10;
        final int chunkMask = (1 << chunkShift) - 1;
        final byte[] raw = copyPayloadToScratch(cache);
        final int limit = this.payloadLength;
        for (int i = 0; i < this.containerOffsets.length; i++) {
            final byte ord = (byte) (i + 1);
            emitContainerToBytes(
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
        final int bits = this.flatBits & 0xFF;
        final int base = this.payloadOffset;
        if (bits == 1) {
            return (this.slabBuf.get(base + (index >>> 3)) >>> (index & 7)) & 1;
        }
        if (bits == 2) {
            return (this.slabBuf.get(base + (index >>> 2)) >>> ((index & 3) << 1)) & 3;
        }
        if (bits == 4) {
            return (this.slabBuf.get(base + (index >>> 1)) >>> ((index & 1) << 2)) & 0xF;
        }
        if (bits == 8) {
            return this.slabBuf.get(base + index) & 0xFF;
        }
        final int bitPos = index * bits;
        final int byteIdx = bitPos >>> 3;
        final int bitOff = bitPos & 7;
        final int mask = (1 << bits) - 1;
        final int absOff = base + byteIdx;
        final int limit = base + this.payloadLength;
        int word = this.slabBuf.get(absOff) & 0xFF;
        if (absOff + 1 < limit) {
            word |= (this.slabBuf.get(absOff + 1) & 0xFF) << 8;
        }
        if (absOff + 2 < limit) {
            word |= (this.slabBuf.get(absOff + 2) & 0xFF) << 16;
        }
        if (absOff + 3 < limit) {
            word |= (this.slabBuf.get(absOff + 3) & 0xFF) << 24;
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
            final byte[] cached = READ_CACHE.get().lookup(this);
            if (cached != null) {
                writeByteOrdinalsWire(buffer, palLen, cached);
                return;
            }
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

    private int[] materializeRuntimeVoxels(final int @Nullable [] table) {
        final int[] ordinals = new int[SECTION_VOXELS];
        materializeOrdinals(ordinals);
        final int palLen = this.paletteRuntimeIds.length;
        for (int i = 0; i < SECTION_VOXELS; i++) {
            final int ord = ordinals[i];
            ordinals[i] = this.paletteRuntimeIds[ord < palLen ? ord : 0];
        }
        if (table != null) {
            for (final int entry : table) {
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

    private static boolean containerContains(
        final byte[] buf,
        int pos,
        final int limit,
        final int target
    ) {
        final int word16 = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
        pos += 2;
        final int tag = (word16 >>> 14) & 3;
        final int countOrIdx = word16 & 0x3FFF;
        if (tag == TAG_SINGLETON) {
            final int subTag = (countOrIdx >>> 12) & 3;
            final int idx12 = countOrIdx & 0x0FFF;
            if (subTag == 0) {
                return target == idx12;
            }
            if (subTag == 1) {
                final int runLen = (buf[pos] & 0xFF) + 2;
                return target >= idx12 && target < idx12 + runLen;
            }
            if (subTag == 2) {
                final int runLen = (((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF)) + 2;
                return target >= idx12 && target < idx12 + runLen;
            }
            final int lens = buf[pos++] & 0xFF;
            final int runLen0 = (lens >>> 4) + 1;
            final int runLen1 = (lens & 0x0F) + 1;
            int adjGap = buf[pos++] & 0xFF;
            if (adjGap >= 240) {
                adjGap = ((adjGap & 0x0F) << 8) | (buf[pos] & 0xFF);
            }
            final int end0 = idx12 + runLen0;
            if (target >= idx12 && target < end0) {
                return true;
            }
            final int start1 = end0 + 1 + adjGap;
            return target >= start1 && target < start1 + runLen1;
        }
        if (tag == TAG_BITMAP) {
            final int w = target >>> 6;
            final int bit = target & 63;
            if (countOrIdx == 512 || (countOrIdx & 0x1000) != 0) {
                final int byteLen = (countOrIdx == 512) ? 512 : (countOrIdx & 0x0FFF);
                if (w >= (byteLen >>> 3)) {
                    return false;
                }
                final long bits64 = readLongBE(buf, pos + (w << 3));
                return ((bits64 >>> bit) & 1L) != 0L;
            }
            final long wordMask64 = readLongBE(buf, pos);
            if (((wordMask64 >>> w) & 1L) == 0L) {
                return false;
            }
            final int rank = Long.bitCount(wordMask64 & ((1L << w) - 1L));
            final long bits64 = readLongBE(buf, pos + 8 + (rank << 3));
            return ((bits64 >>> bit) & 1L) != 0L;
        }
        if (tag == TAG_DELTA_ARRAY) {
            int cursor = 0;
            for (int r = 0; r < countOrIdx; r++) {
                int adjGap = buf[pos++] & 0xFF;
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | (buf[pos++] & 0xFF);
                }
                cursor += (r == 0) ? adjGap : (adjGap + 1);
                if (cursor >= target) {
                    return cursor == target;
                }
                cursor++;
            }
            return false;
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
            if (target < cursor) {
                return false;
            }
            final int runEnd = cursor + lenM1 + 1;
            if (target < runEnd) {
                return true;
            }
            cursor = runEnd;
        }
        return false;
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

    private static void emitContainerToBytes(
        final byte[] buf,
        int pos,
        final int limit,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final byte[] outYzx,
        final byte ord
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
                emitRunToBytes(idx12, idx12 + runLen, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
            } else {
                final int lens = buf[pos++] & 0xFF;
                final int runLen0 = (lens >>> 4) + 1;
                final int runLen1 = (lens & 0x0F) + 1;
                int adjGap = buf[pos++] & 0xFF;
                if (adjGap >= 240) {
                    adjGap = ((adjGap & 0x0F) << 8) | (buf[pos] & 0xFF);
                }
                final int end0 = idx12 + runLen0;
                emitRunToBytes(idx12, end0, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
                final int start1 = end0 + 1 + adjGap;
                emitRunToBytes(start1, start1 + runLen1, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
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
            emitRunToBytes(cursor, runEnd, curveToYzx, chunkBase, chunkShift, chunkMask, outYzx, ord);
            cursor = runEnd;
        }
    }

    private static void emitRunToBytes(
        final int start,
        final int end,
        final int[] curveToYzx,
        final int @Nullable [] chunkBase,
        final int chunkShift,
        final int chunkMask,
        final byte[] outYzx,
        final byte ord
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

    private static int lookupDirty(final int[] table, final int pos12) {
        final int mask = table.length - 1;
        final int key = pos12 + 1;
        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
        while (true) {
            final int entry = table[slot];
            if (entry == 0) {
                return -1;
            }
            if ((entry >>> 19) == key) {
                return entry & STATE_ID_MASK;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void putDirtyLocked(final int pos12, final int stateId) {
        int[] table = this.dirtyTable;
        if (table == null) {
            table = new int[INITIAL_DIRTY_TABLE_CAP];
            this.dirtyTable = table;
        } else if ((this.dirtyCount.get() + 1) * 4 >= table.length * 3) {
            table = rehashDirtyTable(table);
            this.dirtyTable = table;
        }
        final int mask = table.length - 1;
        final int key = pos12 + 1;
        final int encoded = (key << 19) | (stateId & STATE_ID_MASK);
        int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
        while (true) {
            final int entry = table[slot];
            if (entry == 0) {
                table[slot] = encoded;
                this.dirtyCount.incrementAndGet();
                return;
            }
            if ((entry >>> 19) == key) {
                table[slot] = encoded;
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    private static int[] rehashDirtyTable(final int[] oldTable) {
        final int newCap = oldTable.length << 1;
        final int[] newTable = new int[newCap];
        final int mask = newCap - 1;
        for (final int entry : oldTable) {
            if (entry == 0) {
                continue;
            }
            final int pos12 = (entry >>> 19) - 1;
            int slot = ((pos12 * 0x9E3779B9) >>> 20) & mask;
            while (newTable[slot] != 0) {
                slot = (slot + 1) & mask;
            }
            newTable[slot] = entry;
        }
        return newTable;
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
}
