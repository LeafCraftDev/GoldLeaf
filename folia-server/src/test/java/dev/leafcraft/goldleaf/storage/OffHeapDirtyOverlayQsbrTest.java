package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.compute.SectionVoxelTileArena;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.netty.buffer.Unpooled;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1A verification for {@code goldleaf-ADR-045} Milestone 1A: pooled 8-byte
 * {@code OffHeapDirtyOverlay} (hybrid zeroing, linear overwrite, Fibonacci hash spill/rehash),
 * full 32-bit {@code runtime_state_id} preservation, epoch-gated {@code frozenEpoch} CoW,
 * {@code packLightVoxels} inline light hints, zero-copy C11 ABI v2 {@code GlLiveSectionDesc}
 * binding, and concurrent QSBR zero-UAF/zero-leak reclamation ({@code S-001}, {@code S-002}).
 */
class OffHeapDirtyOverlayQsbrTest {

    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static BlockState air;
    private static BlockState stone;
    private static BlockState water;
    private static BlockState glowstone;
    private static BlockState glass;
    private static BlockState obsidian;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        air = Blocks.AIR.defaultBlockState();
        stone = Blocks.STONE.defaultBlockState();
        water = Blocks.WATER.defaultBlockState();
        glowstone = Blocks.GLOWSTONE.defaultBlockState();
        glass = Blocks.GLASS.defaultBlockState();
        obsidian = Blocks.OBSIDIAN.defaultBlockState();
    }

    @AfterEach
    void cleanupQsbr() {
        while (QsbrReclaimer.isCurrentThreadOnline()) {
            QsbrReclaimer.exitToQuiescent();
        }
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
    }

    private static GoldLeafOffHeapBlockSectionBacking createFlatBacking(
        final GoldLeafActivePinnedArena arena,
        final java.util.function.IntFunction<BlockState> stateById,
        final java.util.function.ToIntFunction<BlockState> idByState
    ) {
        final int airId = idByState.applyAsInt(air);
        final int stoneId = idByState.applyAsInt(stone);
        final int[] voxels = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    voxels[LcaSectionBacking.pos12(x, y, z)] = (y < 4) ? stoneId : airId;
                }
            }
        }
        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult res =
            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels,
                arena,
                stateById,
                idByState,
                "test_world"
            );
        assertNotNull(res);
        assertNotNull(res.compactedBacking());
        return res.compactedBacking();
    }

    @Test
    void testLinearInPlaceDuplicateOverwriteSpillToHashAndFullInt32StateIds() {
        final int highCustomId = 0x0012_3456; // > 19-bit (524,287), would have been truncated by legacy STATE_ID_MASK
        final int airId = Block.getId(air);
        final int stoneId = Block.getId(stone);
        final int waterId = Block.getId(water);

        final Map<Integer, BlockState> customById = Map.of(
            airId, air,
            stoneId, stone,
            waterId, water,
            highCustomId, obsidian
        );
        final Map<BlockState, Integer> customToId = Map.of(
            air, airId,
            stone, stoneId,
            water, waterId,
            obsidian, highCustomId
        );

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 1024 * 1024, 4, 16 * 1024 * 1024);
        final GoldLeafOffHeapBlockSectionBacking backing = createFlatBacking(
            arena,
            id -> customById.getOrDefault(id, Block.stateById(id)),
            st -> customToId.getOrDefault(st, Block.getId(st))
        );
        try {
            // Repeatedly toggle the same pos12 in linear mode -> must overwrite in place without spilling to hash!
            for (int toggle = 0; toggle < 25; toggle++) {
                backing.setByIndex(5, (toggle & 1) == 0 ? obsidian : water);
            }
            assertTrue(backing.isDirtyOverlayLinearForTest(), "duplicate pos12 edits must stay in 64 B linear mode");
            assertEquals(8, backing.dirtyOverlayCapacity());
            assertEquals(1, backing.dirtyCount());
            assertEquals(obsidian, backing.getByIndex(5), "full >19-bit runtime_state_id must round-trip without truncation");

            // Fill remaining 7 linear slots (total 8 -> still linear)
            for (int i = 1; i < 8; i++) {
                backing.setByIndex(100 + i, water);
            }
            assertTrue(backing.isDirtyOverlayLinearForTest());
            assertEquals(8, backing.dirtyOverlayCapacity());
            assertEquals(8, backing.dirtyCount());

            // 9th distinct edit spills 8 -> 32 Fibonacci hash table
            backing.setByIndex(200, glowstone);
            assertFalse(backing.isDirtyOverlayLinearForTest(), "9th distinct edit must spill to Fibonacci hash mode");
            assertEquals(32, backing.dirtyOverlayCapacity());
            assertEquals(9, backing.dirtyCount());
            assertEquals(obsidian, backing.getByIndex(5));
            assertEquals(glowstone, backing.getByIndex(200));

            // Push past 75% load factor (24/32) -> rehash 32 -> 64
            for (int i = 0; i < 30; i++) {
                backing.setByIndex(300 + i, (i & 1) == 0 ? obsidian : water);
            }
            assertEquals(64, backing.dirtyOverlayCapacity());
            assertEquals(39, backing.dirtyCount());
            assertEquals(obsidian, backing.getByIndex(5));
            assertEquals(obsidian, backing.getByIndex(300));
            assertEquals(water, backing.getByIndex(301));
            assertEquals(glowstone, backing.getByIndex(200));

            // Verify packLightVoxels reads inline light_hint8 directly from 8-byte dirty entries
            final byte[] lightInfo = new byte[4096];
            final int lightRc = backing.packLightVoxels(lightInfo, 0);
            assertEquals(1, lightRc, "glowstone dirty entry must mark section as light-emitting");
            final int expectedGlowByte = ((glowstone.getLightEmission() & 0x0F) << 4) | (glowstone.getLightDampening() & 0x0F);
            assertEquals((byte) expectedGlowByte, lightInfo[200]);

            // Verify count() sums cleanly to 4,096 voxels
            final int[] totalCount = {0};
            backing.count((st, cnt) -> totalCount[0] += cnt);
            assertEquals(4096, totalCount[0]);
        } finally {
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
    }

    @Test
    void testFrozenEpochCowClonesWhileLeaseActiveAndMutatesInPlaceAfterRelease() {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 1024 * 1024, 4, 16 * 1024 * 1024);
        final GoldLeafOffHeapBlockSectionBacking backing = createFlatBacking(arena, Block::stateById, Block::getId);
        // Sample after ActiveSlab checkout so the assertion measures strictly OffHeapDirtyOverlay + NativeVoxelAuxHolder bytes
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();
        try {
            backing.setByIndex(10, water);
            final long addrInitial = backing.dirtyOverlayAddressForTest();
            assertNotEquals(0L, addrInitial);

            // Pin an async lease and stamp frozenEpoch on the dirty overlay
            final QsbrReclaimer.EpochPinCounter lease = QsbrReclaimer.pinAsyncLease();
            final long stamped = backing.stampFrozenEpochForLease(lease.epoch());
            assertEquals(lease.epoch(), stamped);

            // Edit while async lease is active -> MUST CoW-clone into a fresh block (different off-heap address)
            backing.setByIndex(11, glowstone);
            final long addrAfterCow = backing.dirtyOverlayAddressForTest();
            assertNotEquals(addrInitial, addrAfterCow, "mutation colliding with active async lease must CoW-clone");
            assertEquals(0L, backing.dirtyOverlayFrozenEpochForTest(), "fresh CoW block starts unfrozen");
            assertEquals(water, backing.getByIndex(10));
            assertEquals(glowstone, backing.getByIndex(11));

            // Stamp again under the same lease, then release lease + advance safeEpoch
            backing.stampFrozenEpochForLease(lease.epoch());
            assertEquals(lease.epoch(), backing.dirtyOverlayFrozenEpochForTest());
            QsbrReclaimer.releaseAsyncLease(lease);
            QsbrReclaimer.drainQuiescentForTests();
            assertTrue(lease.epoch() < QsbrReclaimer.cachedSafeEpoch());

            // Subsequent edit MUST clear frozenEpoch = 0 and mutate IN PLACE (same off-heap address, 0 CoW!)
            backing.setByIndex(12, glass);
            assertEquals(addrAfterCow, backing.dirtyOverlayAddressForTest(), "expired frozenEpoch must mutate in place with zero CoW");
            assertEquals(0L, backing.dirtyOverlayFrozenEpochForTest());
            assertEquals(glass, backing.getByIndex(12));
        } finally {
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "all off-heap overlay & aux bytes must reclaim cleanly");
    }

    @Test
    void testNativeLiveFlatViewDirectOverlayBindingAndC11AbiV2Parity() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native ABI v2 must be loaded");
        assertEquals(GoldLeafNativeBridge.EXPECTED_ABI_VERSION, GoldLeafNativeBridge.abiVersion());

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 1024 * 1024, 4, 16 * 1024 * 1024);
        final GoldLeafOffHeapBlockSectionBacking backing = createFlatBacking(arena, Block::stateById, Block::getId);
        try {
            // 1. Linear mode (3 edits)
            backing.setByIndex(LcaSectionBacking.pos12(2, 6, 3), water);
            backing.setByIndex(LcaSectionBacking.pos12(4, 7, 5), stone);
            backing.setByIndex(LcaSectionBacking.pos12(1, 0, 1), air);

            verifyC11SampleParity(backing, true);

            // 2. Hash mode (20 edits -> 32-slot Fibonacci hash)
            for (int i = 0; i < 20; i++) {
                final BlockState st = (i % 3 == 0) ? water : ((i % 3 == 1) ? stone : air);
                backing.setByIndex(LcaSectionBacking.pos12(i & 15, 8 + (i >> 4), (i * 7) & 15), st);
            }
            verifyC11SampleParity(backing, false);

            // Verify compact palette_runtime_ids are appended inside NativeVoxelAuxHolder
            final long palIdsAddr = backing.nativeVoxelAuxPaletteIdsAddressForTest();
            assertNotEquals(0L, palIdsAddr);
            final MemorySegment palSeg = MemorySegment.ofAddress(palIdsAddr).reinterpret(8L);
            final int id0 = palSeg.get(INT_LE, 0L);
            final int id1 = palSeg.get(INT_LE, 4L);
            assertTrue(
                (id0 == Block.getId(stone) && id1 == Block.getId(air))
                    || (id0 == Block.getId(air) && id1 == Block.getId(stone)),
                "compact palette_runtime_ids must store section palette runtime IDs"
            );
        } finally {
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
    }

    private static void verifyC11SampleParity(
        final GoldLeafOffHeapBlockSectionBacking backing,
        final boolean expectLinear
    ) {
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view =
            new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView();
        QsbrReclaimer.enterOnline();
        try {
            assertTrue(backing.tryPinForNativeRead(view));
            try {
                assertEquals(backing.dirtyOverlayAddressForTest(), view.dirtyEntriesAddr, "C11 must bind directly to live OffHeapDirtyOverlay");
                assertEquals(expectLinear ? (byte) 1 : (byte) 0, view.dirtyIsLinear);
                assertEquals(expectLinear ? backing.dirtyCount() : backing.dirtyOverlayCapacity(), view.dirtySlotCap);

                try (Arena temp = Arena.ofConfined()) {
                    final MemorySegment descSeg = temp.allocate(32L, 8L);
                    descSeg.set(LONG_LE, 0L, view.payloadAddr);
                    descSeg.set(LONG_LE, 8L, view.paletteFlagsAddr);
                    descSeg.set(LONG_LE, 16L, view.dirtyEntriesAddr);
                    descSeg.set(SHORT_LE, 24L, (short) view.dirtySlotCap);
                    descSeg.set(SHORT_LE, 26L, (short) view.palLen);
                    descSeg.set(ValueLayout.JAVA_BYTE, 28L, (byte) view.flatBits);
                    descSeg.set(ValueLayout.JAVA_BYTE, 29L, view.tileMode);
                    descSeg.set(ValueLayout.JAVA_BYTE, 30L, view.summaryMask);
                    descSeg.set(ValueLayout.JAVA_BYTE, 31L, view.dirtyIsLinear);

                    final MemorySegment outFlags = temp.allocate(4096L, 64L);
                    assertEquals(GoldLeafNativeBridge.GL_OK, GoldLeafNativeBridge.sampleLiveDescBatch(descSeg, outFlags));
                    for (int pos12 = 0; pos12 < 4096; pos12++) {
                        final byte expected = SectionVoxelTileArena.classifyBlockState(backing.getByIndex(pos12));
                        final byte actual = outFlags.get(ValueLayout.JAVA_BYTE, pos12);
                        assertEquals(expected, actual, "C11 ABI v2 voxel mismatch at pos12=" + pos12 + " linear=" + expectLinear);
                    }
                }
            } finally {
                backing.releaseGatherWritePin();
            }
        } finally {
            QsbrReclaimer.exitToQuiescent();
        }
    }

    @Test
    void testConcurrentSingleWriterAndMultiReadersUnderQsbrZeroUafZeroLeak() throws Exception {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 2 * 1024 * 1024, 4, 16 * 1024 * 1024);
        final GoldLeafOffHeapBlockSectionBacking backing = createFlatBacking(arena, Block::stateById, Block::getId);
        // Sample after ActiveSlab checkout so the assertion measures strictly OffHeapDirtyOverlay + NativeVoxelAuxHolder bytes
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                final int readerId = r;
                futures.add(exec.submit(() -> {
                    final byte[] lightBuf = new byte[4096];
                    final FriendlyByteBuf wireBuf = new FriendlyByteBuf(Unpooled.buffer(8192));
                    try {
                        int iter = 0;
                        while (running.get() && failure.get() == null) {
                            final int pos = (iter * 13 + readerId * 7) & 0xFFF;
                            final BlockState st = backing.getByIndex(pos);
                            assertNotNull(st);
                            if ((iter & 7) == 0) {
                                backing.packLightVoxels(lightBuf, 0);
                            }
                            if ((iter & 15) == 0) {
                                wireBuf.clear();
                                backing.writeVanilla(wireBuf, Block.BLOCK_STATE_REGISTRY);
                                assertTrue(wireBuf.readableBytes() > 0);
                            }
                            iter++;
                        }
                    } catch (final Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        wireBuf.release();
                    }
                }));
            }

            // Single writer mutating through linear -> 32 -> 64 -> 128 -> 256 hash growths + frozenEpoch CoW
            final BlockState[] states = { water, glowstone, glass, obsidian, stone, air };
            for (int step = 0; step < 300 && failure.get() == null; step++) {
                QsbrReclaimer.enterOnline();
                QsbrReclaimer.EpochPinCounter lease = null;
                try {
                    if ((step % 25) == 0) {
                        lease = QsbrReclaimer.pinAsyncLease();
                        backing.stampFrozenEpochForLease(lease.epoch());
                    }
                    backing.setByIndex((step * 17) & 0xFFF, states[step % states.length]);
                } finally {
                    if (lease != null) {
                        QsbrReclaimer.releaseAsyncLease(lease);
                    }
                    QsbrReclaimer.exitToQuiescent();
                    QsbrReclaimer.tryAdvanceAndDrain(QsbrReclaimer.DEFAULT_DRAIN_BUDGET);
                }
            }

            running.set(false);
            for (final Future<?> f : futures) {
                f.get(15L, TimeUnit.SECONDS);
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent OffHeapDirtyOverlay QSBR stress failed", failure.get());
            }
        } finally {
            running.set(false);
            exec.shutdownNow();
            exec.awaitTermination(5L, TimeUnit.SECONDS);
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "zero off-heap bytes leaked after stress");
    }

    @Test
    void testCleanSectionQsbrBypassAndNaturalSpawnerFortressPreCheck() {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 1024 * 1024, 4, 16 * 1024 * 1024);
        final GoldLeafOffHeapBlockSectionBacking backing = createFlatBacking(arena, Block::stateById, Block::getId);
        try {
            // Clean section read bypasses QSBR without entering online state and reads exact voxels
            assertEquals(0L, backing.dirtyOverlayAddressForTest());
            assertEquals(stone, backing.getByIndex(LcaSectionBacking.pos12(0, 0, 0)));
            assertEquals(air, backing.getByIndex(LcaSectionBacking.pos12(15, 15, 15)));

            // Write attaches OffHeapDirtyOverlay and subsequent read observes mutation immediately (S-001)
            final int editPos = LcaSectionBacking.pos12(3, 5, 7);
            backing.setByIndex(editPos, obsidian);
            assertNotEquals(0L, backing.dirtyOverlayAddressForTest());
            assertEquals(obsidian, backing.getByIndex(editPos));
            assertEquals(stone, backing.getByIndex(LcaSectionBacking.pos12(0, 0, 0)));
        } finally {
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }

        // Verify NaturalSpawner.goldleaf$chunkMayHaveFortress skips chunks with no fortress structure references (S-001)
        final net.minecraft.world.level.levelgen.structure.Structure mockFortress =
            org.mockito.Mockito.mock(net.minecraft.world.level.levelgen.structure.Structure.class);
        final net.minecraft.world.level.chunk.ChunkAccess emptyChunk =
            org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
        org.mockito.Mockito.when(emptyChunk.getAllReferences()).thenReturn(java.util.Collections.emptyMap());
        assertFalse(net.minecraft.world.level.NaturalSpawner.goldleaf$chunkMayHaveFortress(emptyChunk, mockFortress));
        assertFalse(net.minecraft.world.level.NaturalSpawner.goldleaf$chunkMayHaveFortress(null, mockFortress));
        assertFalse(net.minecraft.world.level.NaturalSpawner.goldleaf$chunkMayHaveFortress(emptyChunk, null));

        final net.minecraft.world.level.chunk.ChunkAccess fortressChunk =
            org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
        final it.unimi.dsi.fastutil.longs.LongSet refSet = it.unimi.dsi.fastutil.longs.LongSets.singleton(0L);
        org.mockito.Mockito.when(fortressChunk.getAllReferences()).thenReturn(java.util.Map.of(mockFortress, refSet));
        org.mockito.Mockito.when(fortressChunk.getReferencesForStructure(mockFortress)).thenReturn(refSet);
        assertTrue(net.minecraft.world.level.NaturalSpawner.goldleaf$chunkMayHaveFortress(fortressChunk, mockFortress));
    }

    @Test
    void testMaterializeDirtyMergedVoxelsIntoConcurrentConsistencyAndZeroSlabLeak() throws Exception {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 2 * 1024 * 1024, 4, 16 * 1024 * 1024);
        final int[] baseVoxels = new int[4096];
        final BlockState[] palette6 = { stone, air, water, glowstone, glass, obsidian };
        for (int i = 0; i < 4096; i++) {
            baseVoxels[i] = Block.getId(palette6[i % palette6.length]);
        }
        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult res =
            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                baseVoxels, arena, Block::stateById, Block::getId, "test_world"
            );
        assertNotNull(res);
        final GoldLeafOffHeapBlockSectionBacking backing = res.compactedBacking();
        assertNotNull(backing);
        // Palette size 6 -> flatBits=4 != ceilLog2(6)=3 -> previously leaked a throwaway slab on autosave
        assertFalse(backing.isDirectGatherWriteCompatible());

        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final ExecutorService exec = Executors.newFixedThreadPool(3);
        try {
            final int[] cleanDst = new int[4096];
            assertFalse(backing.materializeDirtyMergedVoxelsInto(cleanDst), "Clean backing must return false");

            final long slabsBefore = arena.totalSlabsAllocated();
            backing.setByIndex(0, glowstone);
            final int[] dirtyDst = new int[4096];
            assertTrue(backing.materializeDirtyMergedVoxelsInto(dirtyDst));
            assertEquals(Block.getId(glowstone), dirtyDst[0]);
            final io.github.dailystruggle.anvil.LcaBlockSection encoded =
                io.github.dailystruggle.anvil.LcaBlockSection.encodeFromRuntimeVoxels(dirtyDst);
            assertNotNull(encoded);
            assertEquals(Block.getId(glowstone), encoded.queryVoxelRuntimeId(0));
            assertEquals(slabsBefore, arena.totalSlabsAllocated(), "Direct Delta-Roaring encode must allocate 0 slabs");

            // Concurrent readers calling materializeDirtyMergedVoxelsInto while single writer mutates across growths & CoW
            final List<Future<?>> futures = new ArrayList<>();
            for (int r = 0; r < 3; r++) {
                futures.add(exec.submit(() -> {
                    final int[] dst = new int[4096];
                    try {
                        while (running.get() && failure.get() == null) {
                            if (backing.materializeDirtyMergedVoxelsInto(dst)) {
                                for (int idx = 0; idx < 4096; idx += 31) {
                                    assertNotNull(Block.stateById(dst[idx]), "Invalid state ID at " + idx);
                                }
                            }
                        }
                    } catch (final Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                }));
            }

            for (int step = 0; step < 250 && failure.get() == null; step++) {
                QsbrReclaimer.enterOnline();
                try {
                    backing.setByIndex((step * 23) & 0xFFF, palette6[(step + 2) % palette6.length]);
                } finally {
                    QsbrReclaimer.exitToQuiescent();
                    QsbrReclaimer.tryAdvanceAndDrain(QsbrReclaimer.DEFAULT_DRAIN_BUDGET);
                }
            }
            running.set(false);
            for (final Future<?> f : futures) {
                f.get(15L, TimeUnit.SECONDS);
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent materializeDirtyMergedVoxelsInto failed", failure.get());
            }

            // Quiescent snapshot must match backing.getByIndex bit-for-bit across all 4,096 voxels
            assertTrue(backing.materializeDirtyMergedVoxelsInto(dirtyDst));
            for (int idx = 0; idx < 4096; idx++) {
                assertEquals(Block.getId(backing.getByIndex(idx)), dirtyDst[idx], "Mismatch at pos12=" + idx);
            }
        } finally {
            running.set(false);
            exec.shutdownNow();
            exec.awaitTermination(5L, TimeUnit.SECONDS);
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
    }

    @Test
    void testMultiPaletteApplyMappedOreBatchPreSizesHashWithoutRehashCascade() {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 2 * 1024 * 1024, 4, 16 * 1024 * 1024);
        final int stoneId = Block.getId(stone);
        final int airId = Block.getId(air);
        final int glowId = Block.getId(glowstone);
        final int obsId = Block.getId(obsidian);
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 5 == 0) ? airId : stoneId;
        }
        voxels[1] = Block.getId(water);
        voxels[2] = Block.getId(glass);
        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult res =
            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test_world"
            );
        assertNotNull(res);
        final GoldLeafOffHeapBlockSectionBacking backing = res.compactedBacking();
        assertNotNull(backing);
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();

        try {
            final BlockState[] pal = backing.paletteRef();
            assertTrue(pal.length > 1, "Expected multi-palette backing");
            final int[] noMatchRepl = new int[pal.length];
            java.util.Arrays.fill(noMatchRepl, -1);

            // 1. Non-matching multi-palette ore batch must allocate zero overlay
            final int[] airPositions = new int[20];
            for (int i = 0; i < airPositions.length; i++) {
                airPositions[i] = i * 5;
            }
            assertEquals(0, backing.applyMappedOreBatch(airPositions, airPositions.length, noMatchRepl, id -> -1));
            assertEquals(0, backing.dirtyCount());
            assertEquals(0, backing.dirtyOverlayCapacity());

            // 2. Matching multi-palette batch (> LINEAR_CAP) pre-sizes hash table once without linear->hash cascade
            final int[] stoneRepl = new int[pal.length];
            for (int p = 0; p < pal.length; p++) {
                stoneRepl[p] = pal[p] == stone ? glowId : -1;
            }
            final int[] pos12Buf = new int[40];
            int pIdx = 0;
            // Include leading non-matching positions (air at 0, 5, 10)
            pos12Buf[pIdx++] = 0;
            pos12Buf[pIdx++] = 5;
            pos12Buf[pIdx++] = 10;
            // 35 distinct stone positions
            int candidate = 16;
            int firstStonePos = -1;
            while (pIdx < 38) {
                if (candidate % 5 != 0) {
                    if (firstStonePos < 0) {
                        firstStonePos = candidate;
                    }
                    pos12Buf[pIdx++] = candidate;
                }
                candidate++;
            }
            // 2 duplicate positions hitting dirtyStateIdMapper (glowstone -> obsidian)
            pos12Buf[pIdx++] = firstStonePos;
            pos12Buf[pIdx++] = firstStonePos;

            final java.util.concurrent.atomic.AtomicInteger mapperCalls = new java.util.concurrent.atomic.AtomicInteger();
            final int mutated = backing.applyMappedOreBatch(pos12Buf, pos12Buf.length, stoneRepl, dirtyId -> {
                mapperCalls.incrementAndGet();
                return dirtyId == glowId ? obsId : -1;
            });
            // 35 stone -> glowstone + 1 first duplicate (glowstone -> obsidian); 2nd duplicate sees obsidian -> -1
            assertEquals(36, mutated);
            assertEquals(2, mapperCalls.get());
            assertEquals(35, backing.dirtyCount(), "Exact distinct dirty count expected");
            assertTrue(backing.dirtyOverlayCapacity() >= 64, "Hash overlay must be pre-sized >= 64");
            assertEquals(obsidian, backing.getByIndex(firstStonePos), "Duplicate position must apply dirtyStateIdMapper");
            assertEquals(air, backing.getByIndex(0), "Non-matching air position must remain untouched");
        } finally {
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "zero off-heap bytes leaked");
    }

    @Test
    void testApplyCoalescedOreRunsMatchesSequentialMultiVeinParityAndZeroLeak() {
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 2 * 1024 * 1024, 4, 16 * 1024 * 1024);
        final int stoneId = Block.getId(stone);
        final int airId = Block.getId(air);
        final int waterId = Block.getId(water);
        final int glassId = Block.getId(glass);
        final int glowId = Block.getId(glowstone);
        final int obsId = Block.getId(obsidian);
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 7 == 0) ? airId : stoneId;
        }
        voxels[1] = waterId;
        voxels[2] = glassId;

        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult resRef =
            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test_world"
            );
        final GoldLeafOffHeapBlockSectionBacking.OffHeapCompactionResult resCoal =
            GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test_world"
            );
        assertNotNull(resRef);
        assertNotNull(resCoal);
        final GoldLeafOffHeapBlockSectionBacking ref = resRef.compactedBacking();
        final GoldLeafOffHeapBlockSectionBacking coal = resCoal.compactedBacking();
        assertNotNull(ref);
        assertNotNull(coal);
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();

        try {
            // 3 veins in vanilla order:
            // Vein 0 replaces stone -> glass
            // Vein 1 replaces stone -> glowstone AND replaces glass -> obsidian (overlapping Vein 0!)
            // Vein 2 replaces glowstone -> water (overlapping Vein 1!)
            final BlockState[] pal = ref.paletteRef();
            final int[][] veinPalRepl = new int[3][pal.length];
            for (int p = 0; p < pal.length; p++) {
                veinPalRepl[0][p] = pal[p] == stone ? glassId : -1;
                veinPalRepl[1][p] = pal[p] == stone ? glowId : (pal[p] == glass ? obsId : -1);
                veinPalRepl[2][p] = pal[p] == glowstone ? waterId : -1;
            }
            final java.util.function.IntBinaryOperator dirtyMapper = (veinIdx, dirtyId) -> switch (veinIdx) {
                case 0 -> dirtyId == stoneId ? glassId : -1;
                case 1 -> dirtyId == stoneId ? glowId : (dirtyId == glassId ? obsId : -1);
                case 2 -> dirtyId == glowId ? waterId : -1;
                default -> -1;
            };

            final int[] run0 = new int[30];
            final int[] run1 = new int[30];
            final int[] run2 = new int[20];
            for (int i = 0; i < 30; i++) {
                run0[i] = 10 + i * 3; // overlaps air and stone
                run1[i] = 25 + i * 3; // overlaps tail of run0!
            }
            for (int i = 0; i < 20; i++) {
                run2[i] = 40 + i * 3; // overlaps run1!
            }

            // Reference: sequential applyMappedOreBatch in vein order
            final int refMut = ref.applyMappedOreBatch(run0, run0.length, veinPalRepl[0], id -> dirtyMapper.applyAsInt(0, id))
                + ref.applyMappedOreBatch(run1, run1.length, veinPalRepl[1], id -> dirtyMapper.applyAsInt(1, id))
                + ref.applyMappedOreBatch(run2, run2.length, veinPalRepl[2], id -> dirtyMapper.applyAsInt(2, id));

            // Coalesced: single call with all 3 runs
            final int[] flat = new int[run0.length + run1.length + run2.length];
            System.arraycopy(run0, 0, flat, 0, run0.length);
            System.arraycopy(run1, 0, flat, run0.length, run1.length);
            System.arraycopy(run2, 0, flat, run0.length + run1.length, run2.length);
            final int[] offs = { 0, run0.length, run0.length + run1.length };
            final int[] lens = { run0.length, run1.length, run2.length };
            final int[] veins = { 0, 1, 2 };

            final int coalMut = coal.applyCoalescedOreRuns(
                flat, offs, lens, veins, 3, flat.length, veinPalRepl, dirtyMapper
            );
            assertEquals(refMut, coalMut, "Coalesced mutation count must match sequential exactly");
            assertEquals(ref.dirtyCount(), coal.dirtyCount(), "Dirty counts must match exactly");
            for (int pos = 0; pos < 4096; pos++) {
                assertEquals(ref.getByIndex(pos), coal.getByIndex(pos), "Bit-exact voxel mismatch at pos12=" + pos);
            }
        } finally {
            ref.releaseSnapshotLease();
            coal.releaseSnapshotLease();
            arena.trimPooledSlabs(0);
        }
        QsbrReclaimer.drainQuiescentForTests();
        GoldLeafOffHeapBlockSectionBacking.drainDirtyOverlayPoolForShutdown();
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "zero off-heap bytes leaked");
    }
}
