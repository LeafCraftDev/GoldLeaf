package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.util.ReferenceCountUtil;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick deferred chunk section capture, single-pass C11 SIMD wire encoding, and lease release
 * helper extracted from {@link ClientboundLevelChunkPacketData}
 * ({@code goldleaf-ADR-031}, {@code goldleaf-ADR-045} ZCR-04/ZCR-05).
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-031, goldleaf-ADR-028, goldleaf-ADR-040
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class DeferredChunkSectionCodec {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeferredChunkSectionCodec.class);
    private static final int INITIAL_WIRE_OUT_CAP = 256 * 1024;
    private static final int INITIAL_STAGING_CAP = 64 * 1024;
    private static final int MAX_SECTIONS = 128;

    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final ThreadLocal<BiomeCaptureScratch> BIOME_CAPTURE_SCRATCH =
        ThreadLocal.withInitial(BiomeCaptureScratch::new);
    private static final ThreadLocal<NativeWireScratch> NATIVE_WIRE_SCRATCH =
        ThreadLocal.withInitial(NativeWireScratch::new);

    /**
     * Releases the calling thread's cached biome and native wire scratch buffers ({@code S-002}).
     */
    public static void clearThreadLocalScratch() {
        BIOME_CAPTURE_SCRATCH.remove();
        NATIVE_WIRE_SCRATCH.remove();
    }

    private DeferredChunkSectionCodec() {
    }

    private static final class BiomeCaptureScratch {
        final ByteBuf rawBuf = Unpooled.buffer(1024);
        final FriendlyByteBuf friendly = new FriendlyByteBuf(rawBuf);
        final int[] distinctBiomeIds = new int[64];
        final byte[] biomeIndices64 = new byte[64];

        void reset() {
            this.rawBuf.clear();
        }
    }

    /**
     * Reusable per-worker off-heap native staging and single-pass output scratch backed by
     * {@link Arena#ofAuto()} (zero per-chunk allocations once warmed; zero leaked off-heap RSS on
     * worker exit, {@code goldleaf-ADR-045} §3.3 & Fork 2).
     */
    static final class NativeWireScratch {
        private final Arena arena = Arena.ofAuto();
        MemorySegment descsSeg = arena.allocate((long) MAX_SECTIONS * GoldLeafNativeBridge.GL_WIRE_DESC_BYTES, 64L);
        MemorySegment outWrittenSeg = arena.allocate(ValueLayout.JAVA_INT, 8L);
        MemorySegment outSeg = arena.allocate(INITIAL_WIRE_OUT_CAP, 64L);
        MemorySegment stagingSeg = arena.allocate(INITIAL_STAGING_CAP, 64L);
        long stagingPos;

        void resetStaging() {
            this.stagingPos = 0L;
        }

        void ensureOutCapacity(final int needed) {
            if (needed > this.outSeg.byteSize()) {
                final long next = Math.max((long) needed, this.outSeg.byteSize() << 1);
                this.outSeg = this.arena.allocate(next, 64L);
            }
        }

        void ensureStagingCapacity(final long totalNeeded) {
            if (totalNeeded > this.stagingSeg.byteSize()) {
                final long next = Math.max(totalNeeded, this.stagingSeg.byteSize() << 1);
                final MemorySegment fresh = this.arena.allocate(next, 64L);
                if (this.stagingPos > 0L) {
                    MemorySegment.copy(this.stagingSeg, 0L, fresh, 0L, this.stagingPos);
                }
                this.stagingSeg = fresh;
            }
        }

        long stageBytes(final byte[] src, final int srcOff, final int len) {
            if (len <= 0) {
                return 0L;
            }
            final long off = this.stagingPos;
            ensureStagingCapacity(off + len);
            MemorySegment.copy(src, srcOff, this.stagingSeg, ValueLayout.JAVA_BYTE, off, len);
            this.stagingPos = off + len;
            return this.stagingSeg.address() + off;
        }

        long stageIntArray(final int[] src, final int len) {
            if (len <= 0) {
                return 0L;
            }
            final long off = (this.stagingPos + 3L) & ~3L;
            final long bytes = (long) len << 2;
            ensureStagingCapacity(off + bytes);
            MemorySegment.copy(src, 0, this.stagingSeg, INT_LE, off, len);
            this.stagingPos = off + bytes;
            return this.stagingSeg.address() + off;
        }

        long stageShortArray(final short[] src, final int len) {
            if (len <= 0) {
                return 0L;
            }
            final long off = (this.stagingPos + 1L) & ~1L;
            final long bytes = (long) len << 1;
            ensureStagingCapacity(off + bytes);
            MemorySegment.copy(src, 0, this.stagingSeg, SHORT_LE, off, len);
            this.stagingPos = off + bytes;
            return this.stagingSeg.address() + off;
        }

        long stageLongArray(final long[] src, final int len) {
            if (len <= 0) {
                return 0L;
            }
            final long off = (this.stagingPos + 7L) & ~7L;
            final long bytes = (long) len << 3;
            ensureStagingCapacity(off + bytes);
            MemorySegment.copy(src, 0, this.stagingSeg, LONG_LE, off, len);
            this.stagingPos = off + bytes;
            return this.stagingSeg.address() + off;
        }

        long stageByteBuf(final ByteBuf buf) {
            final int len = buf.readableBytes();
            if (len <= 0) {
                return 0L;
            }
            final long off = this.stagingPos;
            ensureStagingCapacity(off + len);
            final int rIdx = buf.readerIndex();
            for (int i = 0; i < len; i++) {
                this.stagingSeg.set(ValueLayout.JAVA_BYTE, off + i, buf.getByte(rIdx + i));
            }
            this.stagingPos = off + len;
            return this.stagingSeg.address() + off;
        }
    }

    /**
     * Populates a single 128-byte {@code GlWireSectionDesc} entry at index {@code secIdx} inside
     * {@code descsSeg} ({@code goldleaf-ADR-045} §3.3).
     */
    public static void writeWireSectionDesc(
        final MemorySegment descsSeg,
        final int secIdx,
        final long payloadPtr,
        final long paletteIdsPtr,
        final long drAuxPtr,
        final long dirtyEntriesPtr,
        final long biomeBytesPtr,
        final long axHiddenOreMaskPtr,
        final long axOpaqueMaskPtr,
        final long axReplIdsPtr,
        final long octreeMask64,
        final long axBorderHaloPtr,
        final int payloadLen,
        final int dirtySlotCap,
        final int uniformStateId,
        final int axHiddenMaskLen,
        final int axOpaqueMaskLen,
        final int axReplLen,
        final int globalBits,
        final int axFlags,
        final short nonEmptyCount,
        final short fluidCount,
        final int palLen,
        final int biomeLen,
        final int mode,
        final int bitsOrCurve,
        final boolean dirtyIsLinear,
        final int antixrayMode
    ) {
        final long base = (long) secIdx * GoldLeafNativeBridge.GL_WIRE_DESC_BYTES;
        descsSeg.set(LONG_LE, base + 0L, payloadPtr);
        descsSeg.set(LONG_LE, base + 8L, paletteIdsPtr);
        descsSeg.set(LONG_LE, base + 16L, drAuxPtr);
        descsSeg.set(LONG_LE, base + 24L, dirtyEntriesPtr);
        descsSeg.set(LONG_LE, base + 32L, biomeBytesPtr);
        descsSeg.set(LONG_LE, base + 40L, axHiddenOreMaskPtr);
        descsSeg.set(LONG_LE, base + 48L, axOpaqueMaskPtr);
        descsSeg.set(LONG_LE, base + 56L, axReplIdsPtr);
        descsSeg.set(LONG_LE, base + 64L, octreeMask64);
        descsSeg.set(LONG_LE, base + 72L, axBorderHaloPtr);
        descsSeg.set(INT_LE, base + 80L, payloadLen);
        descsSeg.set(INT_LE, base + 84L, dirtySlotCap);
        descsSeg.set(INT_LE, base + 88L, uniformStateId);
        descsSeg.set(INT_LE, base + 92L, axHiddenMaskLen);
        descsSeg.set(INT_LE, base + 96L, axOpaqueMaskLen);
        descsSeg.set(INT_LE, base + 100L, axReplLen);
        descsSeg.set(INT_LE, base + 104L, globalBits);
        descsSeg.set(INT_LE, base + 108L, axFlags);
        descsSeg.set(SHORT_LE, base + 112L, nonEmptyCount);
        descsSeg.set(SHORT_LE, base + 114L, fluidCount);
        descsSeg.set(SHORT_LE, base + 116L, (short) palLen);
        descsSeg.set(SHORT_LE, base + 118L, (short) biomeLen);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 120L, (byte) mode);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 121L, (byte) bitsOrCurve);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 122L, (byte) (dirtyIsLinear ? 1 : 0));
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 123L, (byte) antixrayMode);
        descsSeg.set(INT_LE, base + 124L, 0);
    }

    /**
     * Transactionally captures a zero-{@code snapshotCopy()}, zero-{@code Cleaner}
     * {@link ChunkWireLease} on the owning Folia region {@code TickThread}
     * ({@code goldleaf-ADR-045} ZCR-04, {@code S-002}, {@code F-001}).
     *
     * <p>If any section pin or biome capture throws, all already-acquired slab pins and the
     * {@link QsbrReclaimer.EpochPinCounter} are unwound cleanly before rethrowing.</p>
     */
    @SuppressWarnings("unchecked")
    public static ChunkWireLease captureChunkWireLease(final LevelChunk levelChunk) {
        Objects.requireNonNull(levelChunk, "levelChunk");
        final SparseLcaChunkDescriptorSpi desc = levelChunk.paper$getSparseDescriptor();
        final int count = levelChunk.paper$getSectionCountRaw();
        final IdMap<BlockState> blockMap = Block.BLOCK_STATE_REGISTRY;
        final IdMap<Holder<Biome>> biomeMap = desc != null
            ? levelChunk.getLevel().registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap()
            : null;
        final int airStateId = blockMap.getId(Blocks.AIR.defaultBlockState());

        final QsbrReclaimer.EpochPinCounter epochPin = QsbrReclaimer.pinAsyncLease();
        final long leaseEpoch = epochPin.epoch();

        final short[] nonEmptyCounts = new short[count];
        final short[] fluidCounts = new short[count];
        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot[] offHeapSlots =
            new GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot[count];
        final ColdSectionBackingSpi<BlockState>[] legacyColdSnapshots =
            new ColdSectionBackingSpi[count];
        final PalettedContainer<BlockState>[] hotStateSnapshots =
            new PalettedContainer[count];
        final int[] uniformStateIds = new int[count];
        final int[] biomeOffsets = new int[count];
        final int[] biomeLengths = new int[count];

        boolean published = false;
        try {
            final BiomeCaptureScratch biomeScratch = BIOME_CAPTURE_SCRATCH.get();
            biomeScratch.reset();
            final FriendlyByteBuf biomeBuf = biomeScratch.friendly;

            for (int i = 0; i < count; i++) {
                final LevelChunkSection section = levelChunk.paper$getSectionIfMaterialized(i);
                final int biomeStart = biomeBuf.writerIndex();
                if (section != null) {
                    nonEmptyCounts[i] = section.goldleaf$getNonEmptyBlockCount();
                    fluidCounts[i] = section.goldleaf$getFluidCount();
                    final ColdSectionBackingSpi<BlockState> directCold = section.paper$getDirectBacking();
                    if (directCold instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot =
                            offHeap.tryCaptureWireLeaseSlot(leaseEpoch);
                        if (slot != null) {
                            offHeapSlots[i] = slot;
                        } else {
                            legacyColdSnapshots[i] = offHeap.snapshotCopy();
                        }
                    } else if (directCold != null) {
                        legacyColdSnapshots[i] = directCold.snapshotCopy();
                    } else if (!section.paper$hasMaterializedStates()) {
                        final BlockState u = section.paper$getUniformState();
                        uniformStateIds[i] = u != null ? blockMap.getId(u) : airStateId;
                    } else {
                        final PalettedContainer<BlockState> states = section.getStates();
                        final ColdSectionBackingSpi<BlockState> nestedCold = states.paper$getColdBacking();
                        if (nestedCold instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot =
                                offHeap.tryCaptureWireLeaseSlot(leaseEpoch);
                            if (slot != null) {
                                offHeapSlots[i] = slot;
                            } else {
                                legacyColdSnapshots[i] = offHeap.snapshotCopy();
                            }
                        } else if (nestedCold != null) {
                            legacyColdSnapshots[i] = nestedCold.snapshotCopy();
                        } else {
                            hotStateSnapshots[i] = states.copy();
                        }
                    }
                    section.getBiomes().write(biomeBuf, null, i);
                } else if (desc != null) {
                    nonEmptyCounts[i] = desc.getNonEmptyBlockCount(i);
                    fluidCounts[i] = desc.getFluidCount(i);
                    final ColdSectionBackingSpi<BlockState> cold = desc.getDirectBacking(i);
                    if (cold instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot =
                            offHeap.tryCaptureWireLeaseSlot(leaseEpoch);
                        if (slot != null) {
                            offHeapSlots[i] = slot;
                        } else {
                            legacyColdSnapshots[i] = offHeap.snapshotCopy();
                        }
                    } else if (cold != null) {
                        legacyColdSnapshots[i] = cold.snapshotCopy();
                    } else {
                        final BlockState u = desc.getUniformState(i);
                        uniformStateIds[i] = u != null ? blockMap.getId(u) : airStateId;
                    }
                    writeSparseBiomeDirect(desc, i, biomeMap, biomeScratch);
                } else {
                    final LevelChunkSection fallback = levelChunk.getSection(i);
                    nonEmptyCounts[i] = fallback.goldleaf$getNonEmptyBlockCount();
                    fluidCounts[i] = fallback.goldleaf$getFluidCount();
                    final PalettedContainer<BlockState> states = fallback.getStates();
                    final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
                    if (cold instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot =
                            offHeap.tryCaptureWireLeaseSlot(leaseEpoch);
                        if (slot != null) {
                            offHeapSlots[i] = slot;
                        } else {
                            legacyColdSnapshots[i] = offHeap.snapshotCopy();
                        }
                    } else if (cold != null) {
                        legacyColdSnapshots[i] = cold.snapshotCopy();
                    } else {
                        hotStateSnapshots[i] = states.copy();
                    }
                    fallback.getBiomes().write(biomeBuf, null, i);
                }
                biomeOffsets[i] = biomeStart;
                biomeLengths[i] = biomeBuf.writerIndex() - biomeStart;
            }

            final int totalBiomeBytes = biomeBuf.writerIndex();
            final byte[] packedBiomeBytes = new byte[totalBiomeBytes];
            biomeScratch.rawBuf.getBytes(0, packedBiomeBytes, 0, totalBiomeBytes);

            final ChunkWireLease lease = new ChunkWireLease(
                epochPin,
                count,
                nonEmptyCounts,
                fluidCounts,
                offHeapSlots,
                legacyColdSnapshots,
                hotStateSnapshots,
                uniformStateIds,
                blockMap,
                packedBiomeBytes,
                biomeOffsets,
                biomeLengths
            );
            published = true;
            return lease;
        } finally {
            if (!published) {
                ChunkWireLease.unwindAll(offHeapSlots, legacyColdSnapshots, count, epochPin);
            }
        }
    }

    /**
     * Encodes a captured {@link ChunkWireLease} in a single pass via C11 SIMD
     * {@code gl_lca_encode_chunk_sections_direct} into an exact-sized pooled direct Netty
     * {@link ByteBuf} ({@code goldleaf-ADR-045} ZCR-05, {@code S-002}, {@code S-004}).
     * Callers own the returned {@link ByteBuf} and MUST release it ({@code S-002}).
     */
    public static ByteBuf encodeChunkWireLeaseToDirect(
        final ChunkWireLease lease,
        final ByteBufAllocator allocator
    ) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(allocator, "allocator");
        final NativeWireScratch scratch = NATIVE_WIRE_SCRATCH.get();
        final int written = tryEncodeLeaseNativeIntoScratch(lease, scratch);
        if (written >= 0) {
            final ByteBuf direct = allocator.directBuffer(written);
            try {
                if (written > 0) {
                    if (direct.hasMemoryAddress()) {
                        final MemorySegment dst = MemorySegment.ofAddress(direct.memoryAddress()).reinterpret(written);
                        MemorySegment.copy(scratch.outSeg, 0L, dst, 0L, written);
                        direct.writerIndex(written);
                    } else {
                        final byte[] tmp = new byte[written];
                        MemorySegment.copy(scratch.outSeg, ValueLayout.JAVA_BYTE, 0L, tmp, 0, written);
                        direct.writeBytes(tmp);
                    }
                }
                return direct;
            } catch (final Throwable t) {
                ReferenceCountUtil.safeRelease(direct);
                throw t;
            }
        }
        final byte[] fallback = encodeChunkWireLeaseJavaFallback(lease);
        final ByteBuf direct = allocator.directBuffer(fallback.length);
        try {
            direct.writeBytes(fallback);
            return direct;
        } catch (final Throwable t) {
            ReferenceCountUtil.safeRelease(direct);
            throw t;
        }
    }

    /**
     * Encodes a captured {@link ChunkWireLease} in a single pass via C11 SIMD
     * {@code gl_lca_encode_chunk_sections_direct} into an exact-sized {@code byte[]}, failing
     * closed to Java Tier-0 on any native error ({@code goldleaf-ADR-045} ZCR-05, {@code S-004}).
     */
    public static byte[] encodeChunkWireLeaseToBytes(final ChunkWireLease lease) {
        Objects.requireNonNull(lease, "lease");
        final NativeWireScratch scratch = NATIVE_WIRE_SCRATCH.get();
        final int written = tryEncodeLeaseNativeIntoScratch(lease, scratch);
        if (written >= 0) {
            final byte[] out = new byte[written];
            if (written > 0) {
                MemorySegment.copy(scratch.outSeg, ValueLayout.JAVA_BYTE, 0L, out, 0, written);
            }
            return out;
        }
        return encodeChunkWireLeaseJavaFallback(lease);
    }

    private static int tryEncodeLeaseNativeIntoScratch(
        final ChunkWireLease lease,
        final NativeWireScratch scratch
    ) {
        final int count = lease.sectionCount();
        if (count == 0) {
            return 0;
        }
        if (count > MAX_SECTIONS || !GoldLeafNativeBridge.isLcaCodecEnabled()) {
            return -1;
        }
        for (int i = 0; i < count; i++) {
            if (lease.legacyColdSnapshot(i) != null) {
                return -1;
            }
        }
        final IdMap<BlockState> blockMap = lease.blockGlobalMap() != null
            ? lease.blockGlobalMap()
            : Block.BLOCK_STATE_REGISTRY;
        final int globalBits = resolveGlobalBits(blockMap);

        scratch.resetStaging();
        final byte[] packedBiomes = lease.packedBiomeBytes();
        final long biomeBaseAddr = packedBiomes.length > 0
            ? scratch.stageBytes(packedBiomes, 0, packedBiomes.length)
            : 0L;

        // Pre-stage all variable-length slices before writing descriptor pointers so stagingSeg never
        // reallocates and invalidates an earlier section's staged pointer!
        final int[] hotPalOffset = new int[count];
        final int[] hotPalLen = new int[count];
        final int[] hotLongsOffset = new int[count];
        final int[] hotLongsLen = new int[count];
        final int[] hotBits = new int[count];
        final int[] flatPalStageOff = new int[count];
        final int[] drAuxStageOff = new int[count];
        Arrays.fill(hotPalOffset, -1);
        Arrays.fill(hotLongsOffset, -1);
        Arrays.fill(flatPalStageOff, -1);
        Arrays.fill(drAuxStageOff, -1);

        final int biomeStageRelOff = 0;
        for (int i = 0; i < count; i++) {
            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = lease.offHeapSlot(i);
            if (slot != null) {
                final int bMode = slot.blockMode;
                final boolean isFlat = bMode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK;
                final boolean isDr = bMode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_DELTA_ROARING
                    || bMode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_DELTA_ROARING_FULL_MASK;
                if (!isFlat && !isDr) {
                    return -1;
                }
                if (slot.nativePaletteIdsAddr == 0L && slot.paletteRuntimeIds.length > 0) {
                    final long off = (scratch.stagingPos + 3L) & ~3L;
                    final long bytes = (long) slot.paletteRuntimeIds.length << 2;
                    scratch.ensureStagingCapacity(off + bytes);
                    MemorySegment.copy(slot.paletteRuntimeIds, 0, scratch.stagingSeg, INT_LE, off, slot.paletteRuntimeIds.length);
                    scratch.stagingPos = off + bytes;
                    flatPalStageOff[i] = (int) off;
                }
                if (isDr && slot.paletteRuntimeIds.length > 1) {
                    if (slot.containerOffsets.length != slot.paletteRuntimeIds.length - 1) {
                        return -1;
                    }
                    final long off = (scratch.stagingPos + 1L) & ~1L;
                    final long bytes = (long) slot.containerOffsets.length << 1;
                    scratch.ensureStagingCapacity(off + bytes);
                    MemorySegment.copy(slot.containerOffsets, 0, scratch.stagingSeg, SHORT_LE, off, slot.containerOffsets.length);
                    scratch.stagingPos = off + bytes;
                    drAuxStageOff[i] = (int) off;
                }
                continue;
            }
            final PalettedContainer<BlockState> hot = lease.hotStateSnapshot(i);
            if (hot != null) {
                final PalettedContainer.Data<BlockState> data = hot.data;
                final BitStorage storage = data.storage();
                final Palette<BlockState> palette = data.palette();
                final int bits = storage.getBits();
                hotBits[i] = bits;
                if (bits == 0) {
                    hotPalLen[i] = 1;
                    hotLongsLen[i] = 0;
                    continue;
                }
                final long[] raw = storage.getRaw();
                final long lOff = (scratch.stagingPos + 7L) & ~7L;
                final long lBytes = (long) raw.length << 3;
                scratch.ensureStagingCapacity(lOff + lBytes);
                MemorySegment.copy(raw, 0, scratch.stagingSeg, LONG_LE, lOff, raw.length);
                scratch.stagingPos = lOff + lBytes;
                hotLongsOffset[i] = (int) lOff;
                hotLongsLen[i] = (int) lBytes;

                if (palette instanceof GlobalPalette<?>) {
                    hotPalLen[i] = 0;
                } else {
                    final int pSize = palette.getSize();
                    if (pSize <= 0 || pSize > 256) {
                        return -1;
                    }
                    final long pOff = (scratch.stagingPos + 3L) & ~3L;
                    final long pBytes = (long) pSize << 2;
                    scratch.ensureStagingCapacity(pOff + pBytes);
                    for (int k = 0; k < pSize; k++) {
                        scratch.stagingSeg.set(INT_LE, pOff + ((long) k << 2), blockMap.getId(palette.valueFor(k)));
                    }
                    scratch.stagingPos = pOff + pBytes;
                    hotPalOffset[i] = (int) pOff;
                    hotPalLen[i] = pSize;
                }
            }
        }

        // stagingSeg is now fixed for the rest of this call: resolve base address once.
        final long stageBase = scratch.stagingSeg.address();
        final long effectiveBiomeBase = packedBiomes.length > 0 ? (stageBase + biomeStageRelOff) : biomeBaseAddr;
        final MemorySegment descs = scratch.descsSeg;

        for (int i = 0; i < count; i++) {
            final int bLen = lease.biomeLength(i);
            final long bPtr = bLen > 0 ? (effectiveBiomeBase + lease.biomeOffset(i)) : 0L;
            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = lease.offHeapSlot(i);
            if (slot != null) {
                final boolean isFlat = slot.blockMode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK;
                final long palPtr = slot.nativePaletteIdsAddr != 0L
                    ? slot.nativePaletteIdsAddr
                    : (flatPalStageOff[i] >= 0 ? (stageBase + flatPalStageOff[i]) : 0L);
                final long drAuxPtr = drAuxStageOff[i] >= 0 ? (stageBase + drAuxStageOff[i]) : 0L;
                writeWireSectionDesc(
                    descs,
                    i,
                    slot.payloadAddr,
                    palPtr,
                    drAuxPtr,
                    slot.dirtyEntriesAddr,
                    bPtr,
                    0L, 0L, 0L,
                    slot.octreeMask64,
                    0L,
                    slot.payloadLen,
                    slot.dirtySlotCap,
                    0,
                    0, 0, 0,
                    globalBits,
                    0,
                    lease.nonEmptyCount(i),
                    lease.fluidCount(i),
                    slot.paletteRuntimeIds.length,
                    bLen,
                    isFlat ? GoldLeafNativeBridge.GL_WIRE_SEC_FLAT_BITPACK : GoldLeafNativeBridge.GL_WIRE_SEC_DELTA_ROARING,
                    isFlat ? slot.flatBits : slot.curveId,
                    slot.dirtyIsLinear,
                    GoldLeafNativeBridge.GL_WIRE_AX_NONE
                );
                continue;
            }
            final PalettedContainer<BlockState> hot = lease.hotStateSnapshot(i);
            if (hot != null) {
                if (hotBits[i] == 0) {
                    final int singleId = blockMap.getId(hot.data.palette().valueFor(0));
                    writeWireSectionDesc(
                        descs, i,
                        0L, 0L, 0L, 0L, bPtr, 0L, 0L, 0L, 0L, 0L,
                        0, 0, singleId, 0, 0, 0, globalBits, 0,
                        lease.nonEmptyCount(i), lease.fluidCount(i),
                        0, bLen,
                        GoldLeafNativeBridge.GL_WIRE_SEC_UNIFORM, 0, true, GoldLeafNativeBridge.GL_WIRE_AX_NONE
                    );
                } else {
                    final long payloadPtr = stageBase + hotLongsOffset[i];
                    final long palPtr = hotPalOffset[i] >= 0 ? (stageBase + hotPalOffset[i]) : 0L;
                    writeWireSectionDesc(
                        descs, i,
                        payloadPtr, palPtr, 0L, 0L, bPtr, 0L, 0L, 0L, 0L, 0L,
                        hotLongsLen[i], 0, 0, 0, 0, 0, globalBits, 0,
                        lease.nonEmptyCount(i), lease.fluidCount(i),
                        hotPalLen[i], bLen,
                        GoldLeafNativeBridge.GL_WIRE_SEC_HOT_LONGS, hotBits[i], true, GoldLeafNativeBridge.GL_WIRE_AX_NONE
                    );
                }
                continue;
            }
            // Uniform section
            writeWireSectionDesc(
                descs, i,
                0L, 0L, 0L, 0L, bPtr, 0L, 0L, 0L, 0L, 0L,
                0, 0, lease.uniformStateId(i), 0, 0, 0, globalBits, 0,
                lease.nonEmptyCount(i), lease.fluidCount(i),
                0, bLen,
                GoldLeafNativeBridge.GL_WIRE_SEC_UNIFORM, 0, true, GoldLeafNativeBridge.GL_WIRE_AX_NONE
            );
        }

        return invokeWireEncoderWithSingleRetry(scratch, count, packedBiomes.length);
    }

    static int invokeWireEncoderWithSingleRetry(
        final NativeWireScratch scratch,
        final int sectionCount,
        final int totalBiomeBytes
    ) {
        int outCap = (int) Math.min(Integer.MAX_VALUE, scratch.outSeg.byteSize());
        int rc = GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(
            scratch.descsSeg, sectionCount, scratch.outSeg, outCap, scratch.outWrittenSeg
        );
        if (rc == GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL) {
            final int worstCase = Math.max(outCap << 1, sectionCount * 8192 + totalBiomeBytes + 4096);
            scratch.ensureOutCapacity(worstCase);
            outCap = (int) Math.min(Integer.MAX_VALUE, scratch.outSeg.byteSize());
            rc = GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(
                scratch.descsSeg, sectionCount, scratch.outSeg, outCap, scratch.outWrittenSeg
            );
        }
        if (rc != GoldLeafNativeBridge.GL_OK) {
            int maxDirtyCap = 0;
            int maxDirtySec = -1;
            int maxDirtyMode = -1;
            int maxDirtyBits = -1;
            int maxDirtyPal = -1;
            boolean maxDirtyLin = false;
            for (int i = 0; i < sectionCount; i++) {
                final long base = (long) i * GoldLeafNativeBridge.GL_WIRE_DESC_BYTES;
                final int dcap = scratch.descsSeg.get(INT_LE, base + 84L);
                if (dcap > maxDirtyCap || maxDirtySec < 0) {
                    maxDirtyCap = dcap;
                    maxDirtySec = i;
                    maxDirtyMode = scratch.descsSeg.get(ValueLayout.JAVA_BYTE, base + 120L) & 0xFF;
                    maxDirtyBits = scratch.descsSeg.get(ValueLayout.JAVA_BYTE, base + 121L) & 0xFF;
                    maxDirtyLin = scratch.descsSeg.get(ValueLayout.JAVA_BYTE, base + 122L) != 0;
                    maxDirtyPal = scratch.descsSeg.get(SHORT_LE, base + 116L) & 0xFFFF;
                }
            }
            LOGGER.warn(
                "[GoldLeaf-WireCodec S-004] gl_lca_encode_chunk_sections_direct returned {} for {} sections (peakDirtySec={} mode={} bitsOrCurve={} palLen={} dirtyCap={} dirtyLin={}); falling back to Java Tier-0",
                rc, sectionCount, maxDirtySec, maxDirtyMode, maxDirtyBits, maxDirtyPal, maxDirtyCap, maxDirtyLin
            );
            return -1;
        }
        final int written = scratch.outWrittenSeg.get(INT_LE, 0L);
        if (written < 0 || written > outCap) {
            LOGGER.warn("[GoldLeaf-WireCodec S-004] Native wire encoder returned invalid byte count {}; falling back to Java Tier-0", written);
            return -1;
        }
        return written;
    }

    static byte[] encodeChunkWireLeaseJavaFallback(final ChunkWireLease lease) {
        final int count = lease.sectionCount();
        final IdMap<BlockState> blockMap = lease.blockGlobalMap() != null
            ? lease.blockGlobalMap()
            : Block.BLOCK_STATE_REGISTRY;
        final ByteBuf raw = Unpooled.buffer(Math.max(256, count * 256));
        try {
            final FriendlyByteBuf out = new FriendlyByteBuf(raw);
            final byte[] biomes = lease.packedBiomeBytes();
            for (int i = 0; i < count; i++) {
                out.writeShort(lease.nonEmptyCount(i));
                out.writeShort(lease.fluidCount(i));
                final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = lease.offHeapSlot(i);
                if (slot != null) {
                    GoldLeafOffHeapBlockSectionBacking.writeVanillaFromLeaseSlot(slot, out, blockMap);
                } else {
                    final ColdSectionBackingSpi<BlockState> legacy = lease.legacyColdSnapshot(i);
                    if (legacy != null) {
                        legacy.writeVanilla(out, blockMap);
                    } else {
                        final PalettedContainer<BlockState> hot = lease.hotStateSnapshot(i);
                        if (hot != null) {
                            hot.write(out, null, i);
                        } else {
                            out.writeByte(0);
                            out.writeVarInt(lease.uniformStateId(i));
                        }
                    }
                }
                final int bLen = lease.biomeLength(i);
                if (bLen > 0) {
                    out.writeBytes(biomes, lease.biomeOffset(i), bLen);
                }
            }
            final byte[] result = new byte[raw.readableBytes()];
            raw.getBytes(0, result);
            return result;
        } finally {
            raw.release();
        }
    }

    private static void writeSparseBiomeDirect(
        final SparseLcaChunkDescriptorSpi desc,
        final int sectionIdx,
        final IdMap<Holder<Biome>> biomeGlobalMap,
        final BiomeCaptureScratch scratch
    ) {
        final FriendlyByteBuf out = scratch.friendly;
        final Holder<Biome> first = desc.getNoiseBiome(sectionIdx, 0, 0, 0);
        final int firstId = biomeGlobalMap.getId(first);
        final int[] distinct = scratch.distinctBiomeIds;
        final byte[] idx64 = scratch.biomeIndices64;
        distinct[0] = firstId;
        idx64[0] = 0;
        int distinctLen = 1;

        for (int cell = 1; cell < 64; cell++) {
            final int qx = cell & 3;
            final int qz = (cell >>> 2) & 3;
            final int qy = (cell >>> 4) & 3;
            final int id = biomeGlobalMap.getId(desc.getNoiseBiome(sectionIdx, qx, qy, qz));
            if (id == firstId) {
                idx64[cell] = 0;
                continue;
            }
            int found = -1;
            for (int k = 1; k < distinctLen; k++) {
                if (distinct[k] == id) {
                    found = k;
                    break;
                }
            }
            if (found < 0) {
                found = distinctLen++;
                distinct[found] = id;
            }
            idx64[cell] = (byte) found;
        }

        if (distinctLen == 1) {
            out.writeByte(0);
            out.writeVarInt(firstId);
            return;
        }
        final int bits = Mth.ceillog2(distinctLen);
        if (bits <= 3) {
            out.writeByte(bits);
            out.writeVarInt(distinctLen);
            for (int k = 0; k < distinctLen; k++) {
                out.writeVarInt(distinct[k]);
            }
            writePacked64(out, bits, idx64, null);
            return;
        }
        final int globalBits = Math.max(1, Mth.ceillog2(biomeGlobalMap.size()));
        out.writeByte(globalBits);
        writePacked64(out, globalBits, idx64, distinct);
    }

    private static void writePacked64(
        final FriendlyByteBuf buffer,
        final int bits,
        final byte[] idx64,
        final int @Nullable [] paletteGlobalIds
    ) {
        final int entriesPerLong = 64 / bits;
        final int numLongs = (64 + entriesPerLong - 1) / entriesPerLong;
        final long mask = (1L << bits) - 1L;
        int cell = 0;
        for (int w = 0; w < numLongs; w++) {
            long word = 0L;
            int shift = 0;
            for (int e = 0; e < entriesPerLong && cell < 64; e++, cell++) {
                final int ord = Byte.toUnsignedInt(idx64[cell]);
                final long val = paletteGlobalIds == null ? ord : paletteGlobalIds[ord];
                word |= (val & mask) << shift;
                shift += bits;
            }
            buffer.writeLong(word);
        }
    }

    static int resolveGlobalBits(final IdMap<BlockState> blockMap) {
        final int size = Math.max(2, blockMap.size());
        return 32 - Integer.numberOfLeadingZeros(size - 1);
    }

    public static ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] captureSections(final LevelChunk levelChunk) {
        final SparseLcaChunkDescriptorSpi desc = levelChunk.paper$getSparseDescriptor();
        final int count = levelChunk.paper$getSectionCountRaw();
        final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots =
            new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[count];
        final net.minecraft.world.level.chunk.PalettedContainerFactory factory =
            desc != null ? levelChunk.getLevel().palettedContainerFactory() : null;
        for (int i = 0; i < count; i++) {
            final LevelChunkSection section = levelChunk.paper$getSectionIfMaterialized(i);
            if (section != null) {
                final ColdSectionBackingSpi<BlockState> directCold = section.paper$getDirectBacking();
                final ColdSectionBackingSpi<BlockState> coldSnap = directCold != null ? directCold.snapshotCopy() : null;
                final BlockState uniformState = (coldSnap == null && !section.paper$hasMaterializedStates())
                    ? section.paper$getUniformState()
                    : null;
                final PalettedContainer<BlockState> hotSnap = (coldSnap == null && uniformState == null)
                    ? section.getStates().copy()
                    : null;
                snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    section.goldleaf$getNonEmptyBlockCount(),
                    section.goldleaf$getFluidCount(),
                    coldSnap,
                    coldSnap != null || uniformState != null ? Block.BLOCK_STATE_REGISTRY : null,
                    hotSnap,
                    section.getBiomes().copy(),
                    uniformState
                );
            } else if (desc != null) {
                final ColdSectionBackingSpi<BlockState> cold = desc.getDirectBacking(i);
                final ColdSectionBackingSpi<BlockState> coldSnap = cold != null ? cold.snapshotCopy() : null;
                final BlockState uniformState = coldSnap == null ? desc.getUniformState(i) : null;
                snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    desc.getNonEmptyBlockCount(i),
                    desc.getFluidCount(i),
                    coldSnap,
                    Block.BLOCK_STATE_REGISTRY,
                    null,
                    desc.createBiomeContainer(i, factory),
                    uniformState
                );
            } else {
                final LevelChunkSection fallback = levelChunk.getSection(i);
                final PalettedContainer<BlockState> states = fallback.getStates();
                final ColdSectionBackingSpi<BlockState> cold = states.paper$getColdBacking();
                final ColdSectionBackingSpi<BlockState> coldSnap = cold != null ? cold.snapshotCopy() : null;
                final PalettedContainer<BlockState> hotSnap = coldSnap == null ? states.copy() : null;
                snapshots[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    fallback.goldleaf$getNonEmptyBlockCount(),
                    fallback.goldleaf$getFluidCount(),
                    coldSnap,
                    coldSnap != null ? states.strategy.globalMap() : null,
                    hotSnap,
                    fallback.getBiomes().copy(),
                    null
                );
            }
        }
        return snapshots;
    }

    public static byte[] encodeSections(final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots) {
        if (snapshots.length > 0 && snapshots.length <= MAX_SECTIONS && GoldLeafNativeBridge.isLcaCodecEnabled()) {
            final byte[] nativeEncoded = tryEncodeSnapshotsNative(snapshots);
            if (nativeEncoded != null) {
                return nativeEncoded;
            }
        }
        return encodeSectionsJava(snapshots);
    }

    static byte[] encodeSectionsJava(final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots) {
        int totalSize = 0;
        for (final ClientboundLevelChunkPacketData.SectionEncodeSnapshot snap : snapshots) {
            totalSize += snap.serializedSize();
        }
        final byte[] encoded = new byte[totalSize];
        final ByteBuf rawBuf = Unpooled.wrappedBuffer(encoded);
        rawBuf.writerIndex(0);
        final FriendlyByteBuf friendly = new FriendlyByteBuf(rawBuf);
        for (int i = 0; i < snapshots.length; i++) {
            snapshots[i].writeTo(friendly, i);
        }
        if (friendly.writerIndex() != friendly.capacity()) {
            throw new IllegalStateException(
                "Didn't fill deferred chunk buffer: expected " + friendly.capacity() + " bytes, got " + friendly.writerIndex()
            );
        }
        return encoded;
    }

    private static byte @Nullable [] tryEncodeSnapshotsNative(
        final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots
    ) {
        final int count = snapshots.length;
        for (int i = 0; i < count; i++) {
            final ColdSectionBackingSpi<BlockState> cold = snapshots[i].coldBackingSnapshot();
            if (cold != null && !(cold instanceof GoldLeafOffHeapBlockSectionBacking)) {
                return null;
            }
        }
        final QsbrReclaimer.EpochPinCounter pin = QsbrReclaimer.pinAsyncLease();
        final long leaseEpoch = pin.epoch();
        final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot[] slots =
            new GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot[count];
        final ColdSectionBackingSpi<BlockState>[] emptyLegacy = new ColdSectionBackingSpi[count];
        final short[] nonEmpty = new short[count];
        final short[] fluid = new short[count];
        final PalettedContainer<BlockState>[] hot = new PalettedContainer[count];
        final int[] uniformIds = new int[count];
        final int[] biomeOffsets = new int[count];
        final int[] biomeLengths = new int[count];
        IdMap<BlockState> blockMap = null;
        try {
            final BiomeCaptureScratch biomeScratch = BIOME_CAPTURE_SCRATCH.get();
            biomeScratch.reset();
            final FriendlyByteBuf biomeBuf = biomeScratch.friendly;
            for (int i = 0; i < count; i++) {
                final ClientboundLevelChunkPacketData.SectionEncodeSnapshot s = snapshots[i];
                nonEmpty[i] = s.nonEmptyBlockCount();
                fluid[i] = s.fluidCount();
                if (blockMap == null && s.blockGlobalMap() != null) {
                    blockMap = s.blockGlobalMap();
                }
                final IdMap<BlockState> curMap = s.blockGlobalMap() != null ? s.blockGlobalMap() : Block.BLOCK_STATE_REGISTRY;
                if (s.coldBackingSnapshot() instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                    final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = offHeap.tryCaptureWireLeaseSlot(leaseEpoch);
                    if (slot == null) {
                        return null;
                    }
                    slots[i] = slot;
                } else if (s.hotStatesSnapshot() != null) {
                    hot[i] = s.hotStatesSnapshot();
                } else {
                    final BlockState st = s.uniformState() != null ? s.uniformState() : Blocks.AIR.defaultBlockState();
                    uniformIds[i] = curMap.getId(st);
                }
                final int bStart = biomeBuf.writerIndex();
                s.biomesSnapshot().write(biomeBuf, null, i);
                biomeOffsets[i] = bStart;
                biomeLengths[i] = biomeBuf.writerIndex() - bStart;
            }
            final int totalBiomes = biomeBuf.writerIndex();
            final byte[] packedBiomes = new byte[totalBiomes];
            biomeScratch.rawBuf.getBytes(0, packedBiomes, 0, totalBiomes);
            final ChunkWireLease ephemeralLease = new ChunkWireLease(
                pin, count, nonEmpty, fluid, slots, emptyLegacy, hot, uniformIds,
                blockMap != null ? blockMap : Block.BLOCK_STATE_REGISTRY,
                packedBiomes, biomeOffsets, biomeLengths
            );
            final NativeWireScratch scratch = NATIVE_WIRE_SCRATCH.get();
            final int written = tryEncodeLeaseNativeIntoScratch(ephemeralLease, scratch);
            if (written < 0) {
                return null;
            }
            final byte[] out = new byte[written];
            if (written > 0) {
                MemorySegment.copy(scratch.outSeg, ValueLayout.JAVA_BYTE, 0L, out, 0, written);
            }
            return out;
        } finally {
            ChunkWireLease.unwindAll(slots, emptyLegacy, count, pin);
        }
    }

    public static void releaseAll(final ClientboundLevelChunkPacketData.SectionEncodeSnapshot @Nullable [] snapshots) {
        if (snapshots == null) {
            return;
        }
        for (final ClientboundLevelChunkPacketData.SectionEncodeSnapshot snap : snapshots) {
            if (snap != null) {
                snap.release();
            }
        }
    }
}
