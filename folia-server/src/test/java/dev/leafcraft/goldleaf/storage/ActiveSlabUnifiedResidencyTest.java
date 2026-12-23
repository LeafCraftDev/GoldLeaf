package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1B verification suite for unified off-heap {@link GoldLeafActivePinnedArena.ActiveSlab}
 * live section residency ({@code goldleaf-ADR-045} {@code ZCR-01}, {@code ZCR-07}).
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-030, goldleaf-ADR-040, anvil-api-ADR-007
 * @trace REQ-RTP-S-001, REQ-RTP-S-002, REQ-RTP-S-004, REQ-RTP-S-005
 */
class ActiveSlabUnifiedResidencyTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void packed2Bit4BitFlatAndDeltaRoaringFactoriesPreserveExactVoxelsAndExtract4BitLongs() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final BlockState[] pal4 = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState()
        };

        // 1. 2-bit packed words -> ActiveSlab + extractFlatBitpackTo4BitLongs parity
        final int[] words256 = new int[256];
        for (int w = 0; w < 256; w++) {
            int word = 0;
            for (int lx = 0; lx < 16; lx++) {
                final int code = ((w * 3 + lx) & 3);
                word |= code << (lx << 1);
            }
            words256[w] = word;
        }
        final GoldLeafOffHeapBlockSectionBacking b2 = GoldLeafOffHeapBlockSectionBacking.fromPacked2BitWordsToActiveSlab(
            words256, pal4, "minecraft:overworld", arena
        );
        assertNotNull(b2);
        assertEquals(GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK, b2.blockMode());
        assertEquals(2, b2.flatBits());
        final long[] longsFrom2 = b2.extractFlatBitpackTo4BitLongs();
        assertNotNull(longsFrom2);
        for (int pos = 0; pos < 4096; pos++) {
            final int w = pos >>> 4;
            final int lx = pos & 15;
            final int expectedCode = (words256[w] >>> (lx << 1)) & 3;
            assertEquals(pal4[expectedCode], b2.getByIndex(pos));
            assertEquals(expectedCode, (int) ((longsFrom2[w] >>> (lx << 2)) & 0xFL));
        }

        // 2. 4-bit packed longs -> ActiveSlab + exact round-trip
        final BlockState[] pal8 = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.OAK_LOG.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState()
        };
        final long[] longs256 = new long[256];
        for (int w = 0; w < 256; w++) {
            long row = 0L;
            for (int lx = 0; lx < 16; lx++) {
                final int code = (w + lx * 5) & 7;
                row |= ((long) code) << (lx << 2);
            }
            longs256[w] = row;
        }
        final GoldLeafOffHeapBlockSectionBacking b4 = GoldLeafOffHeapBlockSectionBacking.fromPacked4BitLongsToActiveSlab(
            longs256, pal8, "minecraft:overworld", arena
        );
        assertNotNull(b4);
        assertEquals(4, b4.flatBits());
        final long[] longsFrom4 = b4.extractFlatBitpackTo4BitLongs();
        assertNotNull(longsFrom4);
        for (int w = 0; w < 256; w++) {
            assertEquals(longs256[w], longsFrom4[w]);
        }
        for (int pos = 0; pos < 4096; pos++) {
            final int code = (int) ((longs256[pos >>> 4] >>> ((pos & 15) << 2)) & 0xFL);
            assertEquals(pal8[code], b4.getByIndex(pos));
        }

        // 3. 1-bit & 3-bit off-heap flat buffer copy -> ActiveSlab + extractFlatBitpackTo4BitLongs parity
        final ByteBuffer buf1 = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 512; i++) {
            buf1.put(i, (byte) ((i * 37) ^ 0xA5));
        }
        final BlockState[] pal2 = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState()
        };
        final GoldLeafOffHeapBlockSectionBacking b1 = GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
            buf1, 0, 1, pal2, -1L, "minecraft:overworld", arena
        );
        assertNotNull(b1);
        final long[] longsFrom1 = b1.extractFlatBitpackTo4BitLongs();
        assertNotNull(longsFrom1);
        for (int pos = 0; pos < 4096; pos++) {
            final int bit = (Byte.toUnsignedInt(buf1.get(pos >>> 3)) >>> (pos & 7)) & 1;
            assertEquals(pal2[bit], b1.getByIndex(pos));
            assertEquals(bit, (int) ((longsFrom1[pos >>> 4] >>> ((pos & 15) << 2)) & 0xFL));
        }

        final ByteBuffer buf3 = ByteBuffer.allocateDirect(1536).order(ByteOrder.LITTLE_ENDIAN);
        final int[] expected3 = new int[4096];
        for (int pos = 0; pos < 4096; pos++) {
            final int ord = (pos * 7 + 3) & 7;
            expected3[pos] = ord;
            final int bitPos = pos * 3;
            final int byteIdx = bitPos >>> 3;
            final int shift = bitPos & 7;
            final int shifted = ord << shift;
            buf3.put(byteIdx, (byte) ((buf3.get(byteIdx) & 0xFF) | (shifted & 0xFF)));
            if (byteIdx + 1 < 1536 && shift + 3 > 8) {
                buf3.put(byteIdx + 1, (byte) ((buf3.get(byteIdx + 1) & 0xFF) | ((shifted >>> 8) & 0xFF)));
            }
        }
        final GoldLeafOffHeapBlockSectionBacking b3 = GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
            buf3, 0, 3, pal8, -1L, "minecraft:overworld", arena
        );
        assertNotNull(b3);
        assertTrue(b3.isDirectGatherWriteCompatible(), "Exact 3-bit 8-state flat section must be gather-write compatible");
        final long[] longsFrom3 = b3.extractFlatBitpackTo4BitLongs();
        assertNotNull(longsFrom3);
        for (int pos = 0; pos < 4096; pos++) {
            assertEquals(pal8[expected3[pos]], b3.getByIndex(pos));
            assertEquals(expected3[pos], (int) ((longsFrom3[pos >>> 4] >>> ((pos & 15) << 2)) & 0xFL));
        }

        // 4. Non-compactStream DELTA_ROARING copy -> ActiveSlab
        final int[] drVoxels = new int[4096];
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        for (int i = 0; i < 4096; i++) {
            final int y = (i >>> 8) & 15;
            drVoxels[i] = y < 4 ? stoneId : (y == 4 ? dirtId : airId);
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(drVoxels);
        assertNotNull(encoded);
        final byte[] wire = encoded.toWireSectionFrameBytes();
        final int payLen = encoded.payloadByteLength();
        final int payOff = wire.length - payLen;
        final ByteBuffer drDirect = ByteBuffer.allocateDirect(payLen + 16).order(ByteOrder.LITTLE_ENDIAN);
        drDirect.put(8, wire, payOff, payLen);
        final int[] drIds = encoded.paletteRuntimeIds();
        final BlockState[] drPal = new BlockState[drIds.length];
        for (int i = 0; i < drIds.length; i++) {
            drPal[i] = Block.stateById(drIds[i]);
        }
        final GoldLeafOffHeapBlockSectionBacking bDr = GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
            drDirect, 8, payLen, encoded.curveId(), encoded.blockMode(), encoded.octreeMask64(),
            drPal, drIds, "minecraft:overworld", arena
        );
        assertNotNull(bDr);
        for (int pos = 0; pos < 4096; pos++) {
            assertEquals(Block.stateById(drVoxels[pos]), bDr.getByIndex(pos));
        }

        // Dirty section must fail-closed on extractFlatBitpackTo4BitLongs (S-004)
        b2.setByIndex(17, Blocks.DIAMOND_BLOCK.defaultBlockState());
        assertNull(b2.extractFlatBitpackTo4BitLongs());
        b2.releaseSnapshotLease();
        b4.releaseSnapshotLease();
        b1.releaseSnapshotLease();
        b3.releaseSnapshotLease();
        bDr.releaseSnapshotLease();
        QsbrReclaimer.tryAdvanceAndDrain(256);
    }

    @Test
    void overOffHeapBudgetFailsClosedOnAllActiveSlabFactories() {
        // Tiny budget (1 byte) forces isOverOffHeapBudget() == true after a single pinned retired slab.
        final GoldLeafActivePinnedArena tightArena = new GoldLeafActivePinnedArena(65536, 0L, 1, 1L);
        final GoldLeafActivePinnedArena.ActiveSlab first = tightArena.checkoutWriterSlab(-1, 64);
        first.beginWaveRead();
        first.retire();
        try {
            assertTrue(tightArena.isOverOffHeapBudget(), "Arena must report over off-heap budget");

            final BlockState[] pal2 = new BlockState[] {
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState()
            };
            assertNull(GoldLeafOffHeapBlockSectionBacking.fromPacked2BitWordsToActiveSlab(new int[256], pal2, null, tightArena));
            assertNull(GoldLeafOffHeapBlockSectionBacking.fromPacked4BitLongsToActiveSlab(new long[256], pal2, null, tightArena));
            assertNull(GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
                ByteBuffer.allocateDirect(512), 0, 1, pal2, -1L, null, tightArena
            ));
            assertNull(GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                ByteBuffer.allocateDirect(64), 0, 16, 0,
                GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_DELTA_ROARING, 1L,
                pal2, new int[] {Block.getId(pal2[0]), Block.getId(pal2[1])}, null, tightArena
            ));
        } finally {
            first.endWaveRead();
            tightArena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void concurrentWriterSlabCheckoutProducesDisjointNonOverlappingSlices() throws Exception {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(128 * 1024, 0L, 16);
        final BlockState[] pal4 = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState()
        };
        final int threads = 8;
        final int perThread = 64;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final List<Callable<List<GoldLeafOffHeapBlockSectionBacking>>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                tasks.add(() -> {
                    final List<GoldLeafOffHeapBlockSectionBacking> out = new ArrayList<>(perThread);
                    for (int n = 0; n < perThread; n++) {
                        final int pattern = ((tid + n) % 3) + 1;
                        final int[] words = new int[256];
                        int row = 0;
                        for (int lx = 0; lx < 16; lx++) {
                            row |= ((lx == 0 ? pattern : (pattern & 3)) << (lx << 1));
                        }
                        java.util.Arrays.fill(words, row);
                        final GoldLeafOffHeapBlockSectionBacking b =
                            GoldLeafOffHeapBlockSectionBacking.fromPacked2BitWordsToActiveSlab(
                                words, pal4, "minecraft:overworld", arena
                            );
                        assertNotNull(b);
                        out.add(b);
                    }
                    return out;
                });
            }
            final List<Future<List<GoldLeafOffHeapBlockSectionBacking>>> futures = pool.invokeAll(tasks);
            final List<GoldLeafOffHeapBlockSectionBacking> all = new ArrayList<>(threads * perThread);
            for (final Future<List<GoldLeafOffHeapBlockSectionBacking>> f : futures) {
                all.addAll(f.get());
            }
            assertEquals(threads * perThread, all.size());
            // Verify zero overlapping slices across identical slab ByteBuffers and intact payloads
            for (int i = 0; i < all.size(); i++) {
                final LcaBlockSection.DirectSectionRef refI = all.get(i).toDirectSectionRef();
                for (int j = i + 1; j < all.size(); j++) {
                    final LcaBlockSection.DirectSectionRef refJ = all.get(j).toDirectSectionRef();
                    if (refI.payloadBuf() == refJ.payloadBuf()) {
                        final int startI = refI.payloadOffset();
                        final int endI = startI + refI.payloadLength();
                        final int startJ = refJ.payloadOffset();
                        final int endJ = startJ + refJ.payloadLength();
                        assertFalse(
                            startI < endJ && startJ < endI,
                            "Overlapping ActiveSlab slice detected: [" + startI + "," + endI + ") vs [" + startJ + "," + endJ + ")"
                        );
                    }
                }
                all.get(i).releaseSnapshotLease();
            }
        } finally {
            pool.shutdownNow();
            QsbrReclaimer.tryAdvanceAndDrain(256);
        }
    }

    @Test
    void dirtyCompactionToActiveSlabAndGatherWritePinReleaseStayBalanced() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final BlockState[] pal4 = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState()
        };
        final int[] words = new int[256];
        for (int w = 0; w < 256; w++) {
            words[w] = (w & 1) == 0 ? 0x5555_5555 : 0xFFFF_FFFF;
        }
        final GoldLeafOffHeapBlockSectionBacking section =
            GoldLeafOffHeapBlockSectionBacking.fromPacked2BitWordsToActiveSlab(
                words, pal4, "minecraft:overworld", arena
            );
        assertNotNull(section);

        section.setByIndex(0, Blocks.DIAMOND_BLOCK.defaultBlockState());
        section.setByIndex(4095, Blocks.GOLD_BLOCK.defaultBlockState());
        assertEquals(2, section.dirtyCount());

        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult res =
            section.compactDirtyToOffHeapSlabOffThread(arena);
        assertNotNull(res);
        final GoldLeafOffHeapBlockSectionBacking compacted = res.compactedBacking();
        assertNotNull(compacted);
        assertEquals(0, compacted.dirtyCount());
        assertEquals(Blocks.DIAMOND_BLOCK.defaultBlockState(), compacted.getByIndex(0));
        assertEquals(Blocks.GOLD_BLOCK.defaultBlockState(), compacted.getByIndex(4095));
        assertEquals(pal4[1], compacted.getByIndex(1));

        // Gather-write pin/release S-002 balance
        assertTrue(compacted.tryPinForGatherWrite());
        assertEquals(1, compacted.gatherWritePinCount());
        final LcaBlockSection.DirectSectionRef ref = compacted.toDirectSectionRef();
        assertNotNull(ref);
        assertTrue(ref.payloadLength() > 0);
        compacted.releaseGatherWritePin();
        assertEquals(0, compacted.gatherWritePinCount());

        section.releaseSnapshotLease();
        compacted.releaseSnapshotLease();
        QsbrReclaimer.tryAdvanceAndDrain(256);
    }

    @Test
    void tryCheckoutWriterSlabEnforcesHardCapAndAccountsWithoutDoubleCounting() {
        QsbrReclaimer.drainQuiescentForTests();
        final long baselineReserved = NativeOffHeapAllocator.totalReservedOffHeapBytes();
        final long baselineLive = NativeOffHeapAllocator.liveAllocatedBytes();
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            256 * 1024, 0L, 4, 512 * 1024
        );
        try {
            final GoldLeafActivePinnedArena.ActiveSlab s1 = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab s2 = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
            assertNotNull(s1);
            assertNotNull(s2);
            assertEquals(512L * 1024L, arena.liveOffHeapBytes());
            final long deltaLive = NativeOffHeapAllocator.liveAllocatedBytes() - baselineLive;
            final long deltaReserved = NativeOffHeapAllocator.totalReservedOffHeapBytes() - baselineReserved;
            assertEquals(
                deltaLive,
                deltaReserved,
                "Unpinned ActiveSlabs must be counted exactly once in Global CAS Ledger (no double-counting)"
            );
            assertTrue(
                deltaReserved >= 512L * 1024L && deltaReserved <= 512L * 1024L + 8192L,
                "Unpinned ActiveSlabs reserved bytes must match 2x256 KiB (+ at most 4 KiB align pad each)"
            );
            assertTrue(arena.isOverOffHeapBudget());

            // 3rd checkout exceeds the 512 KiB hard cap and must fail closed without allocating
            assertNull(arena.tryCheckoutWriterSlab(-1, 64 * 1024));
            assertEquals(512L * 1024L, arena.liveOffHeapBytes());
            assertEquals(baselineReserved + deltaReserved, NativeOffHeapAllocator.totalReservedOffHeapBytes());

            // Retiring s1 pools it so reusing s1 consumes 0 additional bytes
            s1.retire();
            final GoldLeafActivePinnedArena.ActiveSlab reused = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
            assertNotNull(reused, "Pooled slab reuse must succeed even at cap with 0 new bytes");
            assertEquals(512L * 1024L, arena.liveOffHeapBytes());
            assertEquals(baselineReserved + deltaReserved, NativeOffHeapAllocator.totalReservedOffHeapBytes());

            reused.retire();
            s2.retire();
            arena.trimPooledSlabs(Long.MAX_VALUE);
            assertEquals(0L, arena.liveOffHeapBytes());
            assertEquals(baselineReserved, NativeOffHeapAllocator.totalReservedOffHeapBytes());

            // Verify Global CAS Ledger cap couples ExternalReservation + unpinned ActiveSlab cleanly
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(baselineReserved + (512L * 1024L) + 8192L);
            NativeOffHeapAllocator.resetBudgetTelemetryForTest();
            try (NativeOffHeapAllocator.ExternalReservation ext =
                     NativeOffHeapAllocator.tryReserveExternalBytes(256L * 1024L)) {
                assertNotNull(ext);
                final GoldLeafActivePinnedArena.ActiveSlab s3 = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
                assertNotNull(s3);
                assertNull(arena.tryCheckoutWriterSlab(-1, 64 * 1024));
                s3.retire();
                arena.trimPooledSlabs(Long.MAX_VALUE);
            } finally {
                NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
                NativeOffHeapAllocator.resetBudgetTelemetryForTest();
            }
            assertEquals(baselineReserved, NativeOffHeapAllocator.totalReservedOffHeapBytes());
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void overBudgetDirtyOverlayLightDescriptorAndAutosaveFailClosedCleanly() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4, 256 * 1024);
        final BlockState[] pal2 = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState()
        };
        final int[] words = new int[256];
        java.util.Arrays.fill(words, 0x5555_5555);
        final GoldLeafOffHeapBlockSectionBacking section =
            GoldLeafOffHeapBlockSectionBacking.fromPacked2BitWordsToActiveSlab(
                words, pal2, "minecraft:overworld", arena
            );
        assertNotNull(section);

        final long saturatedCap = Math.max(1L, NativeOffHeapAllocator.totalReservedOffHeapBytes());
        NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(saturatedCap);
        NativeOffHeapAllocator.resetBudgetTelemetryForTest();
        try {
            // 1. Over-budget dirty overlay writes across linear -> hash spill must use heap fallback with 0 native overshoot
            for (int i = 0; i < 16; i++) {
                section.setByIndex(i * 17, (i & 1) == 0 ? Blocks.DIAMOND_BLOCK.defaultBlockState() : Blocks.GOLD_BLOCK.defaultBlockState());
            }
            assertEquals(16, section.dirtyCount());
            for (int i = 0; i < 16; i++) {
                final BlockState expected = (i & 1) == 0 ? Blocks.DIAMOND_BLOCK.defaultBlockState() : Blocks.GOLD_BLOCK.defaultBlockState();
                assertEquals(expected, section.getByIndex(i * 17), "Heap-spilled overlay must preserve every dirty block");
            }
            assertTrue(
                NativeOffHeapAllocator.totalReservedOffHeapBytes() <= saturatedCap,
                "Over-budget dirty overlay spill must not breach Global CAS Ledger"
            );
            // Small heap-spilled overlays (< threshold) must stay cold instead of amplifying into full PalettedContainers
            assertFalse(
                section.shouldPromoteToHotMutable(),
                "Small heap-spilled overlay (dirty=16) must stay compact instead of promoting at dirty==1"
            );
            assertFalse(
                section.tryPinForNativeRead(new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView()),
                "Heap-backed dirty overlay must fail closed on native C11 address pin"
            );
            // Sustained edits reaching promotion threshold must still promote even under strictActiveLcaEnabled
            for (int i = 16; i < 128; i++) {
                section.setByIndex(i * 17, (i & 1) == 0 ? Blocks.DIAMOND_BLOCK.defaultBlockState() : Blocks.GOLD_BLOCK.defaultBlockState());
            }
            assertTrue(
                section.shouldPromoteToHotMutable(),
                "Heavy heap-spilled overlay must promote to hot mutable even under strictActiveLcaEnabled="
                    + SectionLifecycleSpi.strictActiveLcaEnabled()
            );
            assertTrue(
                NativeOffHeapAllocator.totalReservedOffHeapBytes() <= saturatedCap,
                "Sustained over-budget dirty edits must never breach Global CAS Ledger"
            );

            // 2. Compact light descriptor builder must fail closed to heap light fallback when over budget
            final byte[] rawLight = new byte[2048];
            for (int i = 0; i < rawLight.length; i++) {
                rawLight[i] = (byte) ((i & 0x0F) | ((i & 0x07) << 4));
            }
            final LcaNativeChunkDescriptor.Builder descBuilder = LcaNativeChunkDescriptor.builder(
                1, 3, net.minecraft.core.Holder.direct(null)
            ).enableCompactLight(true);
            descBuilder.setDirectLightSection(true, 0, LcaDecodedChunkMeta.LIGHT_ARRAY, rawLight, 2);
            final LcaNativeChunkDescriptor desc = descBuilder.build();
            assertFalse(desc.hasCompactLight(), "LcaNativeChunkDescriptor must fall back to non-compact light when over budget");
            assertTrue(NativeOffHeapAllocator.totalReservedOffHeapBytes() <= saturatedCap);

            // 3. AutosaveLcaPackCoordinator.packBatchToSlab must fail closed with OFFHEAP_BUDGET_EXHAUSTED
            final GoldLeafActivePinnedArena exhaustedArena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 1, 256 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab blocker = exhaustedArena.checkoutWriterSlab(-1, 64 * 1024);
            try {
                final LcaSectionPackKernel.SectionInput secIn = new LcaSectionPackKernel.SectionInput(
                    new byte[4096],
                    new int[] {Block.getId(pal2[0]), Block.getId(pal2[1])}
                );
                final AutosaveLcaPackCoordinator.SlabBatchResult res = AutosaveLcaPackCoordinator.packBatchToSlab(
                    List.of(secIn),
                    SectionPackSink.ATTACH_RAM,
                    GoldLeafWorkloadArbiter.global(),
                    null,
                    null,
                    exhaustedArena,
                    System.nanoTime()
                );
                assertTrue(res.slices().isEmpty());
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.OFFHEAP_BUDGET_EXHAUSTED, res.lastSpillReason());
            } finally {
                blocker.retire();
                exhaustedArena.trimPooledSlabs(Long.MAX_VALUE);
            }
        } finally {
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
            NativeOffHeapAllocator.resetBudgetTelemetryForTest();
            section.releaseSnapshotLease();
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.tryAdvanceAndDrain(256);
        }
    }

    @Test
    void partialWriterSlabsWithUsableTailAreRetainedAcrossLargeAndSmallCheckouts() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(1024 * 1024, 0L, 4, 4L * 1024 * 1024);
        try {
            final GoldLeafActivePinnedArena.ActiveSlab first = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
            assertNotNull(first);
            first.commitBytes(512 * 1024); // 512 KiB remains (>= 256 KiB retention floor)
            arena.returnWriterSlab(first);

            // Large checkout (768 KiB) cannot fit in first's 512 KiB tail, but must NOT retire first
            final GoldLeafActivePinnedArena.ActiveSlab second = arena.tryCheckoutWriterSlab(-1, 768 * 1024);
            assertNotNull(second);
            assertFalse(first.isRetired(), "Partial slab with >= 256 KiB free must be retained instead of retired");
            assertEquals(2L * 1024 * 1024, arena.liveOffHeapBytes());
            second.commitBytes(800 * 1024); // 224 KiB remains (< 256 KiB)
            arena.returnWriterSlab(second);

            // Subsequent 256 KiB checkout must reuse retained `first` without allocating a 3rd slab
            final GoldLeafActivePinnedArena.ActiveSlab reused = arena.tryCheckoutWriterSlab(-1, 256 * 1024);
            assertNotNull(reused);
            assertEquals(first, reused, "Smaller wave must reuse retained partial writer slab");
            assertEquals(2L * 1024 * 1024, arena.liveOffHeapBytes());
            reused.retire();
            second.retire();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void fromOffHeapSectionSliceToActiveSlabPreservesPrecomputedCountsAndFailsClosedOverBudget() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4, 512 * 1024);
        final int[] voxels = new int[4096];
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        int expectedNonEmpty = 0;
        int expectedFluid = 0;
        for (int i = 0; i < 4096; i++) {
            final int y = (i >>> 8) & 15;
            if (y < 4) {
                voxels[i] = stoneId;
                expectedNonEmpty++;
            } else if (y == 4) {
                voxels[i] = waterId;
                expectedNonEmpty++;
                expectedFluid++;
            } else {
                voxels[i] = airId;
            }
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final byte[] wire = encoded.toWireSectionFrameBytes();
        final int maxId = Math.max(Math.max(airId, stoneId), waterId);
        final int[] identityPal = new int[maxId + 1];
        for (int i = 0; i < identityPal.length; i++) {
            identityPal[i] = i;
        }
        final LcaBlockSection.OffHeapSectionSlice slice =
            LcaBlockSection.trySliceOffHeapFromBuffer(ByteBuffer.wrap(wire), 0, wire.length, identityPal);
        assertNotNull(slice);

        GoldLeafOffHeapBlockSectionBacking activated = null;
        try {
            activated = GoldLeafOffHeapBlockSectionBacking.fromOffHeapSectionSliceToActiveSlab(
                slice, "minecraft:overworld", arena
            );
            assertNotNull(activated);
            assertNotNull(activated.activeSlab(), "VRAM/frame slice activation must copy into an off-heap ActiveSlab");
            assertEquals(-1, activated.activeSlab().deviceIndex());
            final GoldLeafOffHeapBlockSectionBacking.SectionBlockCounts counts =
                activated.computePrecomputedSectionBlockCounts();
            assertNotNull(counts, "fromOffHeapSectionSliceToActiveSlab must preserve O(paletteSize) precomputed counts");
            assertEquals(expectedNonEmpty, counts.nonEmptyBlockCount());
            assertEquals(expectedFluid, counts.fluidCount());
            for (int pos = 0; pos < 4096; pos++) {
                assertEquals(Block.stateById(voxels[pos]), activated.getByIndex(pos));
            }

            // Over-budget fail-closed check (S-004): retire the active writer slab so the next activation
            // requires a fresh slab allocation; ActiveSlab copy returns null, while zero-off-heap
            // disk-slice and compact-heap fallbacks still succeed with 0 native bytes and O(K) counts
            activated.activeSlab().retire();
            final long saturated = Math.max(1L, NativeOffHeapAllocator.totalReservedOffHeapBytes());
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(saturated);
            try {
                assertNull(
                    GoldLeafOffHeapBlockSectionBacking.fromOffHeapSectionSliceToActiveSlab(
                        slice, "minecraft:overworld", arena
                    ),
                    "fromOffHeapSectionSliceToActiveSlab must fail closed when Global CAS Off-Heap Budget is saturated"
                );
                final GoldLeafOffHeapBlockSectionBacking compactHeap =
                    GoldLeafOffHeapBlockSectionBacking.fromCompactHeapSectionSlice(slice, "minecraft:overworld");
                assertNotNull(compactHeap, "fromCompactHeapSectionSlice must succeed over budget with 0 off-heap bytes");
                assertNull(compactHeap.activeSlab());
                assertNotNull(compactHeap.computePrecomputedSectionBlockCounts());
                assertEquals(expectedNonEmpty, compactHeap.computePrecomputedSectionBlockCounts().nonEmptyBlockCount());
                assertEquals(Block.stateById(voxels[0]), compactHeap.getByIndex(0));
                final long beforeDiskSlice = NativeOffHeapAllocator.totalReservedOffHeapBytes();
                assertTrue(beforeDiskSlice <= saturated);
                final GoldLeafOffHeapBlockSectionBacking diskSlice =
                    GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice, "minecraft:overworld");
                assertNotNull(diskSlice, "fromDiskOffHeapSlice allocates 0 native bytes and must stay active over budget");
                assertEquals(beforeDiskSlice, NativeOffHeapAllocator.totalReservedOffHeapBytes());
            } finally {
                NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
            }
        } finally {
            if (activated != null) {
                activated.releaseSnapshotLease();
            }
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.tryAdvanceAndDrain(256);
        }
    }

    @Test
    void dedicatedGpuWriterSlabHeadroomProtectsGpuSlabsFromCpuStarvationAndReclaim() {
        final int slabBytes = 256 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            slabBytes,
            0L,
            4,
            slabBytes * 4L, // 1024 KiB hard cap
            slabBytes * 2L  // 512 KiB dedicated GPU writer headroom (CPU cap = 512 KiB)
        );
        final List<GoldLeafActivePinnedArena.ActiveSlab> liveSlabs = new ArrayList<>();
        try {
            assertEquals(slabBytes * 2L, arena.effectiveGpuWriterHeadroomBytes());
            assertEquals(slabBytes * 2L, arena.effectiveStandardMaxTotalOffHeapBytes());

            // 1. CPU residency (deviceIndex = -1) fills up to B - H = 512 KiB, then fails closed
            final GoldLeafActivePinnedArena.ActiveSlab cpu1 = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab cpu2 = arena.tryCheckoutWriterSlab(-1, 64 * 1024);
            assertNotNull(cpu1);
            assertNotNull(cpu2);
            liveSlabs.add(cpu1);
            liveSlabs.add(cpu2);
            assertTrue(arena.isOverOffHeapBudget(), "CPU standard ceiling must report saturated at B - H");
            assertFalse(arena.isOverGlobalOffHeapBudget(), "Global ceiling must still have GPU headroom available");
            assertNull(
                arena.tryCheckoutWriterSlab(-1, 64 * 1024),
                "CPU checkout must not consume dedicated GPU writer-slab headroom"
            );

            // 2. GPU writer (deviceIndex = 0) still checks out 2 fresh slabs inside [B - H, B]
            final GoldLeafActivePinnedArena.ActiveSlab gpu1 = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab gpu2 = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            assertNotNull(gpu1, "GPU writer must succeed inside dedicated headroom after CPU saturation");
            assertNotNull(gpu2, "Second GPU writer slab must succeed up to hard ceiling B");
            liveSlabs.add(gpu1);
            liveSlabs.add(gpu2);
            assertEquals(slabBytes * 4L, arena.liveOffHeapBytes());
            assertTrue(arena.isOverGlobalOffHeapBudget());
            assertNull(
                arena.tryCheckoutWriterSlab(0, 64 * 1024),
                "GPU writer must fail closed once full hard ceiling B is reached"
            );

            // 3. Retiring gpu1 keeps it pooled inside [B - H, B], and CPU-only trim must NOT evict it
            gpu1.retire();
            liveSlabs.remove(gpu1);
            assertEquals(slabBytes, arena.pooledOffHeapBytes(), "Emptied GPU slab must remain pooled inside [B - H, B]");
            assertEquals(0L, arena.trimPooledSlabs(slabBytes, false), "CPU reclaim must never evict pooled GPU slabs");
            assertEquals(slabBytes, arena.pooledOffHeapBytes(), "Pooled GPU slab must remain intact after CPU reclaim");

            // GPU writer reuses recycled gpu1 with 0 additional bytes
            final GoldLeafActivePinnedArena.ActiveSlab gpuReused = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            assertNotNull(gpuReused, "GPU writer must reuse its retained pooled slab at cap");
            liveSlabs.add(gpuReused);
            assertEquals(slabBytes * 4L, arena.liveOffHeapBytes());

            // 4. Retiring cpu1 while liveOffHeapBytes > B - H proactively evicts the CPU slab
            cpu1.retire();
            liveSlabs.remove(cpu1);
            assertEquals(
                slabBytes * 3L,
                arena.liveOffHeapBytes(),
                "Emptied CPU slab above standard ceiling B - H must be proactively evicted"
            );
        } finally {
            for (final GoldLeafActivePinnedArena.ActiveSlab s : liveSlabs) {
                s.retire();
            }
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.tryAdvanceAndDrain(256);
        }
    }

    @Test
    void bestFitDeviceWriterPoolPacksTightestTailFirstAndRetainsPartialSlabsAcrossLargeWaves() {
        final int slabBytes = 1024 * 1024; // 1 MiB slabs
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            slabBytes,
            0L,
            16,
            16L * slabBytes,
            0L
        );
        final List<GoldLeafActivePinnedArena.ActiveSlab> tracked = new ArrayList<>();
        final List<java.lang.ref.Cleaner.Cleanable> leases = new ArrayList<>();
        final Object leaseAnchor = new Object();
        try {
            // 1. Check out 4 concurrent slabs and leave staggered partial tails (200, 400, 600, 800 KiB)
            final GoldLeafActivePinnedArena.ActiveSlab s200 = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab s400 = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab s600 = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            final GoldLeafActivePinnedArena.ActiveSlab s800 = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            assertNotNull(s200);
            assertNotNull(s400);
            assertNotNull(s600);
            assertNotNull(s800);
            tracked.addAll(List.of(s200, s400, s600, s800));
            for (final GoldLeafActivePinnedArena.ActiveSlab s : List.of(s200, s400, s600, s800)) {
                leases.add(s.retain(leaseAnchor));
            }
            s200.commitBytes(slabBytes - 200 * 1024);
            s400.commitBytes(slabBytes - 400 * 1024);
            s600.commitBytes(slabBytes - 600 * 1024);
            s800.commitBytes(slabBytes - 800 * 1024);
            // Return tightest first, freshest last so LIFO order would get best-fit wrong
            arena.returnWriterSlab(s200);
            arena.returnWriterSlab(s400);
            arena.returnWriterSlab(s600);
            arena.returnWriterSlab(s800);

            // 2. Large wave (900 KiB) fits none of the 4 partial slabs -> allocates a 5th slab
            // WITHOUT prematurely retiring ANY of the 4 partial slabs (old MAX_RETAINED=2 retired 2!).
            final GoldLeafActivePinnedArena.ActiveSlab s900 = arena.tryCheckoutWriterSlab(0, 900 * 1024);
            assertNotNull(s900);
            tracked.add(s900);
            leases.add(s900.retain(leaseAnchor));
            assertFalse(s200.isRetired(), "200 KiB partial slab must not be retired by a larger wave");
            assertFalse(s400.isRetired(), "400 KiB partial slab must not be retired by a larger wave");
            assertFalse(s600.isRetired(), "600 KiB partial slab must not be retired by a larger wave");
            assertFalse(s800.isRetired(), "800 KiB partial slab must not be retired by a larger wave");
            s900.commitBytes(64 * 1024); // 960 KiB remaining
            arena.returnWriterSlab(s900);

            // 3. Best-fit: 300 KiB checkout MUST pick s400 (tightest eligible), NOT s900 or s800
            final GoldLeafActivePinnedArena.ActiveSlab pick300 = arena.tryCheckoutWriterSlab(0, 300 * 1024);
            assertEquals(s400, pick300, "Best-fit must select tightest eligible slab (s400)");
            arena.returnWriterSlab(pick300);

            // 4. Best-fit: 128 KiB checkout MUST pick s200 and drain it below 64 KiB -> retires packed!
            final GoldLeafActivePinnedArena.ActiveSlab pick128 = arena.tryCheckoutWriterSlab(0, 128 * 1024);
            assertEquals(s200, pick128, "Best-fit must drain tightest eligible slab (s200) first");
            pick128.commitBytes(150 * 1024); // 50 KiB left (< 64 KiB floor -> 95.1% packed)
            arena.returnWriterSlab(pick128);
            assertTrue(s200.isRetired(), "Slab drained below 64 KiB floor must retire packed");

            // 5. Pool overflow (> 8 retained slabs) retires the MOST-FULL slab (smallest remaining),
            // never a nearly-empty slab.
            final List<GoldLeafActivePinnedArena.ActiveSlab> nine = new ArrayList<>();
            for (int i = 0; i < 9; i++) {
                final GoldLeafActivePinnedArena.ActiveSlab s = arena.tryCheckoutWriterSlab(1, 64 * 1024);
                assertNotNull(s);
                leases.add(s.retain(leaseAnchor));
                // Commit descending amounts so index 0 has the smallest remaining (100 KiB)
                s.commitBytes(slabBytes - (100 + i * 80) * 1024);
                nine.add(s);
                tracked.add(s);
            }
            for (final GoldLeafActivePinnedArena.ActiveSlab s : nine) {
                arena.returnWriterSlab(s);
            }
            assertTrue(
                nine.get(0).isRetired(),
                "Overflow eviction must target the most-full slab (smallest remaining tail)"
            );
            for (int i = 1; i < 9; i++) {
                assertFalse(nine.get(i).isRetired(), "Less-full slab #" + i + " must remain retained in writer pool");
            }
        } finally {
            for (final java.lang.ref.Cleaner.Cleanable lease : leases) {
                lease.clean();
            }
            for (final GoldLeafActivePinnedArena.ActiveSlab s : tracked) {
                s.retire();
            }
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.tryAdvanceAndDrain(256);
        }
    }

    @Test
    void evacRegistryModesEvacuateMultiChunkBackingsAndRecycleCleanlyWithoutLeaks() {
        for (final GoldLeafActivePinnedArena.EvacRegistryMode mode : GoldLeafActivePinnedArena.EvacRegistryMode.values()) {
            final int handlesBefore = GoldLeafActivePinnedArena.offHeapEvacHandleLiveCount();
            final long offHeapBefore = NativeOffHeapAllocator.liveAllocatedBytes();
            // 4 MiB slabs hold > 3,000 flat-1bit (512 B) slices, spanning > 6 weak chunks (512) & > 3 off-heap chunks (1024)
            final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
                4 * 1024 * 1024, 0L, 4, 16L * 1024L * 1024L, 0L, mode
            );
            final BlockState stone = Blocks.STONE.defaultBlockState();
            final BlockState air = Blocks.AIR.defaultBlockState();
            final int stoneId = Block.getId(stone);
            final int airId = Block.getId(air);
            final int[] voxels = new int[4096];
            for (int i = 0; i < 4096; i++) {
                voxels[i] = (i & 1) == 0 ? stoneId : airId;
            }
            final List<GoldLeafOffHeapBlockSectionBacking> backings = new ArrayList<>(3200);
            try {
                // Allocate 3,200 backings in waves, releasing earlier ones mid-fill to trigger lazy dead-ref sweep too
                for (int i = 0; i < 3200; i++) {
                    final var res = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                        voxels, arena, Block::stateById, Block::getId, "minecraft:overworld"
                    );
                    assertNotNull(res);
                    final GoldLeafOffHeapBlockSectionBacking b = res.compactedBacking();
                    assertNotNull(b);
                    backings.add(b);
                    // Release 80% as we go to trigger chunk-rollover lazy sweep
                    if (i >= 600 && (i % 5) != 0) {
                        backings.get(i - 600).releaseSnapshotLease();
                    }
                }
                // Release remaining non-survivors up to index 3200 so only ~10% remain live on the source slab
                final List<GoldLeafOffHeapBlockSectionBacking> survivors = new ArrayList<>();
                for (int i = 0; i < backings.size(); i++) {
                    final GoldLeafOffHeapBlockSectionBacking b = backings.get(i);
                    if ((i % 20) == 0 && !b.isLeaseReleased()) {
                        survivors.add(b);
                    } else {
                        b.releaseSnapshotLease();
                    }
                }
                assertFalse(survivors.isEmpty(), "Must retain live survivors for evacuation in mode=" + mode);
                final GoldLeafActivePinnedArena.ActiveSlab srcSlab = survivors.get(0).activeSlab();
                assertNotNull(srcSlab);
                srcSlab.retire();
                assertTrue(srcSlab.liveRefCount() > 0);
                assertTrue(srcSlab.liveOccupancyRatio() < 0.25);

                final int evacuated = arena.evacuateSparseSlabs(0.25, 0L, survivors.size() + 64, System.nanoTime());
                assertEquals(survivors.size(), evacuated, "Every survivor must evacuate in mode=" + mode);
                final GoldLeafActivePinnedArena.ActiveSlab destSlab = survivors.get(0).activeSlab();
                assertNotNull(destSlab);
                for (final GoldLeafOffHeapBlockSectionBacking s : survivors) {
                    assertTrue(s.activeSlab() != srcSlab, "Survivor must move off source slab in mode=" + mode);
                    assertEquals(stone, s.getByIndex(0));
                    assertEquals(air, s.getByIndex(1));
                }
                // Release survivors, retire destination writer slab, and drain QSBR to recycle srcSlab deterministically
                for (final GoldLeafOffHeapBlockSectionBacking s : survivors) {
                    s.releaseSnapshotLease();
                }
                destSlab.retire();
                QsbrReclaimer.drainQuiescentForTests();
                assertEquals(0, srcSlab.liveRefCount(), "Evacuated source slab must reach 0 live refs in mode=" + mode);
                assertEquals(0, destSlab.liveRefCount(), "Destination slab must reach 0 live refs in mode=" + mode);
                assertEquals(0, srcSlab.evacOffHeapChunkCount(), "Evacuated source slab must free all off-heap slot chunks");
                assertEquals(0, destSlab.evacOffHeapChunkCount(), "Destination slab must free all off-heap slot chunks");
                arena.trimPooledSlabs(Long.MAX_VALUE);
            } finally {
                for (final GoldLeafOffHeapBlockSectionBacking b : backings) {
                    b.releaseSnapshotLease();
                }
                arena.trimPooledSlabs(Long.MAX_VALUE);
                QsbrReclaimer.drainQuiescentForTests();
            }
            assertEquals(0L, arena.liveOffHeapBytes(), "Arena must free all slabs in mode=" + mode);
            assertEquals(
                handlesBefore,
                GoldLeafActivePinnedArena.offHeapEvacHandleLiveCount(),
                "Zero handle-table leaks permitted in mode=" + mode
            );
            assertTrue(
                NativeOffHeapAllocator.liveAllocatedBytes() <= offHeapBefore,
                "Zero off-heap metadata/slab leaks permitted in mode=" + mode
                    + " (before=" + offHeapBefore + ", after=" + NativeOffHeapAllocator.liveAllocatedBytes() + ")"
            );
        }
    }

    @Test
    void offHeapSlotConcurrentReleaseDetachAndEvacuateStayLeakFree() throws Exception {
        final int handlesBefore = GoldLeafActivePinnedArena.offHeapEvacHandleLiveCount();
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            2 * 1024 * 1024, 0L, 4, 8L * 1024L * 1024L, 0L, GoldLeafActivePinnedArena.EvacRegistryMode.OFFHEAP_SLOT
        );
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i & 1) == 0 ? stoneId : airId;
        }
        final List<GoldLeafOffHeapBlockSectionBacking> all = new ArrayList<>(400);
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int i = 0; i < 400; i++) {
                final var res = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                    voxels, arena, Block::stateById, Block::getId, "minecraft:overworld"
                );
                assertNotNull(res);
                assertNotNull(res.compactedBacking());
                all.add(res.compactedBacking());
            }
            final GoldLeafActivePinnedArena.ActiveSlab src = all.get(0).activeSlab();
            assertNotNull(src);
            src.retire();

            final List<Future<?>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                for (int i = 0; i < all.size(); i += 2) {
                    all.get(i).releaseSnapshotLease();
                }
            }));
            futures.add(pool.submit(() -> {
                for (int i = 1; i < all.size(); i += 4) {
                    all.get(i).onDetachedFromContainer();
                }
            }));
            futures.add(pool.submit(() -> {
                for (int pass = 0; pass < 8; pass++) {
                    arena.evacuateSparseSlabs(0.95, 0L, 128, System.nanoTime());
                }
            }));
            futures.add(pool.submit(() -> {
                for (int i = 0; i < all.size(); i += 3) {
                    all.get(i).releaseSnapshotLease();
                }
            }));
            for (final Future<?> f : futures) {
                f.get(15L, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5L, java.util.concurrent.TimeUnit.SECONDS);
            for (final GoldLeafOffHeapBlockSectionBacking b : all) {
                b.releaseSnapshotLease();
            }
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
        assertEquals(
            handlesBefore,
            GoldLeafActivePinnedArena.offHeapEvacHandleLiveCount(),
            "Concurrent release/detach/evacuate must leave 0 leaked offheap-slot handles"
        );
    }

    @Test
    void dirtyOverlayTrimsCleanCpuSlabsBeforeHeapFallback() {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        GoldLeafOffHeapBlockSectionBacking.resetDirtyOverlayTrimCooldownForTests();
        final GoldLeafActivePinnedArena global = GoldLeafActivePinnedArena.global();
        global.trimPooledSlabs(Long.MAX_VALUE);

        // Pool one clean CPU slab in the global arena so trimPooledSlabs(..., false) has reclaimable bytes
        final GoldLeafActivePinnedArena.ActiveSlab pooledCpu = global.checkoutWriterSlab(-1, 64 * 1024);
        final int cpuSlabCap = pooledCpu.capacity();
        pooledCpu.retire();
        assertTrue(global.pooledOffHeapBytes() >= cpuSlabCap, "Clean CPU slab should be pooled");

        final GoldLeafActivePinnedArena localArena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 2, 1024 * 1024, 0L);
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i & 1) == 0 ? stoneId : airId;
        }
        final var res = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
            voxels, localArena, Block::stateById, Block::getId, "minecraft:overworld"
        );
        assertNotNull(res);
        final GoldLeafOffHeapBlockSectionBacking backing = res.compactedBacking();
        assertNotNull(backing);

        try {
            // Pin global budget right at current usage so DIRTY_OVERLAY_POOL's first acquire hits the cap
            final long curReserved = NativeOffHeapAllocator.totalReservedOffHeapBytes();
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(curReserved);
            NativeOffHeapAllocator.setGpuWriterHeadroomOverrideBytes(0L);
            GoldLeafOffHeapBlockSectionBacking.resetDirtyOverlayTrimCooldownForTests();

            final long pooledBefore = global.pooledOffHeapBytes();
            backing.setByIndex(0, Blocks.DIAMOND_BLOCK.defaultBlockState());
            assertEquals(Blocks.DIAMOND_BLOCK.defaultBlockState(), backing.getByIndex(0));
            assertTrue(
                global.pooledOffHeapBytes() < pooledBefore,
                "Dirty overlay saturation must trim clean pooled CPU slabs before heap fallback"
            );
        } finally {
            NativeOffHeapAllocator.setGlobalBudgetOverrideBytes(-1L);
            NativeOffHeapAllocator.setGpuWriterHeadroomOverrideBytes(-1L);
            backing.releaseSnapshotLease();
            localArena.trimPooledSlabs(Long.MAX_VALUE);
            global.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
            GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        }
    }

    @Test
    void chunkLeaseGroupConsolidatesAndDeterministicallyRecyclesSlabsWithoutGc() {
        QsbrReclaimer.drainQuiescentForTests();
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4, 4L * 1024L * 1024L, 0L);
        final GoldLeafChunkOffHeapLeaseGroup group = new GoldLeafChunkOffHeapLeaseGroup(24);
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i & 1) == 0 ? stoneId : airId;
        }
        try {
            GoldLeafActivePinnedArena.ActiveSlab sharedSlab = null;
            for (int sec = 0; sec < 12; sec++) {
                final var res = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                    voxels, arena, Block::stateById, Block::getId, "minecraft:overworld"
                );
                assertNotNull(res);
                final GoldLeafOffHeapBlockSectionBacking backing = res.compactedBacking();
                assertNotNull(backing);
                sharedSlab = backing.activeSlab();
                backing.adoptIntoChunkLeaseGroup(group, sec);
                backing.setByIndex(sec, Blocks.DIAMOND_BLOCK.defaultBlockState());
            }
            assertNotNull(sharedSlab);
            assertEquals(12, group.activeLeaseCount());
            assertEquals(12, sharedSlab.liveRefCount());

            // Replacing section 0 deterministically retires the displaced backing via QSBR without waiting for GC
            final var replacement = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
            assertNotNull(replacement);
            assertNotNull(replacement.compactedBacking());
            replacement.compactedBacking().adoptIntoChunkLeaseGroup(group, 0);
            QsbrReclaimer.drainQuiescentForTests();
            assertEquals(12, group.activeLeaseCount());
            assertEquals(12, sharedSlab.liveRefCount(), "Displaced section 0 must retire deterministically via QSBR");

            // Chunk unload retires all 12 sections deterministically (zero System.gc() needed!)
            group.releaseAllOnUnload();
            assertEquals(0, group.activeLeaseCount());
            QsbrReclaimer.drainQuiescentForTests();
            assertEquals(0, sharedSlab.liveRefCount(), "All slab slice leases must drop to 0 after unload + QSBR drain");
        } finally {
            group.releaseAllOnUnload();
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
            GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        }
    }

    @Test
    void detachedSectionRetiresSlabSliceViaQsbrAndSnapshotCopyFailsClosedAfterRelease() {
        QsbrReclaimer.drainQuiescentForTests();
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4, 4L * 1024L * 1024L, 0L);
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i & 1) == 0 ? stoneId : airId;
        }
        try {
            final var res = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
            assertNotNull(res);
            final GoldLeafOffHeapBlockSectionBacking backing = res.compactedBacking();
            assertNotNull(backing);
            final GoldLeafActivePinnedArena.ActiveSlab slab = backing.activeSlab();
            assertNotNull(slab);
            assertEquals(1, slab.liveRefCount());

            // Snapshot retains independent slice refcount
            final var snap = backing.snapshotCopy();
            assertNotNull(snap);
            assertEquals(2, slab.liveRefCount());

            // Detaching the live backing retires its slice via QSBR (1 -> stays alive until QSBR drain, then 2 -> 1)
            backing.onDetachedFromContainer();
            assertNull(backing.snapshotCopy(), "snapshotCopy must fail closed after detachment");
            QsbrReclaimer.drainQuiescentForTests();
            assertEquals(1, slab.liveRefCount(), "Detached backing must release its slab refcount via QSBR");

            // Releasing the snapshot drops liveRefCount to 0 immediately
            snap.releaseSnapshotLease();
            assertEquals(0, slab.liveRefCount());
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
    }

    @Test
    void exclusiveProtoOffHeapFlatWritesSealAndPromoteWithoutHeapFallback() {
        QsbrReclaimer.drainQuiescentForTests();
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 8, 8L * 1024L * 1024L, 0L);
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState[] states20 = new BlockState[] {
            air,
            Blocks.STONE.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.OAK_LOG.defaultBlockState(),
            Blocks.OAK_LEAVES.defaultBlockState(),
            Blocks.COAL_ORE.defaultBlockState(),
            Blocks.IRON_ORE.defaultBlockState(),
            Blocks.GOLD_ORE.defaultBlockState(),
            Blocks.DIAMOND_ORE.defaultBlockState(),
            Blocks.TUFF.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.CLAY.defaultBlockState(),
            Blocks.CALCITE.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(),
            Blocks.COPPER_ORE.defaultBlockState()
        };
        try {
            // 1. Uniform AIR -> exclusive 4-bit ProtoChunk off-heap ActiveSlab: 16 states stay dirtyCount==0
            final GoldLeafOffHeapBlockSectionBacking protoSec = GoldLeafOffHeapBlockSectionBacking.fromUniformToActiveSlab(
                air, states20[1], 17, true, "minecraft:overworld", arena
            );
            assertNotNull(protoSec);
            assertEquals(4, protoSec.flatBits());
            assertEquals(2048, protoSec.payloadLength());
            assertTrue(protoSec.isExclusiveFlatMutable());
            assertEquals(0, protoSec.dirtyCount());
            assertEquals(states20[1], protoSec.getByIndex(17));
            assertEquals(air, protoSec.getByIndex(0));

            for (int i = 2; i < 16; i++) {
                final BlockState prev = protoSec.getAndSet(i & 15, i >>> 8, (i >>> 4) & 15, states20[i]);
                assertEquals(air, prev);
            }
            assertEquals(0, protoSec.dirtyCount(), "Up to 16 states in exclusive 4-bit flat slice must write in-place with 0 dirty overlay");

            // 17th state spills to dirtyOverlay and must be immediately readable BEFORE promotion,
            // while triggering off-heap 4-bit -> 8-bit ActiveSlab promotion
            protoSec.setByIndex(300, states20[16]);
            assertEquals(states20[16], protoSec.getByIndex(300), "17th spilled state in dirtyOverlay must be readable immediately via getByIndex");
            assertFalse(protoSec.isExclusiveFlatMutable(), "Spilling to dirtyOverlay must clear exclusiveFlatMutable");
            assertTrue(protoSec.shouldPromoteToExclusiveFlatOffHeap(), "17th state must request off-heap 8-bit flat promotion");
            final GoldLeafOffHeapBlockSectionBacking wide8 = protoSec.promoteToExclusiveFlatOffHeap(arena);
            assertNotNull(wide8);
            assertEquals(8, wide8.flatBits());
            assertEquals(4096, wide8.payloadLength());
            assertEquals(0, wide8.dirtyCount());
            assertTrue(wide8.isExclusiveFlatMutable());
            wide8.setByIndex(301, states20[17]);
            wide8.setByIndex(302, states20[18]);
            wide8.setByIndex(303, states20[19]);
            assertEquals(0, wide8.dirtyCount(), "8-bit exclusive flat slice must absorb states 18..20 in-place");
            assertEquals(states20[1], wide8.getByIndex(17));
            assertEquals(states20[16], wide8.getByIndex(300));
            assertEquals(states20[19], wide8.getByIndex(303));
            for (int i = 2; i < 16; i++) {
                assertEquals(states20[i], wide8.getByIndex(i));
            }

            // Sealing before LevelChunk publication forces subsequent writes into OffHeapDirtyOverlay
            wide8.sealExclusiveFlatMutable();
            assertFalse(wide8.isExclusiveFlatMutable());
            wide8.setByIndex(500, Blocks.EMERALD_BLOCK.defaultBlockState());
            assertEquals(1, wide8.dirtyCount(), "Post-seal writes must route to concurrent OffHeapDirtyOverlay");
            assertEquals(Blocks.EMERALD_BLOCK.defaultBlockState(), wide8.getByIndex(500));

            // 2. Live LevelChunk uniform -> sealed 1-bit (512 B) off-heap ActiveSlab
            final GoldLeafOffHeapBlockSectionBacking liveSec = GoldLeafOffHeapBlockSectionBacking.fromUniformToActiveSlab(
                air, Blocks.TORCH.defaultBlockState(), 42, false, "minecraft:overworld", arena
            );
            assertNotNull(liveSec);
            assertEquals(1, liveSec.flatBits());
            assertEquals(512, liveSec.payloadLength());
            assertFalse(liveSec.isExclusiveFlatMutable());
            assertEquals(Blocks.TORCH.defaultBlockState(), liveSec.getByIndex(42));
            assertEquals(air, liveSec.getByIndex(43));

            // 3. MODE_DELTA_ROARING ProtoChunk section promotes off-heap to 4-bit exclusive flat at 8 edits
            final int[] drVox = new int[4096];
            final int stoneId = Block.getId(states20[1]);
            final int airId = Block.getId(air);
            for (int i = 0; i < 4096; i++) {
                drVox[i] = i < 2048 ? stoneId : airId;
            }
            final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(drVox);
            assertNotNull(encoded);
            final byte[] wire = encoded.toWireSectionFrameBytes();
            final int payLen = encoded.payloadByteLength();
            final int payOff = wire.length - payLen;
            final ByteBuffer drDirect = ByteBuffer.allocateDirect(payLen).order(ByteOrder.LITTLE_ENDIAN);
            drDirect.put(0, wire, payOff, payLen);
            final int[] drIds = encoded.paletteRuntimeIds();
            final BlockState[] drPal = new BlockState[drIds.length];
            for (int i = 0; i < drIds.length; i++) {
                drPal[i] = Block.stateById(drIds[i]);
            }
            final GoldLeafOffHeapBlockSectionBacking drProto = GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                drDirect, 0, payLen, encoded.curveId(), encoded.blockMode(), encoded.octreeMask64(),
                drPal, drIds, "minecraft:overworld", arena
            );
            assertNotNull(drProto);
            drProto.markProtoChunkPromoEligible();
            for (int i = 0; i < 7; i++) {
                drProto.setByIndex(i, states20[3]);
                assertFalse(drProto.shouldPromoteToExclusiveFlatOffHeap());
            }
            drProto.setByIndex(7, states20[3]);
            assertTrue(drProto.shouldPromoteToExclusiveFlatOffHeap(), "8th dirty edit on ProtoChunk Delta-Roaring must trigger off-heap flat promotion");
            final GoldLeafOffHeapBlockSectionBacking drPromoted = drProto.promoteToExclusiveFlatOffHeap(arena);
            assertNotNull(drPromoted);
            assertEquals(4, drPromoted.flatBits());
            assertEquals(0, drPromoted.dirtyCount());
            assertTrue(drPromoted.isExclusiveFlatMutable());
            for (int i = 0; i < 8; i++) {
                assertEquals(states20[3], drPromoted.getByIndex(i));
            }
            assertEquals(states20[1], drPromoted.getByIndex(8));
            assertEquals(air, drPromoted.getByIndex(2048));

            protoSec.onDetachedFromContainer();
            wide8.onDetachedFromContainer();
            liveSec.onDetachedFromContainer();
            drProto.onDetachedFromContainer();
            drPromoted.onDetachedFromContainer();
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
            GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        }
    }

    @Test
    void exclusiveFlatOctreeMaskStaysExactForCbitT6bAndOreBatchWritesInPlace() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState ironOre = Blocks.IRON_ORE.defaultBlockState();
        final BlockState coalOre = Blocks.COAL_ORE.defaultBlockState();
        final BlockState[] extras = new BlockState[] {
            Blocks.GRANITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.CLAY.defaultBlockState(),
            Blocks.SAND.defaultBlockState()
        };
        try {
            // 1. Non-air uniform base (STONE) -> single DIRT at pos12=0 (octant 0):
            //    ord!=0 exists ONLY in octant 0, so octreeMask64 must be 1L (not -1L).
            final GoldLeafOffHeapBlockSectionBacking sec = GoldLeafOffHeapBlockSectionBacking.fromUniformToActiveSlab(
                stone, dirt, 0, true, "minecraft:overworld", arena
            );
            assertNotNull(sec);
            assertEquals(1L, sec.octreeMask64(), "Non-air uniform flat slice must only mark octants containing ord != 0");

            // Add 7 more distinct states at octants 1..7 so paletteLen == 9 (exact 4-bit gather-write compatible)
            for (int i = 0; i < extras.length; i++) {
                final int pos12 = ((i + 1) & 3) * 4 + ((((i + 1) >>> 2) & 3) << 6);
                sec.setByIndex(pos12, extras[i]);
            }
            assertTrue(sec.isDirectGatherWriteCompatible(), "9-entry 4-bit flat slice must be gather-write compatible");

            // Overwrite voxel 0 back to ord==0 (STONE) so octant 0 becomes all-ord==0
            final BlockState prev = sec.getAndSet(0, 0, 0, stone);
            assertEquals(dirt, prev);
            assertEquals(0, sec.dirtyCount());

            // Seal must recompute exact octreeMask64 (clearing octant 0 bit) so CBIT T6b never fails on reload
            sec.sealExclusiveFlatMutable();
            assertEquals(0L, sec.octreeMask64() & 1L, "CBIT T6b: octant 0 bit must be cleared when overwritten back to ord==0");

            // 2. Exclusive flat ProtoChunk slice must absorb applyMappedOreBatch and applyCoalescedOreRuns in-place
            final GoldLeafOffHeapBlockSectionBacking oreSec = GoldLeafOffHeapBlockSectionBacking.fromUniformToActiveSlab(
                stone, dirt, 4095, true, "minecraft:overworld", arena
            );
            assertNotNull(oreSec);
            final int ironId = Block.getId(ironOre);
            final int coalId = Block.getId(coalOre);
            final int[] batchPos = new int[] { 10, 11, 12, 13, 14, 15, 16, 17, 18, 19 };
            final int[] palRepl = new int[] { ironId, -1 };
            final int mutatedBatch = oreSec.applyMappedOreBatch(batchPos, batchPos.length, palRepl, id -> -1);
            assertEquals(batchPos.length, mutatedBatch);
            assertEquals(0, oreSec.dirtyCount(), "applyMappedOreBatch on exclusiveFlatMutable must write in-place with 0 dirty overlay");
            for (final int p : batchPos) {
                assertEquals(ironOre, oreSec.getByIndex(p));
            }

            final int[] coalPos = new int[] { 20, 21, 22, 23, 24, 25, 26, 27, 28, 29 };
            final int[] runOff = new int[] { 0 };
            final int[] runLen = new int[] { coalPos.length };
            final int[] runVein = new int[] { 0 };
            final int[][] veinPalRepl = new int[][] { new int[] { coalId, -1, -1 } };
            final int mutatedCoal = oreSec.applyCoalescedOreRuns(
                coalPos, runOff, runLen, runVein, 1, coalPos.length, veinPalRepl, (v, id) -> -1
            );
            assertEquals(coalPos.length, mutatedCoal);
            assertEquals(0, oreSec.dirtyCount(), "applyCoalescedOreRuns on exclusiveFlatMutable must write in-place with 0 dirty overlay");
            for (final int p : coalPos) {
                assertEquals(coalOre, oreSec.getByIndex(p));
            }
            assertEquals(stone, oreSec.getByIndex(0));
            assertEquals(dirt, oreSec.getByIndex(4095));

            sec.onDetachedFromContainer();
            oreSec.onDetachedFromContainer();
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
            GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        }
    }

    @Test
    void flatBitpackCompressesToDeltaRoaringWithPooledScratch() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState ironOre = Blocks.IRON_ORE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        try {
            final GoldLeafOffHeapBlockSectionBacking sec = GoldLeafOffHeapBlockSectionBacking.fromUniformToActiveSlab(
                stone, dirt, 0, true, "minecraft:overworld", arena
            );
            assertNotNull(sec);
            assertTrue(sec.isFlatBitPack(), "FlatBitPack backing must report isFlatBitPack() == true");
            for (int i = 1; i <= 16; i++) {
                sec.setByIndex(i, ironOre);
            }
            sec.sealExclusiveFlatMutable();
            final LcaBlockSection.EncodeScratch scratch = new LcaBlockSection.EncodeScratch();
            final LcaBlockSection encoded = sec.toMaterializedLcaSection(scratch);
            assertNotNull(encoded);
            assertTrue(
                encoded.payloadByteLength() < sec.payloadLength(),
                "On-disk Delta-Roaring encode (" + encoded.payloadByteLength() + " B) must compress below 2 KiB RAM flat slice"
            );
            final int[] expected = new int[4096];
            final int[] actualOrds = new int[4096];
            final int[] actual = new int[4096];
            sec.materializeRuntimeVoxelsInto(null, expected);
            encoded.materializeOrdinals(actualOrds);
            final int[] encPal = encoded.paletteRuntimeIds();
            for (int i = 0; i < 4096; i++) {
                actual[i] = encPal[actualOrds[i]];
            }
            org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);

            sec.onDetachedFromContainer();
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
            GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        }
    }

    @Test
    void cpuWriterSlabReusesFromSharedPoolAndDrainsAfterRetire() {
        final long baselineReserved = NativeOffHeapAllocator.totalReservedOffHeapBytes();
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        try {
            final GoldLeafActivePinnedArena.ActiveSlab first = arena.tryCheckoutWriterSlab(-1, 2048);
            assertNotNull(first);
            first.retainSliceManual(2048);
            arena.returnWriterSlab(first);
            // Partially-filled slab with live slices stays reusable in shared temporal-cohort DeviceWriterPool
            arena.trimPooledSlabs(Long.MAX_VALUE);
            assertEquals(0, arena.retiredLiveSlabCount(), "Trim must not prematurely retire partially-filled CPU writer slabs with live slices");
            final GoldLeafActivePinnedArena.ActiveSlab second = arena.tryCheckoutWriterSlab(-1, 2048);
            org.junit.jupiter.api.Assertions.assertSame(first, second, "Shared CPU writer pool must reuse partial slab");
            second.releaseSliceManual(2048);
            second.retire();

            arena.trimPooledSlabs(Long.MAX_VALUE);
            assertEquals(0L, arena.liveOffHeapBytes(), "Retired idle CPU writer slab must drain on trimPooledSlabs");
            assertEquals(baselineReserved, NativeOffHeapAllocator.totalReservedOffHeapBytes());
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
    }
}
