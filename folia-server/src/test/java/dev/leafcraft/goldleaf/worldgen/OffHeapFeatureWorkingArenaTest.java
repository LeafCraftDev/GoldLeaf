package dev.leafcraft.goldleaf.worldgen;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.compute.SectionVoxelTileArena;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.github.dailystruggle.anvil.LcaBlockSection;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 TDD suite for {@link OffHeapFeatureWorkingArena}: verifies lazy unpacking into fixed
 * {@code O(workers)} pooled off-heap {@code int32[4096]} buffers, >256-state parity, single
 * immutable {@code BLOCK_MODE_DELTA_ROARING} commit, stale-reader delegation across unmount,
 * and deterministic {@code S-002} shutdown reclamation.
 *
 * @governedBy goldleaf-ADR-030, goldleaf-ADR-045, goldleaf-ADR-053
 * @trace S-001, S-002, S-004, S-005
 */
class OffHeapFeatureWorkingArenaTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static PalettedContainer<Holder<Biome>> dummyBiomes() {
        final Holder<Biome> dummy = Holder.direct(null);
        return new PalettedContainer<>(
            dummy,
            Strategy.createForBiomes(new net.minecraft.core.IdMap<>() {
                @Override
                public int getId(final Holder<Biome> value) {
                    return 0;
                }

                @Override
                public Holder<Biome> byId(final int id) {
                    return dummy;
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<Holder<Biome>> iterator() {
                    return java.util.List.of(dummy).iterator();
                }
            }),
            null
        );
    }

    private static GoldLeafOffHeapBlockSectionBacking createDeltaRoaringStoneAir(
        final GoldLeafActivePinnedArena arena
    ) {
        final int[] vox = new int[4096];
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        for (int i = 0; i < 4096; i++) {
            vox[i] = i < 2048 ? stoneId : airId;
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(vox);
        assertNotNull(encoded);
        final byte[] wire = encoded.toWireSectionFrameBytes();
        final int payLen = encoded.payloadByteLength();
        final int payOff = wire.length - payLen;
        final ByteBuffer direct = ByteBuffer.allocateDirect(payLen).order(ByteOrder.LITTLE_ENDIAN);
        direct.put(0, wire, payOff, payLen);
        final int[] ids = encoded.paletteRuntimeIds();
        final BlockState[] pal = new BlockState[ids.length];
        for (int i = 0; i < ids.length; i++) {
            pal[i] = Block.stateById(ids[i]);
        }
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                direct, 0, payLen, encoded.curveId(), encoded.blockMode(), encoded.octreeMask64(),
                pal, ids, "minecraft:overworld", arena
            );
        assertNotNull(backing);
        return backing;
    }

    @Test
    void lazyMountUnpacksSupportsOver256StatesAndCommitsImmutableDeltaRoaring() {
        final GoldLeafActivePinnedArena slabArena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final OffHeapFeatureWorkingArena workingArena = new OffHeapFeatureWorkingArena(slabArena);
        try {
            final GoldLeafOffHeapBlockSectionBacking initialBacking = createDeltaRoaringStoneAir(slabArena);
            final LevelChunkSection dirtySection = LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 0, dummyBiomes(), initialBacking, null,
                (short) 2048, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );
            dirtySection.paper$setUnpublishedProto(true);

            final LevelChunkSection collapseSection = LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 1, dummyBiomes(), null, Blocks.AIR.defaultBlockState(),
                (short) 0, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, null, 1
            );
            collapseSection.paper$setUnpublishedProto(true);

            final int[] expectedIds = new int[4096];
            initialBacking.unpackRuntimeVoxelsInto(expectedIds);

            final OffHeapFeatureWorkingArena.Scope scope = workingArena.beginScope("minecraft:overworld", true);
            final ColdSectionBackingSpi<BlockState> mountedDirty;
            try {
                mountedDirty = workingArena.tryMountForCurrentScope(dirtySection, initialBacking, null);
                assertNotNull(mountedDirty);
                dirtySection.paper$swapDirectBackingWithoutDetachingPrev(mountedDirty);

                // Write 280 distinct BlockStates (>256, proving zero 4-bit/8-bit palette overflow)
                int written = 0;
                for (int stateId = 1; stateId < 2000 && written < 280; stateId++) {
                    final BlockState st = Block.stateById(stateId);
                    if (st == null || st == Blocks.AIR.defaultBlockState()) {
                        continue;
                    }
                    final int pos12 = written * 13;
                    final BlockState prev = mountedDirty.getAndSet(pos12 & 15, pos12 >>> 8, (pos12 >>> 4) & 15, st);
                    assertEquals(Block.stateById(expectedIds[pos12]), prev);
                    expectedIds[pos12] = Block.getId(st);
                    written++;
                }
                assertEquals(280, written);
                assertEquals(0, mountedDirty.dirtyCount(), "Working buffer must not allocate OffHeapDirtyOverlay");

                // Uniform section mutated and then reverted to AIR must collapse back to uniform AIR on commit
                final ColdSectionBackingSpi<BlockState> mountedCollapse =
                    workingArena.tryMountForCurrentScope(collapseSection, null, Blocks.AIR.defaultBlockState());
                assertNotNull(mountedCollapse);
                collapseSection.paper$swapDirectBackingWithoutDetachingPrev(mountedCollapse);
                mountedCollapse.setByIndex(42, Blocks.STONE.defaultBlockState());
                assertEquals(Blocks.STONE.defaultBlockState(), mountedCollapse.getByIndex(42));
                mountedCollapse.setByIndex(42, Blocks.AIR.defaultBlockState());
            } finally {
                workingArena.endScope(scope);
            }

            // After endScope, dirtySection must hold a strictly immutable FlatBitPack ActiveSlab backing
            // for O(1) neighbor FEATURES / LIGHT reads, while toMaterializedLcaSection compresses cleanly on save
            final ColdSectionBackingSpi<BlockState> committed = dirtySection.paper$getColdBackingDirect();
            assertNotNull(committed);
            assertTrue(committed instanceof GoldLeafOffHeapBlockSectionBacking);
            final GoldLeafOffHeapBlockSectionBacking committedOffHeap = (GoldLeafOffHeapBlockSectionBacking) committed;
            assertTrue(committedOffHeap.isFlatBitPack(), "Committed section must be O(1) immutable FlatBitPack");
            assertFalse(committedOffHeap.isExclusiveFlatMutable(), "Committed ActiveSlab backing must stay strictly immutable");
            assertEquals(0, committedOffHeap.dirtyCount());

            final int[] actualIds = new int[4096];
            committedOffHeap.unpackRuntimeVoxelsInto(actualIds);
            assertArrayEquals(expectedIds, actualIds, "Committed FlatBitPack voxels must match all 280+ written states bit-exact");

            final LcaBlockSection saveEncoded = committedOffHeap.toMaterializedLcaSection(new LcaBlockSection.EncodeScratch());
            assertNotNull(saveEncoded, "toMaterializedLcaSection must encode clean FlatBitPack for compact .lca disk save");
            for (int v = 0; v < 4096; v++) {
                assertEquals(expectedIds[v], saveEncoded.queryVoxelRuntimeId(v), "Saved LcaBlockSection mismatch at voxel " + v);
            }

            // Stale reference to mountedDirty must delegate safely to committed backing after unmount (S-002)
            assertEquals(Block.stateById(expectedIds[13]), mountedDirty.getByIndex(13));

            // Reverted uniform section must have collapsed back to uniform AIR with null cold backing
            assertNull(collapseSection.paper$getColdBackingDirect());
            assertEquals(Blocks.AIR.defaultBlockState(), collapseSection.paper$getBlockStateByIndex(42));

            committedOffHeap.onDetachedFromContainer();
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            workingArena.drainForShutdown();
            slabArena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
    }

    @Test
    void cleanMountRestoresOriginalWithoutEncodingAndShutdownDrainsAllMemory() {
        final GoldLeafActivePinnedArena slabArena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final OffHeapFeatureWorkingArena workingArena = new OffHeapFeatureWorkingArena(slabArena);
        final GoldLeafOffHeapBlockSectionBacking initialBacking = createDeltaRoaringStoneAir(slabArena);
        final long baselineAfterSlab = NativeOffHeapAllocator.liveAllocatedBytes();
        try {
            final LevelChunkSection cleanSection = LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 0, dummyBiomes(), initialBacking, null,
                (short) 2048, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );
            cleanSection.paper$setUnpublishedProto(true);

            final ColdSectionBackingSpi<BlockState> staleWorking;
            final OffHeapFeatureWorkingArena.Scope scope = workingArena.beginScope("minecraft:overworld", true);
            try {
                staleWorking = workingArena.tryMountForCurrentScope(cleanSection, initialBacking, null);
                assertNotNull(staleWorking);
                assertTrue(
                    NativeOffHeapAllocator.liveAllocatedBytes() >= baselineAfterSlab + 16_384L,
                    "Mounting a section must allocate a 16 KiB native off-heap working slot"
                );
                cleanSection.paper$swapDirectBackingWithoutDetachingPrev(staleWorking);
                assertEquals(Blocks.STONE.defaultBlockState(), staleWorking.getByIndex(0));
                assertEquals(Blocks.AIR.defaultBlockState(), staleWorking.getByIndex(4095));
            } finally {
                workingArena.endScope(scope);
            }

            // Read-only mount must restore exact original backing instance with zero re-encode
            assertSame(initialBacking, cleanSection.paper$getColdBackingDirect());
            assertEquals(Blocks.STONE.defaultBlockState(), staleWorking.getByIndex(0));

            initialBacking.onDetachedFromContainer();
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            workingArena.drainForShutdown();
            slabArena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
        assertEquals(baselineAfterSlab, NativeOffHeapAllocator.liveAllocatedBytes(), "drainForShutdown must release 100% of working off-heap slots (S-002)");
    }

    @Test
    void sparseOverlayRetentionOctreeBoxMaskCleanOctantBypassAndClassifyLutParity() {
        // 1. Verify octantBoxMask64 matches exact YZX_TO_OCTANT6 union across sub-boxes
        final int[][] boxes = new int[][] {
            {0, 0, 0, 0, 0, 0},
            {0, 3, 0, 3, 0, 3},
            {3, 5, 3, 5, 3, 5},
            {4, 11, 8, 15, 0, 7},
            {0, 15, 0, 15, 0, 15}
        };
        for (final int[] b : boxes) {
            long expected = 0L;
            for (int y = b[2]; y <= b[3]; y++) {
                for (int z = b[4]; z <= b[5]; z++) {
                    for (int x = b[0]; x <= b[1]; x++) {
                        expected |= 1L << GoldLeafOffHeapBlockSectionBacking.octant6ForYzx((y << 8) | (z << 4) | x);
                    }
                }
            }
            assertEquals(
                expected,
                GoldLeafOffHeapBlockSectionBacking.octantBoxMask64(b[0], b[1], b[2], b[3], b[4], b[5]),
                "octantBoxMask64 mismatch for box " + java.util.Arrays.toString(b)
            );
        }
        assertEquals(-1L, GoldLeafOffHeapBlockSectionBacking.octantBoxMask64(0, 15, 0, 15, 0, 15));

        // 2. Verify SectionVoxelTileArena.classifyBlockState LUT matches uncached reference bit-exact
        SectionVoxelTileArena.clearBlockStateClassCache();
        for (int stateId = 0; stateId < 600; stateId++) {
            final BlockState st = Block.stateById(stateId);
            if (st == null) {
                continue;
            }
            final byte expected = SectionVoxelTileArena.classifyBlockStateUncached(st);
            assertEquals(expected, SectionVoxelTileArena.classifyBlockState(st), "Cold LUT mismatch for stateId=" + stateId);
            assertEquals(expected, SectionVoxelTileArena.classifyBlockState(st), "Warm LUT mismatch for stateId=" + stateId);
        }

        // 3. Verify sparse (<64) FEATURES writes stay overlaid on Delta-Roaring, while >=64 mounts working buffer
        final GoldLeafActivePinnedArena slabArena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final OffHeapFeatureWorkingArena workingArena = new OffHeapFeatureWorkingArena(slabArena);
        try {
            final GoldLeafOffHeapBlockSectionBacking base = createDeltaRoaringStoneAir(slabArena);
            final LevelChunkSection sec = LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 0, dummyBiomes(), base, null,
                (short) 2048, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );
            sec.paper$setUnpublishedProto(true);

            final OffHeapFeatureWorkingArena.Scope sparseScope = workingArena.beginScope("minecraft:overworld", false);
            try {
                assertNull(
                    workingArena.tryMountForCurrentScope(sec, base, null),
                    "Sparse Delta-Roaring section (<64 dirty) must stay overlaid without unpacking 4096 voxels"
                );
                // Write 10 sparse ore blocks strictly in octant (0,0,0) -> dirtyOctantMask64 must set only that bit
                for (int i = 0; i < 10; i++) {
                    final int pos12 = ((i >>> 2) << 4) | (i & 3);
                    base.setByIndex(pos12, Blocks.IRON_ORE.defaultBlockState());
                }
                assertEquals(10, base.dirtyCount());
                final long expectedDirtyOct = 1L << GoldLeafOffHeapBlockSectionBacking.octant6ForYzx(0);
                assertEquals(expectedDirtyOct, base.dirtyOctantMask64(), "Only octant (0,0,0) should be dirty");
                // Clean octant read must bypass QSBR and return exact base state
                assertEquals(Blocks.STONE.defaultBlockState(), base.getByIndex(4));
                assertEquals(Blocks.AIR.defaultBlockState(), base.getByIndex(4095));
                assertEquals(Blocks.IRON_ORE.defaultBlockState(), base.getByIndex(0));

                // ColdSectionBackingSpi uniformStateInBox: AIR (id 0) wins 2048/2048 tie as majority (palette[0]),
                // so clean upper-half AIR box [0..15, 8..15, 0..15] returns AIR, while dirty/minority boxes return null
                final ColdSectionBackingSpi<BlockState> spiView = base;
                assertEquals(Blocks.AIR.defaultBlockState(), spiView.uniformStateInBox(0, 15, 8, 15, 0, 15));
                assertNull(spiView.uniformStateInBox(0, 3, 0, 3, 0, 3));
                assertNull(spiView.uniformStateInBox(0, 15, 4, 15, 0, 15));

                // Push past SPARSE_MOUNT_THRESHOLD (64) and test bloom across linear -> hash -> rehash with 0 false negatives
                final java.util.HashMap<Integer, BlockState> expectedDirty = new java.util.HashMap<>();
                for (int i = 0; i < 10; i++) {
                    expectedDirty.put(((i >>> 2) << 4) | (i & 3), Blocks.IRON_ORE.defaultBlockState());
                }
                for (int i = 10; i < OffHeapFeatureWorkingArena.SPARSE_MOUNT_THRESHOLD; i++) {
                    final int pos12 = (i * 59) & 0xFFF;
                    final BlockState st = (i & 1) == 0 ? Blocks.COAL_ORE.defaultBlockState() : Blocks.GOLD_ORE.defaultBlockState();
                    base.setByIndex(pos12, st);
                    expectedDirty.put(pos12, st);
                }
                for (final var e : expectedDirty.entrySet()) {
                    assertEquals(e.getValue(), base.getByIndex(e.getKey()), "Blocked Bloom filter must have 0 false negatives at pos12=" + e.getKey());
                }
                assertTrue(base.dirtyCount() >= OffHeapFeatureWorkingArena.SPARSE_MOUNT_THRESHOLD - 2);
                final OffHeapFeatureWorkingArena.WorkingSectionBacking mounted =
                    workingArena.tryMountForCurrentScope(sec, base, null);
                assertNotNull(mounted, "Dense section (>=64 dirty) must mount off-heap working buffer");
                sec.paper$swapDirectBackingWithoutDetachingPrev(mounted);
                mounted.setByIndex(2047, Blocks.DIAMOND_ORE.defaultBlockState());
            } finally {
                workingArena.endScope(sparseScope);
            }

            final ColdSectionBackingSpi<BlockState> committed = sec.paper$getColdBackingDirect();
            assertNotNull(committed);
            assertTrue(committed instanceof GoldLeafOffHeapBlockSectionBacking);
            final GoldLeafOffHeapBlockSectionBacking committedOffHeap = (GoldLeafOffHeapBlockSectionBacking) committed;
            assertTrue(committedOffHeap.isFlatBitPack());
            assertEquals(0, committedOffHeap.dirtyCount());
            assertEquals(Blocks.IRON_ORE.defaultBlockState(), committedOffHeap.getByIndex(0));
            assertEquals(Blocks.COAL_ORE.defaultBlockState(), committedOffHeap.getByIndex((10 * 59) & 0xFFF));
            assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), committedOffHeap.getByIndex(2047));
            // Verify FlatBitPack octreeMask64 fast-path matches unpackRuntimeVoxelsInto across all 4,096 voxels
            final int[] unpacked = new int[4096];
            committedOffHeap.unpackRuntimeVoxelsInto(unpacked);
            for (int v = 0; v < 4096; v++) {
                assertEquals(Block.stateById(unpacked[v]), committedOffHeap.getByIndex(v), "FlatBitPack octree bypass mismatch at pos12=" + v);
            }
            committedOffHeap.onDetachedFromContainer();
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            workingArena.drainForShutdown();
            slabArena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
    }

    @Test
    void workingSectionBackingFullApiNestedScopesAndUnmountedDelegation() {
        final GoldLeafActivePinnedArena slabArena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final OffHeapFeatureWorkingArena workingArena = new OffHeapFeatureWorkingArena(slabArena);
        try {
            assertFalse(workingArena.isScopeActive());
            final LevelChunkSection secA = LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 0, dummyBiomes(), null, Blocks.STONE.defaultBlockState(),
                (short) 4096, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, null, 1
            );
            secA.paper$setUnpublishedProto(true);
            final LevelChunkSection secB = LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 1, dummyBiomes(), null, Blocks.AIR.defaultBlockState(),
                (short) 0, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, null, 1
            );
            secB.paper$setUnpublishedProto(true);

            final OffHeapFeatureWorkingArena.Scope outer = workingArena.beginScope("minecraft:overworld", true);
            assertTrue(workingArena.isScopeActive());
            final OffHeapFeatureWorkingArena.WorkingSectionBacking backingA;
            final OffHeapFeatureWorkingArena.WorkingSectionBacking backingB;
            try {
                backingA = workingArena.tryMountSectionIfInScope(secA, true);
                assertNotNull(backingA);
                assertSame(backingA, workingArena.tryMountSectionIfInScope(secA, true));
                assertNotNull(backingA.voxelsSegment());
                assertTrue(backingA.isFeatureWorkingBacking());
                assertFalse(backingA.isCleanUniform());
                assertEquals(Blocks.STONE.defaultBlockState(), backingA.uniformFallback());
                assertTrue(backingA.hasNoAir());
                assertFalse(backingA.isDirty());

                // Nested scope mounts secB cleanly and restores outer scope on endScope.
                final OffHeapFeatureWorkingArena.Scope inner = workingArena.beginScope("minecraft:overworld", true);
                try {
                    backingB = workingArena.tryMountSectionIfInScope(secB, true);
                    assertNotNull(backingB);
                    assertFalse(backingB.hasNoAir());
                    backingB.set(1, 2, 3, Blocks.AIR.defaultBlockState());
                } finally {
                    workingArena.endScope(inner);
                }
                assertTrue(workingArena.isScopeActive(), "Outer scope must remain active after inner scope ends");
                // backingB was unmounted with uniform AIR fallback; verify unmounted delegation paths.
                assertFalse(backingB.isFeatureWorkingBacking());
                assertEquals(Blocks.AIR.defaultBlockState(), backingB.getByIndex(0));
                assertEquals(Blocks.AIR.defaultBlockState(), backingB.getAndSet(0, 0, 0, Blocks.STONE.defaultBlockState()));
                assertTrue(backingB.maybeHas(BlockState::isAir));
                final int[] uniformCounts = new int[1];
                backingB.count((st, cnt) -> uniformCounts[0] += cnt);
                assertEquals(4096, uniformCounts[0]);
                final java.util.List<BlockState> distinctUniform = new java.util.ArrayList<>();
                backingB.forEachDistinct(distinctUniform::add);
                assertEquals(1, distinctUniform.size());
                final PalettedContainer<BlockState> uniformDest = new PalettedContainer<>(
                    Blocks.STONE.defaultBlockState(),
                    Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                    null
                );
                backingB.copyInto(uniformDest);
                assertEquals(Blocks.AIR.defaultBlockState(), uniformDest.get(0));
                backingB.forEachMatchingCoordinate(st -> true, pos -> {});
                backingB.setByIndex(0, Blocks.STONE.defaultBlockState());

                // Exercise mounted operations on backingA.
                backingA.set(2, 1, 3, Blocks.GOLD_ORE.defaultBlockState());
                assertTrue(backingA.isDirty());
                assertEquals(Blocks.GOLD_ORE.defaultBlockState(), backingA.get(2, 1, 3));
                assertEquals(
                    Blocks.GOLD_ORE.defaultBlockState(),
                    backingA.getAndSet(2, 1, 3, Blocks.GOLD_ORE.defaultBlockState())
                );
                backingA.set(0, 0, 0, Blocks.AIR.defaultBlockState());
                assertFalse(backingA.hasNoAir());
                assertTrue(backingA.maybeHas(st -> st == Blocks.GOLD_ORE.defaultBlockState()));
                assertFalse(backingA.maybeHas(st -> st == Blocks.DIAMOND_BLOCK.defaultBlockState()));

                final int[] totalCount = new int[1];
                backingA.count((st, cnt) -> totalCount[0] += cnt);
                assertEquals(4096, totalCount[0]);

                final java.util.Set<BlockState> distinct = new java.util.HashSet<>();
                backingA.forEachDistinct(distinct::add);
                assertTrue(distinct.contains(Blocks.GOLD_ORE.defaultBlockState()));
                assertTrue(distinct.contains(Blocks.STONE.defaultBlockState()));
                assertTrue(distinct.contains(Blocks.AIR.defaultBlockState()));

                final int[] matched = new int[1];
                backingA.forEachMatchingCoordinate(st -> st == Blocks.GOLD_ORE.defaultBlockState(), pos -> matched[0]++);
                assertEquals(1, matched[0]);

                final PalettedContainer<BlockState> dest = new PalettedContainer<>(
                    Blocks.AIR.defaultBlockState(),
                    Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                    null
                );
                backingA.copyInto(dest);
                assertEquals(Blocks.GOLD_ORE.defaultBlockState(), dest.get(2, 1, 3));
                assertTrue(backingA.getSerializedSize(Block.BLOCK_STATE_REGISTRY) > 0);
                backingA.markDirty();
            } finally {
                workingArena.endScope(outer);
            }
            assertFalse(workingArena.isScopeActive());

            // Post-unmount delegation to committed replacement backing.
            assertFalse(backingA.isFeatureWorkingBacking());
            assertTrue(backingA.maybeHas(st -> st == Blocks.GOLD_ORE.defaultBlockState()));
            final int[] postCount = new int[1];
            backingA.count((st, cnt) -> postCount[0] += cnt);
            assertEquals(4096, postCount[0]);
            final java.util.Set<BlockState> postDistinct = new java.util.HashSet<>();
            backingA.forEachDistinct(postDistinct::add);
            assertTrue(postDistinct.contains(Blocks.GOLD_ORE.defaultBlockState()));
            final int[] postMatch = new int[1];
            backingA.forEachMatchingCoordinate(st -> st == Blocks.GOLD_ORE.defaultBlockState(), pos -> postMatch[0]++);
            assertEquals(1, postMatch[0]);
            final PalettedContainer<BlockState> postDest = new PalettedContainer<>(
                Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                null
            );
            backingA.copyInto(postDest);
            assertEquals(Blocks.GOLD_ORE.defaultBlockState(), postDest.get(2, 1, 3));

            final ColdSectionBackingSpi<BlockState> committed = secA.paper$getColdBackingDirect();
            if (committed != null) {
                committed.onDetachedFromContainer();
            }
            QsbrReclaimer.drainQuiescentForTests();
        } finally {
            workingArena.drainForShutdown();
            slabArena.trimPooledSlabs(Long.MAX_VALUE);
            QsbrReclaimer.drainQuiescentForTests();
        }
    }
}
