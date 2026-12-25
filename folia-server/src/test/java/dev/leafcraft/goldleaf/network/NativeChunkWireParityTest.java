package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.DataFormatException;
import net.minecraft.SharedConstants;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gate 2A differential wire parity, concurrency, Anti-Xray 6-face border-halo, direct-to-direct
 * {@code libdeflate}, fail-closed error, and stratified throughput suite for
 * {@code gl_lca_encode_chunk_sections_direct} and {@link ChunkWireLease}
 * ({@code goldleaf-ADR-045} ZCR-04, ZCR-05, ZCR-06, ZCR-08).
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-028, goldleaf-ADR-031
 * @trace S-001, S-002, S-004, S-005
 */
final class NativeChunkWireParityTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(NativeChunkWireParityTest.class);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static List<BlockState> distinctBlockStates;
    private static Strategy<BlockState> blockStrategy;
    private static PalettedContainerRO<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> dummyBiomes;

    @BeforeAll
    static void bootstrapRegistry() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        distinctBlockStates = new ArrayList<>(320);
        for (final BlockState state : Block.BLOCK_STATE_REGISTRY) {
            distinctBlockStates.add(state);
            if (distinctBlockStates.size() >= 320) {
                break;
            }
        }
        assertTrue(distinctBlockStates.size() >= 300, "expected >= 300 distinct vanilla block states");
        // Lightweight stub biome container backed by a single null-safe direct holder ID 0 for wire parity.
        final IdMap<Integer> fakeBiomeMap = new IdMap<>() {
            @Override
            public int getId(final Integer value) {
                return value != null ? value : 0;
            }

            @Override
            public Integer byId(final int index) {
                return index;
            }

            @Override
            public int size() {
                return 64;
            }

            @Override
            public java.util.Iterator<Integer> iterator() {
                return List.of(0, 1, 2, 3).iterator();
            }
        };
        @SuppressWarnings({"unchecked", "rawtypes"})
        final PalettedContainerRO<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> container =
            (PalettedContainerRO) new PalettedContainer<>(0, Strategy.createForBiomes(fakeBiomeMap));
        dummyBiomes = container;
    }

    private static GoldLeafOffHeapBlockSectionBacking buildFlatBacking(
        final int flatBits,
        final int palLen,
        final long seed
    ) {
        final Random rng = new Random(seed);
        final BlockState[] palette = new BlockState[palLen];
        final int[] runtimeIds = new int[palLen];
        for (int i = 0; i < palLen; i++) {
            palette[i] = distinctBlockStates.get(i);
            runtimeIds[i] = Block.getId(palette[i]);
        }
        final int byteLen = (4096 * flatBits + 7) >>> 3;
        final ByteBuffer direct = ByteBuffer.allocateDirect(byteLen).order(ByteOrder.LITTLE_ENDIAN);
        final int maxVal = Math.min((1 << flatBits) - 1, Math.max(0, palLen - 1));
        final byte[] packed = new byte[byteLen];
        for (int idx = 0; idx < 4096; idx++) {
            final int ord = palLen == 1 ? 0 : rng.nextInt(maxVal + 1);
            final int bitPos = idx * flatBits;
            final int bIdx = bitPos >>> 3;
            final int bOff = bitPos & 7;
            int w = ord << bOff;
            packed[bIdx] |= (byte) (w & 0xFF);
            if (bOff + flatBits > 8 && bIdx + 1 < byteLen) {
                packed[bIdx + 1] |= (byte) ((w >>> 8) & 0xFF);
            }
            if (bOff + flatBits > 16 && bIdx + 2 < byteLen) {
                packed[bIdx + 2] |= (byte) ((w >>> 16) & 0xFF);
            }
        }
        direct.put(0, packed);
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
                direct, 0, flatBits, palette, -1L, "test:overworld", GoldLeafActivePinnedArena.global()
            );
        assertNotNull(backing, "ActiveSlab flat backing creation must succeed for flatBits=" + flatBits + " palLen=" + palLen);
        return backing;
    }

    private static GoldLeafOffHeapBlockSectionBacking buildDeltaRoaringBacking(
        final int curveId,
        final int palLen,
        final long seed
    ) {
        final Random rng = new Random(seed);
        final int[] runtimeIds = new int[palLen];
        final BlockState[] palette = new BlockState[palLen];
        for (int i = 0; i < palLen; i++) {
            palette[i] = distinctBlockStates.get(i);
            runtimeIds[i] = Block.getId(palette[i]);
        }
        // Build explicit TAG_DELTA_ARRAY (tag=1) minority containers for the exact requested curveId (0..3).
        final int minorityCount = palLen - 1;
        final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        for (int m = 0; m < minorityCount; m++) {
            final int count = 12 + (rng.nextInt(16));
            final int word16 = (1 << 14) | count; // TAG_DELTA_ARRAY = 1
            baos.write((word16 >>> 8) & 0xFF);
            baos.write(word16 & 0xFF);
            int cur = 5 + m * 3;
            for (int r = 0; r < count; r++) {
                final int gap = (r == 0) ? cur : (1 + (rng.nextInt(9)));
                cur += gap;
                baos.write(gap & 0xFF); // strictly < 240 -> single-byte delta
            }
        }
        final byte[] payload = baos.toByteArray();
        final ByteBuffer direct = ByteBuffer.allocateDirect(Math.max(1, payload.length)).order(ByteOrder.LITTLE_ENDIAN);
        direct.put(0, payload);
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                direct,
                0,
                payload.length,
                curveId,
                GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_DELTA_ROARING_FULL_MASK,
                -1L,
                palette,
                runtimeIds,
                "test:overworld",
                GoldLeafActivePinnedArena.global()
            );
        assertNotNull(backing, "ActiveSlab delta-roaring backing creation must succeed for curve=" + curveId);
        return backing;
    }

    private static GoldLeafOffHeapBlockSectionBacking buildEncodedSparseDeltaRoaringBacking(final long seed) {
        final Random rng = new Random(seed);
        final int[] voxels = new int[4096];
        final int maj = Block.getId(distinctBlockStates.get(0));
        java.util.Arrays.fill(voxels, maj);
        // Populate 2 octants sparsely so encodeFromRuntimeVoxels selects partial-mask BLOCK_MODE_DELTA_ROARING.
        for (int i = 0; i < 64; i++) {
            final int yzx = (i & 3) | (((i >> 2) & 3) << 4) | (((i >> 4) & 3) << 8);
            if ((i & 3) == 1) {
                voxels[yzx] = Block.getId(distinctBlockStates.get(1 + rng.nextInt(4)));
            }
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();
        final int payloadLen = encoded.payloadByteLength();
        final int payloadOff = wireFrame.length - payloadLen;
        final ByteBuffer direct = ByteBuffer.allocateDirect(Math.max(1, payloadLen)).order(ByteOrder.LITTLE_ENDIAN);
        direct.put(0, wireFrame, payloadOff, payloadLen);
        final int[] encIds = encoded.paletteRuntimeIds();
        final BlockState[] encPal = new BlockState[encIds.length];
        for (int i = 0; i < encIds.length; i++) {
            encPal[i] = Block.stateById(encIds[i]);
        }
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                direct,
                0,
                payloadLen,
                encoded.curveId(),
                encoded.blockMode(),
                encoded.octreeMask64(),
                encPal,
                encIds,
                "test:overworld",
                GoldLeafActivePinnedArena.global()
            );
        assertNotNull(backing);
        return backing;
    }

    private static ClientboundLevelChunkPacketData.SectionEncodeSnapshot snapshotOf(
        final short nonEmpty,
        final short fluid,
        final GoldLeafOffHeapBlockSectionBacking backing
    ) {
        return new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
            nonEmpty, fluid, backing, Block.BLOCK_STATE_REGISTRY, null, dummyBiomes, null
        );
    }

    private static ClientboundLevelChunkPacketData.SectionEncodeSnapshot hotSnapshotOf(
        final short nonEmpty,
        final short fluid,
        final PalettedContainer<BlockState> hot
    ) {
        return new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
            nonEmpty, fluid, null, Block.BLOCK_STATE_REGISTRY, hot, dummyBiomes, null
        );
    }

    private static ClientboundLevelChunkPacketData.SectionEncodeSnapshot uniformSnapshotOf(
        final short nonEmpty,
        final short fluid,
        final BlockState uniform
    ) {
        return new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
            nonEmpty, fluid, null, Block.BLOCK_STATE_REGISTRY, null, dummyBiomes, uniform
        );
    }

    private static int[] decodeSingleSectionBlockStates(final byte[] wire, final int globalBits) {
        final ByteBuf raw = Unpooled.wrappedBuffer(wire);
        try {
            final FriendlyByteBuf buf = new FriendlyByteBuf(raw);
            buf.readShort(); // nonEmpty
            buf.readShort(); // fluid
            final int bits = buf.readUnsignedByte();
            final int[] out = new int[4096];
            if (bits == 0) {
                final int singleId = buf.readVarInt();
                java.util.Arrays.fill(out, singleId);
                return out;
            }
            int[] pal = null;
            if (bits <= 8) {
                final int palLen = buf.readVarInt();
                pal = new int[palLen];
                for (int i = 0; i < palLen; i++) {
                    pal[i] = buf.readVarInt();
                }
            } else {
                assertEquals(globalBits, bits, "expected globalBits for GlobalPalette");
            }
            final int entriesPerLong = 64 / bits;
            final int numLongs = (4096 + entriesPerLong - 1) / entriesPerLong;
            final long mask = bits >= 32 ? 0xFFFF_FFFFL : ((1L << bits) - 1L);
            int idx = 0;
            for (int w = 0; w < numLongs; w++) {
                long word = buf.readLong();
                for (int e = 0; e < entriesPerLong && idx < 4096; e++, idx++) {
                    final int v = (int) (word & mask);
                    word >>>= bits;
                    out[idx] = pal != null ? pal[v] : v;
                }
            }
            return out;
        } finally {
            raw.release();
        }
    }

    @Test
    void byteExactParityAcrossAllModesCurvesBitWidthsAndDirtyOverlays() {
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled(), "native libgoldleaf_native must be active for Gate 2A");

        final List<GoldLeafOffHeapBlockSectionBacking> toRelease = new ArrayList<>();
        try {
            final GoldLeafOffHeapBlockSectionBacking flat1 = buildFlatBacking(1, 2, 101L);
            final GoldLeafOffHeapBlockSectionBacking flat2 = buildFlatBacking(2, 3, 102L);
            final GoldLeafOffHeapBlockSectionBacking flat3 = buildFlatBacking(3, 6, 103L);
            final GoldLeafOffHeapBlockSectionBacking flat4 = buildFlatBacking(4, 12, 104L);
            final GoldLeafOffHeapBlockSectionBacking flat4Full = buildFlatBacking(4, 16, 105L);
            final GoldLeafOffHeapBlockSectionBacking flat5 = buildFlatBacking(5, 25, 106L);
            final GoldLeafOffHeapBlockSectionBacking flat8Small = buildFlatBacking(8, 20, 107L);
            final GoldLeafOffHeapBlockSectionBacking flat8Fast = buildFlatBacking(8, 140, 108L);
            final GoldLeafOffHeapBlockSectionBacking drYzx = buildDeltaRoaringBacking(0, 6, 201L);
            final GoldLeafOffHeapBlockSectionBacking drH3 = buildDeltaRoaringBacking(1, 8, 202L);
            final GoldLeafOffHeapBlockSectionBacking drYh2 = buildDeltaRoaringBacking(2, 5, 203L);
            final GoldLeafOffHeapBlockSectionBacking drXzy = buildDeltaRoaringBacking(3, 7, 204L);
            final GoldLeafOffHeapBlockSectionBacking drSparse = buildEncodedSparseDeltaRoaringBacking(205L);

            // Dirty linear overlay (5 edits)
            final GoldLeafOffHeapBlockSectionBacking dirtyLinear = buildFlatBacking(4, 6, 301L);
            for (int k = 0; k < 5; k++) {
                dirtyLinear.set(k * 3, k, k * 2, distinctBlockStates.get(40 + k));
            }
            assertTrue(dirtyLinear.isDirtyOverlayLinearForTest());

            // Dirty Fibonacci-hash overlay (40 edits)
            final GoldLeafOffHeapBlockSectionBacking dirtyHash = buildDeltaRoaringBacking(1, 5, 302L);
            for (int k = 0; k < 40; k++) {
                dirtyHash.set(k & 15, (k >> 4) & 15, (k * 5) & 15, distinctBlockStates.get(60 + (k % 12)));
            }
            assertTrue(!dirtyHash.isDirtyOverlayLinearForTest());

            // Dirty overlay overflowing > 256 distinct states -> GlobalPalette!
            final GoldLeafOffHeapBlockSectionBacking dirtyGlobalOverflow = buildFlatBacking(4, 16, 303L);
            for (int k = 0; k < 270; k++) {
                dirtyGlobalOverflow.set(k & 15, (k >> 8) & 15, (k >> 4) & 15, distinctBlockStates.get(k));
            }

            // HOT_MUTABLE PalettedContainers: SingleValuePalette, 4-bit indirect, 5-bit indirect, and >256 GlobalPalette
            final PalettedContainer<BlockState> hotSingle = new PalettedContainer<>(Blocks.STONE.defaultBlockState(), blockStrategy);
            final PalettedContainer<BlockState> hot4 = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            for (int i = 0; i < 10; i++) {
                hot4.set(i, 0, 0, distinctBlockStates.get(i));
            }
            final PalettedContainer<BlockState> hot5 = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            for (int i = 0; i < 20; i++) {
                hot5.set(i & 15, i >> 4, 1, distinctBlockStates.get(i));
            }
            final PalettedContainer<BlockState> hotGlobal = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            for (int i = 0; i < 270; i++) {
                hotGlobal.set(i & 15, (i >> 8) & 15, (i >> 4) & 15, distinctBlockStates.get(i));
            }

            toRelease.addAll(List.of(
                flat1, flat2, flat3, flat4, flat4Full, flat5, flat8Small, flat8Fast,
                drYzx, drH3, drYh2, drXzy, drSparse, dirtyLinear, dirtyHash, dirtyGlobalOverflow
            ));

            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] {
                uniformSnapshotOf((short) 0, (short) 0, Blocks.AIR.defaultBlockState()),
                uniformSnapshotOf((short) 4096, (short) 0, Blocks.STONE.defaultBlockState()),
                snapshotOf((short) 2048, (short) 0, flat1),
                snapshotOf((short) 2500, (short) 10, flat2),
                snapshotOf((short) 3100, (short) 5, flat3),
                snapshotOf((short) 3500, (short) 20, flat4),
                snapshotOf((short) 4000, (short) 0, flat4Full),
                snapshotOf((short) 3800, (short) 15, flat5),
                snapshotOf((short) 3900, (short) 0, flat8Small),
                snapshotOf((short) 4096, (short) 0, flat8Fast),
                snapshotOf((short) 1800, (short) 0, drYzx),
                snapshotOf((short) 1900, (short) 0, drH3),
                snapshotOf((short) 2100, (short) 0, drYh2),
                snapshotOf((short) 2200, (short) 0, drXzy),
                snapshotOf((short) 32, (short) 0, drSparse),
                snapshotOf((short) 3600, (short) 4, dirtyLinear),
                snapshotOf((short) 2300, (short) 0, dirtyHash),
                snapshotOf((short) 4096, (short) 0, dirtyGlobalOverflow),
                hotSnapshotOf((short) 4096, (short) 0, hotSingle),
                hotSnapshotOf((short) 10, (short) 0, hot4),
                hotSnapshotOf((short) 20, (short) 0, hot5),
                hotSnapshotOf((short) 270, (short) 0, hotGlobal)
            };

            final byte[] expectedJava = DeferredChunkSectionCodec.encodeSectionsJava(snapshots);
            final byte[] actualNative = DeferredChunkSectionCodec.encodeSections(snapshots);
            assertArrayEquals(expectedJava, actualNative, "Single-pass C11 SIMD wire bytes must match Java 2-pass bit-for-bit across all 22 section variants");
        } finally {
            for (final GoldLeafOffHeapBlockSectionBacking b : toRelease) {
                b.releaseSnapshotLease();
            }
            QsbrReclaimer.tryAdvanceEpoch();
        }
    }

    @Test
    void supportsCustomDatapackWorldsUpTo128SectionsAndBufferResize() {
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled());
        final GoldLeafOffHeapBlockSectionBacking flat8Fast = buildFlatBacking(8, 140, 999L);
        try {
            // 128 sections x ~4.5 KiB > 560 KiB, exceeding initial 256 KiB worker scratch -> exercises GL_ERR_OUTPUT_TOO_SMALL retry!
            final int count = 128;
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots =
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[count];
            for (int i = 0; i < count; i++) {
                snapshots[i] = (i % 4 == 0)
                    ? uniformSnapshotOf((short) 0, (short) 0, Blocks.AIR.defaultBlockState())
                    : snapshotOf((short) 4096, (short) 0, flat8Fast);
            }
            final byte[] expected = DeferredChunkSectionCodec.encodeSectionsJava(snapshots);
            assertTrue(expected.length > 350_000, "128-section payload must exceed initial 256 KiB scratch to test dynamic resize");
            final byte[] actual = DeferredChunkSectionCodec.encodeSections(snapshots);
            assertArrayEquals(expected, actual, "128-section custom datapack world wire encoding must match Java byte-for-byte");
        } finally {
            flat8Fast.releaseSnapshotLease();
            QsbrReclaimer.tryAdvanceEpoch();
        }
    }

    @Test
    void chunkWireLeaseFreezesDirtyOverlayAcrossConcurrentMutationsAndBalancesPins() {
        final GoldLeafOffHeapBlockSectionBacking dirtySec = buildFlatBacking(4, 6, 777L);
        try {
            dirtySec.set(1, 2, 3, distinctBlockStates.get(50));
            dirtySec.set(4, 5, 6, distinctBlockStates.get(51));

            // Capture baseline wire bytes BEFORE post-lease mutation.
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] preSnap = {
                snapshotOf((short) 3000, (short) 0, dirtySec)
            };
            final byte[] expectedPreMutation = DeferredChunkSectionCodec.encodeSectionsJava(preSnap);

            // Build a ChunkWireLease pinning dirtySec under a live EpochPinCounter.
            final QsbrReclaimer.EpochPinCounter pin = QsbrReclaimer.pinAsyncLease();
            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = dirtySec.tryCaptureWireLeaseSlot(pin.epoch());
            assertNotNull(slot);
            assertEquals(1, dirtySec.gatherWritePinCount(), "ActiveSlab gather-write pin must be held while lease is live");

            final ByteBuf biomeBuf = Unpooled.buffer(8);
            final FriendlyByteBuf fbb = new FriendlyByteBuf(biomeBuf);
            dummyBiomes.write(fbb, null, 0);
            final byte[] biomeBytes = new byte[biomeBuf.readableBytes()];
            biomeBuf.getBytes(0, biomeBytes);
            biomeBuf.release();

            try (ChunkWireLease lease = new ChunkWireLease(
                pin,
                1,
                new short[] { 3000 },
                new short[] { 0 },
                new GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot[] { slot },
                new ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi[1],
                new PalettedContainer[1],
                new int[1],
                Block.BLOCK_STATE_REGISTRY,
                biomeBytes,
                new int[] { 0 },
                new int[] { biomeBytes.length }
            )) {
                // Mutate dirtySec while the lease is active -> frozenEpoch CoW must preserve the lease's snapshot!
                dirtySec.set(1, 2, 3, distinctBlockStates.get(99));
                for (int k = 0; k < 20; k++) {
                    dirtySec.set(k & 15, 7, k & 15, distinctBlockStates.get(100 + k));
                }

                final ByteBuf directOut = DeferredChunkSectionCodec.encodeChunkWireLeaseToDirect(lease, PooledByteBufAllocator.DEFAULT);
                try {
                    assertTrue(directOut.isDirect(), "encodeChunkWireLeaseToDirect must return a pooled direct ByteBuf");
                    final byte[] actualBytes = new byte[directOut.readableBytes()];
                    directOut.getBytes(directOut.readerIndex(), actualBytes);
                    assertArrayEquals(
                        expectedPreMutation,
                        actualBytes,
                        "ChunkWireLease must encode exact point-in-time snapshot despite concurrent dirty-overlay CoW mutations"
                    );
                } finally {
                    directOut.release();
                }

                // Also verify Java Tier-0 fallback preserves exact frozen point-in-time snapshot (S-001, S-004).
                assertArrayEquals(
                    expectedPreMutation,
                    DeferredChunkSectionCodec.encodeChunkWireLeaseJavaFallback(lease),
                    "Java Tier-0 fallback must also read frozen dirty overlay from WireLeaseSlot"
                );

                // Idempotent release must return ActiveSlab gather-write pin to 0 (S-002).
                lease.release();
                lease.release();
                assertTrue(lease.isReleased());
            }
            assertEquals(0, dirtySec.gatherWritePinCount(), "ActiveSlab pin must return to 0 after ChunkWireLease.release()");
            assertEquals(distinctBlockStates.get(99), dirtySec.get(1, 2, 3), "Live backing must retain post-lease mutations");
        } finally {
            dirtySec.releaseSnapshotLease();
            QsbrReclaimer.tryAdvanceEpoch();
        }
    }

    @Test
    void antiXrayMode1AndMode2With192ByteBorderHaloParity() {
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled());
        final int stoneId = 1;
        final int oreId = 500;
        final int airId = 0;
        final int fakeReplA = 501;
        final int fakeReplB = 502;
        final int globalBits = 15;

        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment descs = arena.allocate(GoldLeafNativeBridge.GL_WIRE_DESC_BYTES, 64L);
            final MemorySegment outBuf = arena.allocate(32_768L, 64L);
            final MemorySegment outWritten = arena.allocate(ValueLayout.JAVA_INT, 8L);
            final MemorySegment biomeSeg = arena.allocate(2L);
            biomeSeg.set(ValueLayout.JAVA_BYTE, 0L, (byte) 0);
            biomeSeg.set(ValueLayout.JAVA_BYTE, 1L, (byte) 0);

            final MemorySegment hiddenMask = arena.allocate(512L);
            final MemorySegment opaqueMask = arena.allocate(512L);
            hiddenMask.fill((byte) 0);
            opaqueMask.fill((byte) 0);
            hiddenMask.set(ValueLayout.JAVA_BYTE, oreId, (byte) 1);
            opaqueMask.set(ValueLayout.JAVA_BYTE, stoneId, (byte) 1);
            opaqueMask.set(ValueLayout.JAVA_BYTE, oreId, (byte) 1);

            final MemorySegment repl1 = arena.allocate(4L, 4L);
            repl1.set(INT_LE, 0L, stoneId);

            // Dirty linear overlay on a uniform-stone section:
            //   posA = (x=0, y=5, z=5)  -> on -X boundary (face 0, bit = (5<<4)|5 = 85)
            //   posB = (x=5, y=5, z=5)  -> interior (surrounded by stone on all 6 faces -> ALWAYS hidden!)
            //   posC = (x=15, y=15, z=15) -> corner (+X, +Y, +Z boundary)
            final int posA = (5 << 8) | (5 << 4) | 0;
            final int posB = (5 << 8) | (5 << 4) | 5;
            final int posC = (15 << 8) | (15 << 4) | 15;
            final MemorySegment dirty = arena.allocate(24L, 8L);
            dirty.set(LONG_LE, 0L, ((long) (posA + 1) << 48) | oreId);
            dirty.set(LONG_LE, 8L, ((long) (posB + 1) << 48) | oreId);
            dirty.set(LONG_LE, 16L, ((long) (posC + 1) << 48) | oreId);

            // 192-byte halo (24 x uint64): set ONLY -X face bit 85 opaque; leave +X/+Y/+Z faces exposed (0)!
            final MemorySegment halo192 = arena.allocate(192L, 8L);
            halo192.fill((byte) 0);
            final int bitA = (5 << 4) | 5;
            halo192.set(LONG_LE, (long) (bitA >>> 6) << 3, 1L << (bitA & 63));

            DeferredChunkSectionCodec.writeWireSectionDesc(
                descs, 0,
                0L, 0L, 0L, dirty.address(), biomeSeg.address(),
                hiddenMask.address(), opaqueMask.address(), repl1.address(),
                0L, // intentionally 0 base octree -> dirty-octant OR must still obfuscate dirty ores (S-001)!
                halo192.address(),
                0, 3, stoneId, 512, 512, 1, globalBits,
                GoldLeafNativeBridge.GL_WIRE_AX_FLAG_USE_BORDER_HALO_192,
                (short) 4096, (short) 0, 0, 2,
                GoldLeafNativeBridge.GL_WIRE_SEC_UNIFORM, 0, true, GoldLeafNativeBridge.GL_WIRE_AX_MODE1
            );

            assertEquals(
                GoldLeafNativeBridge.GL_OK,
                GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(descs, 1, outBuf, 32_768, outWritten)
            );
            final int written = outWritten.get(INT_LE, 0L);
            final byte[] wire = new byte[written];
            MemorySegment.copy(outBuf, ValueLayout.JAVA_BYTE, 0L, wire, 0, written);
            final int[] decoded = decodeSingleSectionBlockStates(wire, globalBits);

            assertEquals(stoneId, decoded[posA], "-X boundary ore with opaque halo bit must be obfuscated to stone");
            assertEquals(stoneId, decoded[posB], "interior occluded ore must be obfuscated to stone");
            assertEquals(oreId, decoded[posC], "+X/+Y/+Z corner ore with non-opaque halo must stay visible (S-001)");

            // Mode 2 with ASSUME_BOUNDARY_OPAQUE=0 (exposed boundaries) and 2 replacement IDs.
            final MemorySegment repl2 = arena.allocate(8L, 4L);
            repl2.set(INT_LE, 0L, fakeReplA);
            repl2.set(INT_LE, 4L, fakeReplB);
            // Put one air pocket at (6, 5, 5) so posB is exposed to air and NOT replaced in Mode 2!
            final MemorySegment dirtyMode2 = arena.allocate(8L, 8L);
            final int posAir = (5 << 8) | (5 << 4) | 6;
            dirtyMode2.set(LONG_LE, 0L, ((long) (posAir + 1) << 48) | airId);

            DeferredChunkSectionCodec.writeWireSectionDesc(
                descs, 0,
                0L, 0L, 0L, dirtyMode2.address(), biomeSeg.address(),
                0L, opaqueMask.address(), repl2.address(),
                ~0L, 0L,
                0, 1, stoneId, 0, 512, 2, globalBits,
                0, // assumeBoundaryOpaque = false
                (short) 4095, (short) 0, 0, 2,
                GoldLeafNativeBridge.GL_WIRE_SEC_UNIFORM, 0, true, GoldLeafNativeBridge.GL_WIRE_AX_MODE2
            );
            assertEquals(
                GoldLeafNativeBridge.GL_OK,
                GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(descs, 1, outBuf, 32_768, outWritten)
            );
            final int written2 = outWritten.get(INT_LE, 0L);
            final byte[] wire2 = new byte[written2];
            MemorySegment.copy(outBuf, ValueLayout.JAVA_BYTE, 0L, wire2, 0, written2);
            final int[] decoded2 = decodeSingleSectionBlockStates(wire2, globalBits);

            assertEquals(airId, decoded2[posAir], "air pocket must remain air");
            assertEquals(stoneId, decoded2[posB], "block adjacent to air pocket must NOT be fake-replaced in Mode 2");
            assertEquals(stoneId, decoded2[0], "boundary block with assumeBoundaryOpaque=false must remain unreplaced");
            final int deepInterior = (2 << 8) | (2 << 4) | 2;
            assertTrue(
                decoded2[deepInterior] == fakeReplA || decoded2[deepInterior] == fakeReplB,
                "fully occluded interior stone block must receive Mode 2 replacement"
            );
        }
    }

    @Test
    void directToDirectLibdeflateRoundtripAndCacheBalance() throws Exception {
        final byte[] raw = new byte[49_152];
        final Random rng = new Random(0xD3F1A7EL);
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (i & 31) < 22 ? (byte) (i & 7) : (byte) rng.nextInt(256);
        }

        try (CompressedWireSliceCache cache = new CompressedWireSliceCache(
            PooledByteBufAllocator.DEFAULT, 16, 4L * 1024L * 1024L, 4, true
        )) {
            final ByteBuf srcDirect = PooledByteBufAllocator.DEFAULT.directBuffer(raw.length);
            try {
                srcDirect.writeBytes(raw);
                final CompressedWireSliceCache.SliceKey key =
                    new CompressedWireSliceCache.SliceKey("minecraft:overworld", 7, -9, 4242L);
                cache.putEncodedSectionsDirect(key, srcDirect, true);

                // Uncompressed direct slice parity
                final ByteBuf uncompSlice = cache.acquireUncompressedSlice(key);
                assertNotNull(uncompSlice);
                try {
                    assertTrue(uncompSlice.isDirect());
                    final byte[] got = new byte[uncompSlice.readableBytes()];
                    uncompSlice.getBytes(uncompSlice.readerIndex(), got);
                    assertArrayEquals(raw, got);
                } finally {
                    uncompSlice.release();
                }

                // Compressed direct slice -> direct decompress parity
                final ByteBuf compSlice = cache.acquireCompressedSlice(key);
                assertNotNull(compSlice);
                try {
                    final ByteBuf decompDirect = cache.decompressZlibDirect(compSlice, raw.length, true);
                    try {
                        assertTrue(decompDirect.isDirect());
                        final byte[] got = new byte[decompDirect.readableBytes()];
                        decompDirect.getBytes(decompDirect.readerIndex(), got);
                        assertArrayEquals(raw, got);
                    } finally {
                        decompDirect.release();
                    }

                    // Corrupt direct stream must throw DataFormatException (S-004).
                    final ByteBuf corrupt = PooledByteBufAllocator.DEFAULT.directBuffer(compSlice.readableBytes());
                    try {
                        corrupt.writeBytes(compSlice, compSlice.readerIndex(), compSlice.readableBytes());
                        final int mid = corrupt.readableBytes() / 2;
                        corrupt.setByte(mid, corrupt.getByte(mid) ^ 0xFF);
                        assertThrows(
                            DataFormatException.class,
                            () -> cache.decompressZlibDirect(corrupt, raw.length, true)
                        );
                    } finally {
                        corrupt.release();
                    }
                } finally {
                    compSlice.release();
                }

                // Backward-compatible byte[] getter materializes exact bytes.
                assertArrayEquals(raw, cache.getEncodedSections(key));
            } finally {
                srcDirect.release();
            }
            cache.clear();
            assertEquals(cache.ownedBufAcquires(), cache.ownedBufReleases(), "all pooled direct ByteBufs must be released cleanly (S-002)");
        }
    }

    @Test
    void failClosedErrorHandlingAndNativeBoundsValidation() {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment descs = arena.allocate(GoldLeafNativeBridge.GL_WIRE_DESC_BYTES, 64L);
            final MemorySegment out = arena.allocate(64L, 64L);
            final MemorySegment outWritten = arena.allocate(ValueLayout.JAVA_INT, 8L);

            assertEquals(
                GoldLeafNativeBridge.GL_ERR_NULL,
                GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(descs, 1, out, 64, null)
            );
            assertEquals(
                GoldLeafNativeBridge.GL_ERR_INVALID_ARG,
                GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(descs, -1, out, 64, outWritten)
            );
            assertEquals(
                GoldLeafNativeBridge.GL_ERR_INVALID_ARG,
                GoldLeafNativeBridge.lcaEncodeChunkSectionsDirect(descs, 129, out, 64, outWritten)
            );

            // Reject heap MemorySegment on direct libdeflate entry points (S-004).
            final MemorySegment heapSeg = MemorySegment.ofArray(new byte[64]);
            assertEquals(
                GoldLeafNativeBridge.GL_ERR_INVALID_ARG,
                GoldLeafNativeBridge.deflateCompressDirect(heapSeg, 64, out, 64, 4)
            );
            assertEquals(
                GoldLeafNativeBridge.GL_ERR_INVALID_ARG,
                GoldLeafNativeBridge.deflateDecompressDirect(heapSeg, 64, out, 64)
            );
        }
    }

    @Test
    void dirtyHashOverlay8192SlotsEncodesNativelyWithoutFallback() {
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled());
        final GoldLeafOffHeapBlockSectionBacking heavyDirty = buildFlatBacking(4, 6, 8192L);
        try {
            // Mutate 3,200 distinct voxels (> 3,072 = 75% of 4096) so OffHeapDirtyOverlay rehashes to 8,192 slots.
            for (int pos = 0; pos < 3200; pos++) {
                final int x = pos & 15;
                final int z = (pos >>> 4) & 15;
                final int y = (pos >>> 8) & 15;
                heavyDirty.set(x, y, z, distinctBlockStates.get(40 + (pos % 12)));
            }
            final QsbrReclaimer.EpochPinCounter pin = QsbrReclaimer.pinAsyncLease();
            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot;
            try {
                slot = heavyDirty.tryCaptureWireLeaseSlot(pin.epoch());
                assertNotNull(slot);
                assertTrue(!slot.dirtyIsLinear);
                assertEquals(8192, slot.dirtySlotCap);
                slot.release();
            } finally {
                QsbrReclaimer.releaseAsyncLease(pin);
            }

            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] chunk = {
                snapshotOf((short) 4096, (short) 0, heavyDirty)
            };
            final byte[] ref = DeferredChunkSectionCodec.encodeSectionsJava(chunk);
            final byte[] nat = DeferredChunkSectionCodec.encodeSections(chunk);
            assertArrayEquals(ref, nat, "8192-slot dirty hash overlay must encode natively with bit-exact parity");
        } finally {
            heavyDirty.releaseSnapshotLease();
            QsbrReclaimer.tryAdvanceEpoch();
        }
    }

    @Test
    void stratifiedGate10ThroughputComparison() {
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled());
        final GoldLeafOffHeapBlockSectionBacking flat4 = buildFlatBacking(4, 12, 1001L);
        final GoldLeafOffHeapBlockSectionBacking flat8 = buildFlatBacking(8, 140, 1002L);
        final GoldLeafOffHeapBlockSectionBacking drH3 = buildDeltaRoaringBacking(1, 6, 1003L);
        final GoldLeafOffHeapBlockSectionBacking dirty = buildFlatBacking(4, 8, 1004L);
        for (int k = 0; k < 18; k++) {
            dirty.set(k & 15, (k >> 4) & 15, (k * 3) & 15, distinctBlockStates.get(70 + (k % 8)));
        }
        try {
            final int sections = 24;
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] cleanFlat4 =
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[sections];
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] cleanFlat8 =
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[sections];
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] cleanDr =
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[sections];
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] multiDirty =
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[sections];
            for (int i = 0; i < sections; i++) {
                cleanFlat4[i] = snapshotOf((short) 3200, (short) 0, flat4);
                cleanFlat8[i] = snapshotOf((short) 4096, (short) 0, flat8);
                cleanDr[i] = snapshotOf((short) 2400, (short) 0, drH3);
                multiDirty[i] = (i < 6)
                    ? snapshotOf((short) 3300, (short) 0, dirty)
                    : snapshotOf((short) 3200, (short) 0, flat4);
            }

            final String[] names = { "clean_flat4", "clean_flat8", "clean_delta_roaring", "multi_dirty" };
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[][] strata = {
                cleanFlat4, cleanFlat8, cleanDr, multiDirty
            };
            for (int s = 0; s < strata.length; s++) {
                final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] chunk = strata[s];
                final byte[] ref = DeferredChunkSectionCodec.encodeSectionsJava(chunk);
                final byte[] nat = DeferredChunkSectionCodec.encodeSections(chunk);
                assertArrayEquals(ref, nat, "stratum " + names[s] + " parity mismatch");

                // Warmup
                for (int w = 0; w < 10; w++) {
                    DeferredChunkSectionCodec.encodeSectionsJava(chunk);
                    DeferredChunkSectionCodec.encodeSections(chunk);
                }
                final int iters = 40;
                final long t0 = System.nanoTime();
                long sinkJava = 0L;
                for (int i = 0; i < iters; i++) {
                    sinkJava += DeferredChunkSectionCodec.encodeSectionsJava(chunk).length;
                }
                final long javaNs = System.nanoTime() - t0;

                final long t1 = System.nanoTime();
                long sinkNative = 0L;
                for (int i = 0; i < iters; i++) {
                    sinkNative += DeferredChunkSectionCodec.encodeSections(chunk).length;
                }
                final long nativeNs = System.nanoTime() - t1;
                assertEquals(sinkJava, sinkNative);
                final double speedup = (double) javaNs / Math.max(1L, nativeNs);
                LOGGER.info(
                    "[Gate2A-WireBench] stratum={} java_us={} native_us={} speedup={}x",
                    names[s], javaNs / (iters * 1000L), nativeNs / (iters * 1000L), String.format(java.util.Locale.ROOT, "%.2f", speedup)
                );
            }
        } finally {
            flat4.releaseSnapshotLease();
            flat8.releaseSnapshotLease();
            drH3.releaseSnapshotLease();
            dirty.releaseSnapshotLease();
            QsbrReclaimer.tryAdvanceEpoch();
        }
    }
}
