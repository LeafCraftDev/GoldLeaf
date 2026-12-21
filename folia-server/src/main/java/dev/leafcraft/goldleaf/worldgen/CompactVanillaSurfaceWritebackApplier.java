package dev.leafcraft.goldleaf.worldgen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Parallel CPU writeback applier for {@link CompactVanillaSurfaceWritebackBuffer} outputs produced
 * by the fused vanilla-exact GPU {@code fill_vanilla_surface_batch_u8} kernel.
 *
 * <p>Hydrates each {@link LevelChunkSection} from the {@code uint8} block palette and updates
 * {@code WORLD_SURFACE_WG} and {@code OCEAN_FLOOR_WG} heightmaps.</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002
 */
public final class CompactVanillaSurfaceWritebackApplier {

    private static final class ApplyScratch {
        final int[] surfPendingRow = new int[16];
        final int[] oceanPendingRow = new int[16];
        final java.util.ArrayList<BlockState> localPalette = new java.util.ArrayList<>(16);
        final boolean[] localSurfOpaque = new boolean[16];
        final boolean[] localOceanOpaque = new boolean[16];
        final long[] packed4Bit = new long[256];
        byte[] sectionVoxels;
        int[] globalToLocal;
        ByteBuffer flatScratchBuf;
        ByteBuffer flat8ScratchBuf;

        ByteBuffer ensureFlatScratchBuf() {
            if (this.flatScratchBuf == null) {
                this.flatScratchBuf = ByteBuffer.allocateDirect(2048).order(ByteOrder.LITTLE_ENDIAN);
            }
            return this.flatScratchBuf;
        }

        ByteBuffer ensureFlat8ScratchBuf() {
            if (this.flat8ScratchBuf == null) {
                this.flat8ScratchBuf = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN);
            }
            return this.flat8ScratchBuf;
        }
    }

    private static final ThreadLocal<ApplyScratch> APPLY_SCRATCH = ThreadLocal.withInitial(ApplyScratch::new);

    private static final class PaletteMeta {
        final BlockState[] palette;
        final boolean[] surfOpaque;
        final boolean[] oceanOpaque;
        final boolean[] motionDiff;
        final boolean[] isFluidArr;
        final boolean[] isTickingFluidArr;

        PaletteMeta(final BlockState[] palette) {
            this.palette = palette;
            final int len = palette.length;
            this.surfOpaque = new boolean[len];
            this.oceanOpaque = new boolean[len];
            this.motionDiff = new boolean[len];
            this.isFluidArr = new boolean[len];
            this.isTickingFluidArr = new boolean[len];
            final var surfPred = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
            final var oceanPred = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
            final var mbPred = Heightmap.Types.MOTION_BLOCKING.isOpaque();
            final var mbNoLeavesPred = Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque();
            for (int i = 1; i < len; i++) {
                final BlockState st = palette[i];
                if (!st.isAir()) {
                    final boolean surf = surfPred.test(st);
                    this.surfOpaque[i] = surf;
                    this.oceanOpaque[i] = oceanPred.test(st);
                    this.motionDiff[i] = (mbPred.test(st) != surf) || (mbNoLeavesPred.test(st) != surf);
                    final var fs = st.getFluidState();
                    if (!fs.isEmpty()) {
                        this.isFluidArr[i] = true;
                        this.isTickingFluidArr[i] = fs.isRandomlyTicking();
                    }
                }
            }
        }
    }

    private static volatile PaletteMeta cachedPaletteMeta;

    private static PaletteMeta getPaletteMeta(final BlockState[] blockPalette) {
        final PaletteMeta cached = cachedPaletteMeta;
        if (cached != null && cached.palette == blockPalette) {
            return cached;
        }
        final PaletteMeta fresh = new PaletteMeta(blockPalette);
        cachedPaletteMeta = fresh;
        return fresh;
    }

    private CompactVanillaSurfaceWritebackApplier() {
    }

    public static void applyToChunk(
        final ChunkAccess chunk,
        final CompactVanillaSurfaceWritebackBuffer buffer,
        final int batchIndex,
        final int bottomSectionIndex,
        final int sectionCount,
        final BlockState[] blockPalette
    ) {
        applyToChunk(chunk, buffer, batchIndex, bottomSectionIndex, sectionCount, blockPalette, false);
    }

    public static void applyToChunk(
        final ChunkAccess chunk,
        final CompactVanillaSurfaceWritebackBuffer buffer,
        final int batchIndex,
        final int bottomSectionIndex,
        final int sectionCount,
        final BlockState[] blockPalette,
        final boolean primePostTerrainHeightmaps
    ) {
        applyToChunkReturningMotionDiff(
            chunk, buffer, batchIndex, bottomSectionIndex, sectionCount, blockPalette, primePostTerrainHeightmaps
        );
    }

    public static boolean applyToChunkReturningMotionDiff(
        final ChunkAccess chunk,
        final CompactVanillaSurfaceWritebackBuffer buffer,
        final int batchIndex,
        final int bottomSectionIndex,
        final int sectionCount,
        final BlockState[] blockPalette,
        final boolean primePostTerrainHeightmaps
    ) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(buffer, "buffer");
        Objects.requireNonNull(blockPalette, "blockPalette");

        final Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        final Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        final boolean compactStream = buffer.isCompactStreamActive();
        final dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.ActiveSlab activeSlab = buffer.activeSlab();
        final ByteBuffer voxelsBuf = buffer.activeVoxelsBuffer();
        final int baseSection = batchIndex * sectionCount;
        final ApplyScratch scratch = APPLY_SCRATCH.get();
        byte[] sectionVoxels = scratch.sectionVoxels;
        int[] globalToLocal = scratch.globalToLocal;

        final PaletteMeta meta = getPaletteMeta(blockPalette);
        final int palLen = blockPalette.length;
        final boolean[] surfOpaque = meta.surfOpaque;
        final boolean[] oceanOpaque = meta.oceanOpaque;
        final boolean[] motionDiff = meta.motionDiff;
        final boolean[] isFluidArr = meta.isFluidArr;
        final boolean[] isTickingFluidArr = meta.isTickingFluidArr;
        boolean chunkHasMotionDiff = false;
        final int[] surfPendingRow = scratch.surfPendingRow;
        final int[] oceanPendingRow = scratch.oceanPendingRow;
        int surfRemaining;
        int oceanRemaining;
        if (buffer.hasGpuHeightmaps() && palLen <= 64) {
            final ByteBuffer hmBuf = buffer.heightmapsDirectBuffer();
            final int hmOff = batchIndex * CompactVanillaSurfaceWritebackBuffer.HEIGHTMAP_BYTES_PER_CHUNK;
            worldSurface.goldleaf$installFromGpuRelHeights(hmBuf, hmOff);
            oceanFloor.goldleaf$installFromGpuRelHeights(hmBuf, hmOff + 512);
            surfRemaining = 0;
            oceanRemaining = 0;
        } else {
            java.util.Arrays.fill(surfPendingRow, 0xFFFF);
            java.util.Arrays.fill(oceanPendingRow, 0xFFFF);
            surfRemaining = 256;
            oceanRemaining = 256;
        }
        final java.util.ArrayList<BlockState> localPalette = scratch.localPalette;
        final boolean[] localSurfOpaque = scratch.localSurfOpaque;
        final boolean[] localOceanOpaque = scratch.localOceanOpaque;
        final boolean useDirectFlatColdBacking = isDirectFlatColdBackingEnabled();
        final boolean isProtoChunk = chunk instanceof net.minecraft.world.level.chunk.ProtoChunk;
        final dev.leafcraft.goldleaf.storage.GoldLeafChunkOffHeapLeaseGroup chunkLeaseGroup =
            useDirectFlatColdBacking ? dev.leafcraft.goldleaf.storage.GoldLeafChunkOffHeapLeaseGroup.getOrCreateForChunk(chunk) : null;

        for (int s = sectionCount - 1; s >= 0; s--) {
            final int globalSection = baseSection + s;
            final int nonEmpty = buffer.readNonEmptyCount(globalSection);
            if (nonEmpty == 0) {
                continue;
            }
            final int chunkSecIdx = bottomSectionIndex + s;
            final LevelChunkSection section = chunk.getSection(chunkSecIdx);
            final int sectionMinY = chunk.getSectionYFromSectionIndex(chunkSecIdx) << 4;
            final int sectionMode = buffer.readSectionMode(globalSection);

            if (sectionMode == CompactVanillaSurfaceWritebackBuffer.MODE_UNIFORM) {
                final int code = buffer.readUniformCode(globalSection);
                if (code == 0 || code >= palLen) {
                    continue;
                }
                final BlockState state = blockPalette[code];
                if (state.isAir()) {
                    continue;
                }
                final boolean isFluid = isFluidArr[code];
                if (motionDiff[code]) {
                    chunkHasMotionDiff = true;
                }
                final short nonEmptyCnt = (short) 4096;
                final short fluidCnt = isFluid ? (short) 4096 : (short) 0;
                final short tickingFluidCnt = isTickingFluidArr[code] ? (short) 4096 : (short) 0;
                if (!section.paper$installUniformBlockSection(state, nonEmptyCnt, fluidCnt, tickingFluidCnt)) {
                    for (int ly = 15; ly >= 0; ly--) {
                        for (int lz = 0; lz < 16; lz++) {
                            for (int lx = 0; lx < 16; lx++) {
                                section.setBlockState(lx, ly, lz, state, false);
                            }
                        }
                    }
                }
                final int topHeight = sectionMinY + 16;
                if (surfRemaining > 0 && surfOpaque[code]) {
                    for (int lz = 0; lz < 16 && surfRemaining > 0; lz++) {
                        int p = surfPendingRow[lz];
                        while (p != 0) {
                            final int lx = Integer.numberOfTrailingZeros(p);
                            p ^= (1 << lx);
                            worldSurface.paper$setHeightBulk(lx, lz, topHeight);
                            surfRemaining--;
                        }
                        surfPendingRow[lz] = 0;
                    }
                }
                if (oceanRemaining > 0 && oceanOpaque[code]) {
                    for (int lz = 0; lz < 16 && oceanRemaining > 0; lz++) {
                        int p = oceanPendingRow[lz];
                        while (p != 0) {
                            final int lx = Integer.numberOfTrailingZeros(p);
                            p ^= (1 << lx);
                            oceanFloor.paper$setHeightBulk(lx, lz, topHeight);
                            oceanRemaining--;
                        }
                        oceanPendingRow[lz] = 0;
                    }
                }
                continue;
            }

            final int byteOffset = compactStream
                ? buffer.readSectionStreamOffset(globalSection)
                : (globalSection * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION);
            final int streamLen = compactStream
                ? buffer.readSectionStreamLength(globalSection)
                : CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION;
            final int fluidCount = buffer.readFluidCount(globalSection);

            if (sectionMode == CompactVanillaSurfaceWritebackBuffer.MODE_DELTA_ROARING) {
                // Zero-copy activation of GPU VRAM Stage 8 unified `.lca` (BLOCK_MODE_DELTA_ROARING)
                final int drPayloadLen = Short.toUnsignedInt(voxelsBuf.getShort(byteOffset));
                final int localPalSize = Byte.toUnsignedInt(voxelsBuf.get(byteOffset + 2));
                final int lcaBlockMode = Byte.toUnsignedInt(voxelsBuf.get(byteOffset + 3));
                final int tickingFluidCnt = Short.toUnsignedInt(voxelsBuf.getShort(byteOffset + 4));
                final int lcaCurveId = Byte.toUnsignedInt(voxelsBuf.get(byteOffset + 6));
                final long octreeMask64 = voxelsBuf.getLong(byteOffset + 8);
                final int drPayloadOff = compactStream ? (byteOffset + 32) : (byteOffset + 128);
                final boolean streamBoundsOk = !compactStream || (streamLen >= 32 + drPayloadLen);
                if (streamBoundsOk && localPalSize >= 2 && localPalSize <= 16 && drPayloadLen > 0 && drPayloadLen <= 3968) {
                    final BlockState[] drPalette = new BlockState[localPalSize];
                    final int[] drRuntimeIds = new int[localPalSize];
                    for (int k = 0; k < localPalSize; k++) {
                        final int code = Byte.toUnsignedInt(voxelsBuf.get(byteOffset + 16 + k));
                        final BlockState st = code < palLen ? blockPalette[code] : blockPalette[0];
                        drPalette[k] = st;
                        drRuntimeIds[k] = net.minecraft.world.level.block.Block.getId(st);
                        localSurfOpaque[k] = code < palLen && surfOpaque[code];
                        localOceanOpaque[k] = code < palLen && oceanOpaque[code];
                        if (code < palLen && motionDiff[code]) {
                            chunkHasMotionDiff = true;
                        }
                    }
                    // True zero-copy direct activation over OpenCL-pinned active slab memory (0 byte[] copy);
                    // non-compactStream fallback copies directly into GoldLeafActivePinnedArena (goldleaf-ADR-045 ZCR-01).
                    final dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking offHeapBacking;
                    if (compactStream) {
                        offHeapBacking = dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                            useDirectFlatColdBacking ? activeSlab : null,
                            voxelsBuf,
                            drPayloadOff,
                            drPayloadLen,
                            lcaCurveId,
                            lcaBlockMode,
                            octreeMask64,
                            drPalette,
                            drRuntimeIds,
                            null,
                            chunkLeaseGroup,
                            chunkSecIdx
                        );
                    } else if (useDirectFlatColdBacking) {
                        offHeapBacking = dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                            voxelsBuf,
                            drPayloadOff,
                            drPayloadLen,
                            lcaCurveId,
                            lcaBlockMode,
                            octreeMask64,
                            drPalette,
                            drRuntimeIds,
                            null,
                            dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global()
                        );
                        if (offHeapBacking != null) {
                            offHeapBacking.adoptIntoChunkLeaseGroup(chunkLeaseGroup, chunkSecIdx);
                        }
                    } else {
                        offHeapBacking = null;
                    }
                    final io.github.dailystruggle.anvil.LcaBlockSection lcaSec;
                    if (offHeapBacking != null) {
                        lcaSec = null;
                    } else {
                        final byte[] drPayload = new byte[drPayloadLen];
                        voxelsBuf.get(drPayloadOff, drPayload, 0, drPayloadLen);
                        lcaSec = io.github.dailystruggle.anvil.LcaBlockSection.fromPreEncodedDeltaRoaring(
                            drPayload,
                            0,
                            drPayloadLen,
                            lcaCurveId,
                            lcaBlockMode,
                            octreeMask64,
                            drRuntimeIds
                        );
                    }
                    if (offHeapBacking != null || lcaSec != null) {
                        int[] matOrd = null;
                        if (surfRemaining > 0 || oceanRemaining > 0) {
                            matOrd = new int[4096];
                            if (offHeapBacking != null) {
                                offHeapBacking.materializeOrdinals(matOrd);
                            } else {
                                lcaSec.materializeOrdinals(matOrd);
                            }
                            for (int ly = 15; ly >= 0 && (surfRemaining > 0 || oceanRemaining > 0); ly--) {
                                final int worldY = sectionMinY + ly + 1;
                                final int yBase = ly << 8;
                                for (int lz = 0; lz < 16; lz++) {
                                    int sp = surfPendingRow[lz];
                                    int op = oceanPendingRow[lz];
                                    if ((sp | op) == 0) {
                                        continue;
                                    }
                                    final int rowOff = yBase | (lz << 4);
                                    int rem = sp | op;
                                    while (rem != 0) {
                                        final int lx = Integer.numberOfTrailingZeros(rem);
                                        rem ^= (1 << lx);
                                        final int ord = matOrd[rowOff | lx];
                                        if ((sp & (1 << lx)) != 0 && localSurfOpaque[ord]) {
                                            worldSurface.paper$setHeightBulk(lx, lz, worldY);
                                            sp ^= (1 << lx);
                                            surfRemaining--;
                                        }
                                        if ((op & (1 << lx)) != 0 && localOceanOpaque[ord]) {
                                            oceanFloor.paper$setHeightBulk(lx, lz, worldY);
                                            op ^= (1 << lx);
                                            oceanRemaining--;
                                        }
                                    }
                                    surfPendingRow[lz] = sp;
                                    oceanPendingRow[lz] = op;
                                }
                            }
                        }
                        if (useDirectFlatColdBacking && offHeapBacking != null) {
                            if (section.paper$installBulkColdBacking(
                                offHeapBacking,
                                drPalette,
                                (short) nonEmpty,
                                (short) fluidCount,
                                (short) tickingFluidCnt
                            )) {
                                if (compactStream) {
                                    dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global().recordZeroCopySectionActivated();
                                }
                                continue;
                            }
                        }
                        // Cold backing disabled (e.g. .mca mode) or rejected: materialize 4-bit palette
                        if (matOrd == null) {
                            matOrd = new int[4096];
                            if (offHeapBacking != null) {
                                offHeapBacking.materializeOrdinals(matOrd);
                            } else {
                                lcaSec.materializeOrdinals(matOrd);
                            }
                        }
                        final long[] packed4Bit = new long[256];
                        for (int yz = 0; yz < 256; yz++) {
                            final int base = yz << 4;
                            long word = 0L;
                            for (int lx = 0; lx < 16; lx++) {
                                word |= ((long) (matOrd[base | lx] & 0xF)) << (lx << 2);
                            }
                            packed4Bit[yz] = word;
                        }
                        localPalette.clear();
                        for (int k = 0; k < localPalSize; k++) {
                            localPalette.add(drPalette[k]);
                        }
                        if (!section.paper$installBulk4BitSection(
                            localPalette,
                            packed4Bit,
                            (short) nonEmpty,
                            (short) fluidCount,
                            (short) tickingFluidCnt
                        )) {
                            for (int ly = 15; ly >= 0; ly--) {
                                final int yBase = ly << 8;
                                for (int lz = 0; lz < 16; lz++) {
                                    final int yzBase = yBase | (lz << 4);
                                    for (int lx = 0; lx < 16; lx++) {
                                        final BlockState st = drPalette[matOrd[yzBase | lx]];
                                        if (!st.isAir()) {
                                            section.setBlockState(lx, ly, lz, st, false);
                                        }
                                    }
                                }
                            }
                        }
                        continue;
                    }
                }
                throw new IllegalStateException(
                    "Malformed MODE_DELTA_ROARING GPU section payload (section=" + globalSection
                        + ", localPalSize=" + localPalSize + ", drPayloadLen=" + drPayloadLen + ")"
                );
            }

            if (sectionMode == CompactVanillaSurfaceWritebackBuffer.MODE_PACKED_4BIT) {
                // Zero-voxel-loop GPU-compacted 1/2/3/4-bit `.lca` section install
                final int metaOff = compactStream ? (byteOffset + streamLen - 88) : (byteOffset + 2048);
                final long usedMask = voxelsBuf.getLong(metaOff);
                final int tickingFluidCnt = Short.toUnsignedInt(voxelsBuf.getShort(metaOff + 8));
                final int rawFlatBits = Byte.toUnsignedInt(voxelsBuf.get(metaOff + 10));
                final int flatBits = (rawFlatBits >= 1 && rawFlatBits <= 4) ? rawFlatBits : 4;
                final long octreeMask64 = voxelsBuf.getLong(metaOff + 16);
                localPalette.clear();
                long m = usedMask;
                while (m != 0L) {
                    final int code = Long.numberOfTrailingZeros(m);
                    m &= m - 1L;
                    final int localIdx = localPalette.size();
                    localPalette.add(code < palLen ? blockPalette[code] : blockPalette[0]);
                    localSurfOpaque[localIdx] = code < palLen && surfOpaque[code];
                    localOceanOpaque[localIdx] = code < palLen && oceanOpaque[code];
                    if (code < palLen && motionDiff[code]) {
                        chunkHasMotionDiff = true;
                    }
                }
                final int localPalSize = localPalette.size();
                if (useDirectFlatColdBacking && localPalSize >= 2 && localPalSize <= 16) {
                    final BlockState[] flatPalette = localPalette.toArray(BlockState[]::new);
                    final int flatByteLen = (4096 * flatBits) >>> 3;
                    dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking offHeapFlat = null;
                    boolean activatedDirectZeroCopy = false;
                    if (compactStream && activeSlab != null) {
                        final int[] flatRuntimeIds = new int[localPalSize];
                        for (int k = 0; k < localPalSize; k++) {
                            flatRuntimeIds[k] = net.minecraft.world.level.block.Block.getId(flatPalette[k]);
                        }
                        offHeapFlat = dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.tryActivateFlatBitpackFromOffHeap(
                            activeSlab,
                            voxelsBuf,
                            byteOffset,
                            flatByteLen,
                            flatBits,
                            octreeMask64,
                            flatPalette,
                            flatRuntimeIds,
                            null,
                            chunkLeaseGroup,
                            chunkSecIdx
                        );
                        activatedDirectZeroCopy = offHeapFlat != null;
                    }
                    if (offHeapFlat == null) {
                        offHeapFlat = dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
                            voxelsBuf,
                            byteOffset,
                            flatBits,
                            flatPalette,
                            true,
                            octreeMask64,
                            null,
                            dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global()
                        );
                        if (offHeapFlat != null) {
                            offHeapFlat.adoptIntoChunkLeaseGroup(chunkLeaseGroup, chunkSecIdx);
                        }
                    }
                    if (offHeapFlat != null && section.paper$installBulkColdBacking(
                        offHeapFlat,
                        flatPalette,
                        (short) nonEmpty,
                        (short) fluidCount,
                        (short) tickingFluidCnt
                    )) {
                        if (activatedDirectZeroCopy) {
                            dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global().recordZeroCopySectionActivated();
                        }
                        if (surfRemaining > 0 || oceanRemaining > 0) {
                            final int bitMask = (1 << flatBits) - 1;
                            for (int ly = 15; ly >= 0 && (surfRemaining > 0 || oceanRemaining > 0); ly--) {
                                final int yPlusOne = sectionMinY + ly + 1;
                                final int yRowBase = ly << 4;
                                for (int lz = 0; lz < 16; lz++) {
                                    int sPending = surfPendingRow[lz];
                                    int oPending = oceanPendingRow[lz];
                                    int active = sPending | oPending;
                                    if (active == 0) {
                                        continue;
                                    }
                                    final int row = yRowBase | lz;
                                    if (flatBits == 4) {
                                        final long word = voxelsBuf.getLong(byteOffset + (row << 3));
                                        while (active != 0) {
                                            final int lx = Integer.numberOfTrailingZeros(active);
                                            final int bit = 1 << lx;
                                            active ^= bit;
                                            final int lid = (int) ((word >>> (lx << 2)) & 0xFL);
                                            if ((sPending & bit) != 0 && localSurfOpaque[lid]) {
                                                worldSurface.paper$setHeightBulk(lx, lz, yPlusOne);
                                                sPending ^= bit;
                                                surfRemaining--;
                                            }
                                            if ((oPending & bit) != 0 && localOceanOpaque[lid]) {
                                                oceanFloor.paper$setHeightBulk(lx, lz, yPlusOne);
                                                oPending ^= bit;
                                                oceanRemaining--;
                                            }
                                        }
                                    } else {
                                        final int rowBitBase = (row << 4) * flatBits;
                                        while (active != 0) {
                                            final int lx = Integer.numberOfTrailingZeros(active);
                                            final int bit = 1 << lx;
                                            active ^= bit;
                                            final int bitPos = rowBitBase + lx * flatBits;
                                            final int bIdx = bitPos >>> 3;
                                            final int shift = bitPos & 7;
                                            int raw = Byte.toUnsignedInt(voxelsBuf.get(byteOffset + bIdx)) >>> shift;
                                            if (shift + flatBits > 8 && bIdx + 1 < flatByteLen) {
                                                raw |= Byte.toUnsignedInt(voxelsBuf.get(byteOffset + bIdx + 1)) << (8 - shift);
                                            }
                                            final int lid = raw & bitMask;
                                            if ((sPending & bit) != 0 && localSurfOpaque[lid]) {
                                                worldSurface.paper$setHeightBulk(lx, lz, yPlusOne);
                                                sPending ^= bit;
                                                surfRemaining--;
                                            }
                                            if ((oPending & bit) != 0 && localOceanOpaque[lid]) {
                                                oceanFloor.paper$setHeightBulk(lx, lz, yPlusOne);
                                                oPending ^= bit;
                                                oceanRemaining--;
                                            }
                                        }
                                    }
                                    surfPendingRow[lz] = sPending;
                                    oceanPendingRow[lz] = oPending;
                                }
                            }
                        }
                        continue;
                    }
                }
                final long[] packed4Bit = new long[256];
                if (flatBits == 4) {
                    for (int row = 0; row < 256; row++) {
                        packed4Bit[row] = voxelsBuf.getLong(byteOffset + (row << 3));
                    }
                } else {
                    final int flatByteLen = (4096 * flatBits) >>> 3;
                    final byte[] tmpFlat = new byte[flatByteLen];
                    voxelsBuf.get(byteOffset, tmpFlat, 0, flatByteLen);
                    final int bitMask = (1 << flatBits) - 1;
                    for (int row = 0; row < 256; row++) {
                        long row4 = 0L;
                        final int rowBitBase = (row << 4) * flatBits;
                        for (int px = 0; px < 16; px++) {
                            final int bitPos = rowBitBase + px * flatBits;
                            final int byteIdx = bitPos >>> 3;
                            final int shift = bitPos & 7;
                            int raw = Byte.toUnsignedInt(tmpFlat[byteIdx]) >>> shift;
                            if (shift + flatBits > 8 && byteIdx + 1 < flatByteLen) {
                                raw |= Byte.toUnsignedInt(tmpFlat[byteIdx + 1]) << (8 - shift);
                            }
                            row4 |= ((long) (raw & bitMask)) << (px << 2);
                        }
                        packed4Bit[row] = row4;
                    }
                }
                if (!section.paper$installBulk4BitSection(
                    localPalette,
                    packed4Bit,
                    (short) nonEmpty,
                    (short) fluidCount,
                    (short) tickingFluidCnt
                )) {
                    for (int ly = 15; ly >= 0; ly--) {
                        for (int lz = 0; lz < 16; lz++) {
                            long word = packed4Bit[(ly << 4) | lz];
                            for (int lx = 0; lx < 16; lx++, word >>>= 4) {
                                final BlockState st = localPalette.get((int) (word & 0xFL));
                                if (!st.isAir()) {
                                    section.setBlockState(lx, ly, lz, st, false);
                                }
                            }
                        }
                    }
                }
                if (surfRemaining > 0 || oceanRemaining > 0) {
                    for (int ly = 15; ly >= 0 && (surfRemaining > 0 || oceanRemaining > 0); ly--) {
                        final int yPlusOne = sectionMinY + ly + 1;
                        final int yRowBase = ly << 4;
                        for (int lz = 0; lz < 16; lz++) {
                            int sPending = surfPendingRow[lz];
                            int oPending = oceanPendingRow[lz];
                            int active = sPending | oPending;
                            if (active == 0) {
                                continue;
                            }
                            final long word = packed4Bit[yRowBase | lz];
                            while (active != 0) {
                                final int lx = Integer.numberOfTrailingZeros(active);
                                final int bit = 1 << lx;
                                active ^= bit;
                                final int lid = (int) ((word >>> (lx << 2)) & 0xFL);
                                if ((sPending & bit) != 0 && localSurfOpaque[lid]) {
                                    worldSurface.paper$setHeightBulk(lx, lz, yPlusOne);
                                    sPending ^= bit;
                                    surfRemaining--;
                                }
                                if ((oPending & bit) != 0 && localOceanOpaque[lid]) {
                                    oceanFloor.paper$setHeightBulk(lx, lz, yPlusOne);
                                    oPending ^= bit;
                                    oceanRemaining--;
                                }
                            }
                            surfPendingRow[lz] = sPending;
                            oceanPendingRow[lz] = oPending;
                        }
                    }
                }
                continue;
            }

            if (sectionVoxels == null) {
                sectionVoxels = new byte[CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION];
                globalToLocal = new int[256];
                scratch.sectionVoxels = sectionVoxels;
                scratch.globalToLocal = globalToLocal;
            }
            voxelsBuf.get(byteOffset, sectionVoxels);
            final boolean hasFluids = fluidCount > 0;

            // Single-pass fused localPalette + 4-bit packing + octree mask + tickingFluid count
            java.util.Arrays.fill(globalToLocal, -1);
            localPalette.clear();
            boolean fits4Bit = true;
            int tickingFluidCnt = 0;
            final long[] packed4Bit = scratch.packed4Bit;
            long octreeMask64 = 0L;
            for (int yz = 0; yz < 256; yz++) {
                final int base = yz << 4;
                long word = 0L;
                for (int lx = 0; lx < 16; lx++) {
                    final int pos12 = base | lx;
                    final int code = sectionVoxels[pos12] & 0xFF;
                    int localId = globalToLocal[code];
                    if (localId < 0) {
                        localId = localPalette.size();
                        if (localId >= 16) {
                            fits4Bit = false;
                            break;
                        }
                        globalToLocal[code] = localId;
                        localPalette.add(code < palLen ? blockPalette[code] : blockPalette[0]);
                        if (code < palLen && motionDiff[code]) {
                            chunkHasMotionDiff = true;
                        }
                    }
                    word |= ((long) localId) << (lx << 2);
                    if (localId != 0) {
                        octreeMask64 |= 1L << dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.octant6ForYzx(pos12);
                    }
                    if (hasFluids && code < palLen && isTickingFluidArr[code]) {
                        tickingFluidCnt++;
                    }
                }
                if (!fits4Bit) {
                    break;
                }
                packed4Bit[yz] = word;
            }

            boolean bulkInstalled = false;
            final int localPalSize = localPalette.size();
            // Unified CPU/GPU off-heap ActiveSlab residency (goldleaf-ADR-045 GOAL-GL-045-1):
            // pack tightest 1/2/3/4-bit flat payload into an unpinned ActiveSlab (512..2048 B)
            // with fail-closed fallback to heap PalettedContainer when disabled or over budget (S-004).
            if (useDirectFlatColdBacking && fits4Bit && localPalSize >= 2 && localPalSize <= 16) {
                final int flatBits = minimalFlatBits(localPalSize);
                final ByteBuffer flatBuf = scratch.ensureFlatScratchBuf();
                pack4BitRowsToTightFlatBuffer(packed4Bit, flatBits, flatBuf);
                final BlockState[] flatPalette = localPalette.toArray(BlockState[]::new);
                final dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking offHeapFlat =
                    dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
                        flatBuf,
                        0,
                        flatBits,
                        flatPalette,
                        true,
                        octreeMask64,
                        null,
                        dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global()
                    );
                if (offHeapFlat != null) {
                    offHeapFlat.adoptIntoChunkLeaseGroup(chunkLeaseGroup, chunkSecIdx);
                    bulkInstalled = section.paper$installBulkColdBacking(
                        offHeapFlat,
                        flatPalette,
                        (short) nonEmpty,
                        (short) fluidCount,
                        (short) tickingFluidCnt
                    );
                }
            }
            if (!bulkInstalled && useDirectFlatColdBacking && !fits4Bit) {
                java.util.Arrays.fill(globalToLocal, -1);
                localPalette.clear();
                int ticking8 = 0;
                long octree8 = 0L;
                final ByteBuffer flat8Buf = scratch.ensureFlat8ScratchBuf();
                boolean fits8Bit = true;
                for (int pos12 = 0; pos12 < 4096; pos12++) {
                    final int code = sectionVoxels[pos12] & 0xFF;
                    int localId = globalToLocal[code];
                    if (localId < 0) {
                        localId = localPalette.size();
                        if (localId >= 256) {
                            fits8Bit = false;
                            break;
                        }
                        globalToLocal[code] = localId;
                        localPalette.add(code < palLen ? blockPalette[code] : blockPalette[0]);
                        if (code < palLen && motionDiff[code]) {
                            chunkHasMotionDiff = true;
                        }
                    }
                    flat8Buf.put(pos12, (byte) localId);
                    if (localId != 0) {
                        octree8 |= 1L << dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.octant6ForYzx(pos12);
                    }
                    if (hasFluids && code < palLen && isTickingFluidArr[code]) {
                        ticking8++;
                    }
                }
                if (fits8Bit && localPalette.size() >= 2) {
                    final BlockState[] flat8Palette = localPalette.toArray(BlockState[]::new);
                    final dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking offHeap8 =
                        dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
                            flat8Buf,
                            0,
                            8,
                            flat8Palette,
                            true,
                            octree8,
                            null,
                            dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena.global()
                        );
                    if (offHeap8 != null) {
                        offHeap8.adoptIntoChunkLeaseGroup(chunkLeaseGroup, chunkSecIdx);
                        bulkInstalled = section.paper$installBulkColdBacking(
                            offHeap8,
                            flat8Palette,
                            (short) nonEmpty,
                            (short) fluidCount,
                            (short) ticking8
                        );
                    }
                }
            }
            if (!bulkInstalled && fits4Bit && localPalSize > 0) {
                bulkInstalled = section.paper$installBulk4BitSection(
                    localPalette,
                    packed4Bit.clone(),
                    (short) nonEmpty,
                    (short) fluidCount,
                    (short) tickingFluidCnt
                );
            }

            if (!bulkInstalled) {
                chunkHasMotionDiff = true;
                for (int ly = 15; ly >= 0; ly--) {
                    final int yBase = ly << 8;
                    for (int lz = 0; lz < 16; lz++) {
                        final int yzBase = yBase | (lz << 4);
                        for (int lx = 0; lx < 16; lx++) {
                            final int code = sectionVoxels[yzBase | lx] & 0xFF;
                            if (code > 0 && code < palLen) {
                                final BlockState st = blockPalette[code];
                                if (!st.isAir()) {
                                    section.setBlockState(lx, ly, lz, st, false);
                                }
                            }
                        }
                    }
                }
            }

            // Fast bitmask top-down heightmap resolution (O(1) per column, exits immediately once resolved!)
            if (surfRemaining > 0 || oceanRemaining > 0) {
                for (int ly = 15; ly >= 0 && (surfRemaining > 0 || oceanRemaining > 0); ly--) {
                    final int yPlusOne = sectionMinY + ly + 1;
                    final int yBase = ly << 8;
                    for (int lz = 0; lz < 16; lz++) {
                        int sPending = surfPendingRow[lz];
                        int oPending = oceanPendingRow[lz];
                        int active = sPending | oPending;
                        if (active == 0) {
                            continue;
                        }
                        final int yzBase = yBase | (lz << 4);
                        while (active != 0) {
                            final int lx = Integer.numberOfTrailingZeros(active);
                            final int bit = 1 << lx;
                            active ^= bit;
                            final int code = sectionVoxels[yzBase | lx] & 0xFF;
                            if (code == 0 || code >= palLen) {
                                continue;
                            }
                            if ((sPending & bit) != 0 && surfOpaque[code]) {
                                worldSurface.paper$setHeightBulk(lx, lz, yPlusOne);
                                sPending ^= bit;
                                surfRemaining--;
                            }
                            if ((oPending & bit) != 0 && oceanOpaque[code]) {
                                oceanFloor.paper$setHeightBulk(lx, lz, yPlusOne);
                                oPending ^= bit;
                                oceanRemaining--;
                            }
                        }
                        surfPendingRow[lz] = sPending;
                        oceanPendingRow[lz] = oPending;
                    }
                }
            }
        }

        if (primePostTerrainHeightmaps) {
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE).goldleaf$copyFrom(worldSurface);
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR).goldleaf$copyFrom(oceanFloor);
            if (!chunkHasMotionDiff) {
                chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING).goldleaf$copyFrom(worldSurface);
                chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).goldleaf$copyFrom(worldSurface);
            }
        }
        return chunkHasMotionDiff;
    }

    static int minimalFlatBits(final int paletteSize) {
        if (paletteSize <= 2) {
            return 1;
        }
        if (paletteSize <= 4) {
            return 2;
        }
        if (paletteSize <= 8) {
            return 3;
        }
        return 4;
    }

    static void pack4BitRowsToTightFlatBuffer(
        final long[] packed4Bit,
        final int flatBits,
        final ByteBuffer outBuf
    ) {
        if (flatBits == 4) {
            for (int yz = 0; yz < 256; yz++) {
                outBuf.putLong(yz << 3, packed4Bit[yz]);
            }
            return;
        }
        if (flatBits == 2) {
            for (int yz = 0; yz < 256; yz++) {
                long w = packed4Bit[yz];
                int out = 0;
                for (int lx = 0; lx < 16; lx++, w >>>= 4) {
                    out |= ((int) (w & 3L)) << (lx << 1);
                }
                outBuf.putInt(yz << 2, out);
            }
            return;
        }
        if (flatBits == 1) {
            for (int yz = 0; yz < 256; yz++) {
                long w = packed4Bit[yz];
                int out = 0;
                for (int lx = 0; lx < 16; lx++, w >>>= 4) {
                    out |= ((int) (w & 1L)) << lx;
                }
                outBuf.putShort(yz << 1, (short) out);
            }
            return;
        }
        // flatBits == 3: 16 voxels * 3 bits = 48 bits = 6 little-endian bytes per Y-Z row (1536 B total)
        for (int yz = 0; yz < 256; yz++) {
            long w = packed4Bit[yz];
            long out = 0L;
            for (int lx = 0; lx < 16; lx++, w >>>= 4) {
                out |= (w & 7L) << (lx * 3);
            }
            final int off = yz * 6;
            outBuf.putInt(off, (int) out);
            outBuf.putShort(off + 4, (short) (out >>> 32));
        }
    }

    private static boolean isDirectFlatColdBackingEnabled() {
        final dev.leafcraft.goldleaf.config.GoldLeafConfig cfg = dev.leafcraft.goldleaf.config.GoldLeafConfig.get();
        return cfg != null && cfg.storage != null && cfg.storage.lcaNativeSectionBacking;
    }

    public static void clearThreadLocalScratch() {
        APPLY_SCRATCH.remove();
    }
}
