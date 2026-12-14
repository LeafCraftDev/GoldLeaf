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
        // Tiny budget (1 byte) forces isOverOffHeapBudget() == true after a single slab allocation.
        final GoldLeafActivePinnedArena tightArena = new GoldLeafActivePinnedArena(65536, 0L, 1, 1L);
        final GoldLeafActivePinnedArena.ActiveSlab first = tightArena.checkoutWriterSlab(-1, 64);
        tightArena.returnWriterSlab(first);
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

            // Over-budget fail-closed check (S-004): ActiveSlab copy returns null, while zero-off-heap
            // disk-slice and compact-heap fallbacks still succeed with 0 native bytes and O(K) counts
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
                final GoldLeafOffHeapBlockSectionBacking diskSlice =
                    GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice, "minecraft:overworld");
                assertNotNull(diskSlice, "fromDiskOffHeapSlice allocates 0 native bytes and must stay active over budget");
                assertEquals(saturated, NativeOffHeapAllocator.totalReservedOffHeapBytes());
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
}
