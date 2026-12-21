package dev.leafcraft.goldleaf.worldgen;

import ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.github.dailystruggle.anvil.LcaBlockSection;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Interval;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 differential parity tests for bulk cold-section light packing, batched off-heap ore
 * writes, JNI session-free direct buffers, analytical GeodeFeature shell culling, zero-alloc
 * SculkSpreader Fisher-Yates shuffling, and tenured-heap soft-ratio measurement.
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-017, goldleaf-ADR-030, goldleaf-ADR-033, anvil-api-ADR-007
 * @trace S-001, S-002, S-004, S-005
 */
class SubMsFeaturesAndLightParityTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static GoldLeafOffHeapBlockSectionBacking encodeDeltaRoaringBacking(
        final int[] runtimeVoxels4096
    ) {
        final LcaBlockSection section = LcaBlockSection.encodeFromRuntimeVoxels(runtimeVoxels4096);
        assertNotNull(section, "Expected LcaBlockSection encode to succeed");
        final int payLen = section.payloadByteLength();
        final byte[] wireFrame = section.toWireSectionFrameBytes();
        final int payOff = wireFrame.length - payLen;
        final int[] palIds = section.paletteRuntimeIds();
        final BlockState[] palStates = new BlockState[palIds.length];
        for (int i = 0; i < palIds.length; i++) {
            palStates[i] = Block.stateById(palIds[i]);
        }
        final ByteBuffer direct = ByteBuffer.allocateDirect(Math.max(1, payLen) + 16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        direct.put(0, wireFrame, payOff, payLen);
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                null,
                direct,
                0,
                payLen,
                section.curveId(),
                section.blockMode(),
                section.octreeMask64(),
                palStates,
                palIds,
                "minecraft:overworld"
            );
        assertNotNull(backing, "Expected off-heap DELTA_ROARING activation to succeed");
        return backing;
    }

    @Test
    void packLightVoxelsMatchesScalarGetByIndexAcrossMixedDirtyAndConditionalSections() {
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        final int glowId = Block.getId(Blocks.GLOWSTONE.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            final int y = (i >>> 8) & 15;
            final int z = (i >>> 4) & 15;
            final int x = i & 15;
            if (y < 6) {
                voxels[i] = stoneId;
            } else if (y == 6 && ((x + z) & 3) == 0) {
                voxels[i] = waterId;
            } else if (y == 7 && x == 5 && z == 9) {
                voxels[i] = glowId;
            } else {
                voxels[i] = airId;
            }
        }

        final GoldLeafOffHeapBlockSectionBacking backing = encodeDeltaRoaringBacking(voxels);
        try {
            // Apply dirty overrides (opaque, transparent, emitting) so both clean + DirtyOverlay paths execute.
            backing.setByIndex(0, Blocks.AIR.defaultBlockState());
            backing.setByIndex((7 << 8) | (2 << 4) | 3, Blocks.STONE.defaultBlockState());
            backing.setByIndex((12 << 8) | (11 << 4) | 10, Blocks.SEA_LANTERN.defaultBlockState());

            final byte[] expected = new byte[8192];
            final byte[] actual = new byte[8192];
            boolean expectedEmit = false;
            for (int i = 0; i < 4096; i++) {
                final BlockState st = backing.getByIndex(i);
                final int op = st.getLightDampening() & 0x0F;
                final int em = st.getLightEmission() & 0x0F;
                if (em > 0) {
                    expectedEmit = true;
                }
                expected[4096 + i] = (byte) ((em << 4) | op);
            }

            final int res = backing.packLightVoxels(actual, 4096);
            assertEquals(expectedEmit ? 1 : 0, res, "Emission flag mismatch");
            assertArrayEquals(expected, actual, "Bulk packLightVoxels must match scalar getByIndex byte-for-byte");

            // Conditionally full-opaque override (slab) must fail closed with -1 for Starlight fallback.
            final BlockState oakSlab = Blocks.OAK_SLAB.defaultBlockState();
            assertTrue(((StarlightAbstractBlockState) oakSlab).starlight$isConditionallyFullOpaque());
            backing.setByIndex(123, oakSlab);
            assertEquals(-1, backing.packLightVoxels(new byte[4096], 0), "Conditionally full-opaque dirty block must return -1");
        } finally {
            backing.releaseSnapshotLease();
        }
    }

    @Test
    void applyMappedOreBatchMatchesScalarSetByIndexOnSparseAndMixedSections() {
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int ironId = Block.getId(Blocks.IRON_ORE.defaultBlockState());
        final int coalId = Block.getId(Blocks.COAL_ORE.defaultBlockState());

        // 1. Sparse clean stone section with count > LINEAR_CAP (24 writes across section)
        final int[] sparseVoxels = new int[4096];
        Arrays.fill(sparseVoxels, stoneId);
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        for (int i = 0; i < 64; i++) {
            sparseVoxels[i] = (i % 3 == 0) ? airId : ((i & 1) == 0 ? dirtId : stoneId);
        }
        final GoldLeafOffHeapBlockSectionBacking batchSparse = encodeDeltaRoaringBacking(sparseVoxels);
        final GoldLeafOffHeapBlockSectionBacking scalarSparse = encodeDeltaRoaringBacking(sparseVoxels);
        try {
            final BlockState[] pal = batchSparse.paletteRef();
            final int[] palRepl = new int[pal.length];
            for (int p = 0; p < pal.length; p++) {
                palRepl[p] = pal[p] == Blocks.STONE.defaultBlockState() ? ironId : -1;
            }
            final int[] positions = new int[24];
            for (int i = 0; i < positions.length; i++) {
                positions[i] = (i * 137) & 0xFFF;
                if (scalarSparse.getByIndex(positions[i]) == Blocks.STONE.defaultBlockState()) {
                    scalarSparse.setByIndex(positions[i], Blocks.IRON_ORE.defaultBlockState());
                }
            }
            batchSparse.applyMappedOreBatch(positions, positions.length, palRepl, id -> id == stoneId ? ironId : -1);
            for (int i = 0; i < 4096; i++) {
                assertEquals(scalarSparse.getByIndex(i), batchSparse.getByIndex(i), "Sparse batch mismatch at pos12=" + i);
            }
        } finally {
            batchSparse.releaseSnapshotLease();
            scalarSparse.releaseSnapshotLease();
        }

        // 2. Mixed DELTA_ROARING section with pre-existing dirty overlay
        final int[] mixedVoxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            final int y = (i >>> 8) & 15;
            mixedVoxels[i] = (y < 10) ? stoneId : ((y == 10 && (i & 3) == 0) ? dirtId : airId);
        }
        final GoldLeafOffHeapBlockSectionBacking batchMixed = encodeDeltaRoaringBacking(mixedVoxels);
        final GoldLeafOffHeapBlockSectionBacking scalarMixed = encodeDeltaRoaringBacking(mixedVoxels);
        try {
            batchMixed.setByIndex(0, Blocks.STONE.defaultBlockState());
            scalarMixed.setByIndex(0, Blocks.STONE.defaultBlockState());

            final BlockState[] pal = batchMixed.paletteRef();
            final int[] palRepl = new int[pal.length];
            for (int p = 0; p < pal.length; p++) {
                palRepl[p] = pal[p] == Blocks.STONE.defaultBlockState() ? coalId : -1;
            }
            final int[] mixedPos = {0, 1, 5, 6, 10, 11, 15, 16, 20, 21};
            for (final int pos : mixedPos) {
                if (scalarMixed.getByIndex(pos) == Blocks.STONE.defaultBlockState()) {
                    scalarMixed.setByIndex(pos, Blocks.COAL_ORE.defaultBlockState());
                }
            }
            batchMixed.applyMappedOreBatch(mixedPos, mixedPos.length, palRepl, id -> id == stoneId ? coalId : -1);
            for (int i = 0; i < 4096; i++) {
                assertEquals(scalarMixed.getByIndex(i), batchMixed.getByIndex(i), "Mixed batch mismatch at pos12=" + i);
            }
        } finally {
            batchMixed.releaseSnapshotLease();
            scalarMixed.releaseSnapshotLease();
        }
    }

    @Test
    void nativeOffHeapAllocatorDirectBufferRoundTripsCleanly() {
        try (NativeOffHeapAllocator.NativeBlock block = NativeOffHeapAllocator.allocateZeroed(4096L, 64L, true)) {
            final ByteBuffer full = block.asByteBuffer();
            assertTrue(full.isDirect());
            assertEquals(4096, full.capacity());
            full.putInt(128, 0xCAFEBABE);
            final ByteBuffer slice = block.asByteBufferSlice(256);
            assertTrue(slice.isDirect());
            assertEquals(256, slice.capacity());
            assertEquals(0xCAFEBABE, slice.getInt(128));
        }
    }

    @Test
    void geodeAnalyticalRangeCullMatchesVanillaFullCubeBitForBit() {
        final NormalNoise params = NormalNoise.createParity(-4, 1.0);
        final Noise noise = params.create(new WorldgenRandom(new LegacyRandomSource(42424242L)));
        final double noiseMultiplier = 0.05;
        final Interval range = noise.range();
        final double rawMaxAbs = Math.max(Math.abs((double) range.max()), Math.abs((double) range.min()));
        final double maxNoiseOffset = Math.min(rawMaxAbs, 1.50) * Math.abs(noiseMultiplier) + 1.0e-5;

        long totalFullNoiseCalls = 0;
        long totalCulledNoiseCalls = 0;

        for (int seed = 0; seed < 16; seed++) {
            final XoroshiroRandomSource rSetup = new XoroshiroRandomSource(1000L + seed, 2000L + seed);
            final int numPoints = 3 + rSetup.nextInt(2);
            final int[] px = new int[numPoints];
            final int[] py = new int[numPoints];
            final int[] pz = new int[numPoints];
            final int[] pOff = new int[numPoints];
            int pMinX = Integer.MAX_VALUE, pMaxX = Integer.MIN_VALUE;
            int pMinY = Integer.MAX_VALUE, pMaxY = Integer.MIN_VALUE;
            int pMinZ = Integer.MAX_VALUE, pMaxZ = Integer.MIN_VALUE;
            for (int i = 0; i < numPoints; i++) {
                px[i] = 4 + rSetup.nextInt(2);
                py[i] = 4 + rSetup.nextInt(2);
                pz[i] = 4 + rSetup.nextInt(2);
                pOff[i] = 1 + rSetup.nextInt(2);
                pMinX = Math.min(pMinX, px[i]);
                pMaxX = Math.max(pMaxX, px[i]);
                pMinY = Math.min(pMinY, py[i]);
                pMaxY = Math.max(pMaxY, py[i]);
                pMinZ = Math.min(pMinZ, pz[i]);
                pMaxZ = Math.max(pMaxZ, pz[i]);
            }
            final double crackAdj = (double) numPoints / 5.0;
            final double innerAir = 1.0 / Math.sqrt(1.7);
            final double innermost = 1.0 / Math.sqrt(2.2 + crackAdj);
            final double innerCrust = 1.0 / Math.sqrt(3.2 + crackAdj);
            final double outerCrust = 1.0 / Math.sqrt(4.2 + crackAdj);

            final List<Long> vanillaHits = new ArrayList<>();
            for (final BlockPos pt : BlockPos.betweenClosed(-16, -16, -16, 16, 16, 16)) {
                totalFullNoiseCalls++;
                final double noiseOffset = noise.get(pt.getX(), pt.getY(), pt.getZ()) * noiseMultiplier;
                double distSumShell = 0.0;
                for (int pi = 0; pi < numPoints; pi++) {
                    final int dx = pt.getX() - px[pi];
                    final int dy = pt.getY() - py[pi];
                    final int dz = pt.getZ() - pz[pi];
                    distSumShell += Mth.invSqrt((double) (dx * dx + dy * dy + dz * dz + pOff[pi])) + noiseOffset;
                }
                if (!(distSumShell < outerCrust)) {
                    final int layer = distSumShell >= innerAir ? 4 : (distSumShell >= innermost ? 3 : (distSumShell >= innerCrust ? 2 : 1));
                    vanillaHits.add((((long) pt.getX() & 0xFFL) << 24) | (((long) pt.getY() & 0xFFL) << 16) | (((long) pt.getZ() & 0xFFL) << 8) | layer);
                }
            }

            final double maxNoiseTotal = numPoints * maxNoiseOffset;
            final double preNoiseThreshold = outerCrust - maxNoiseTotal;
            int minX = -16, maxX = 16, minY = -16, maxY = 16, minZ = -16, maxZ = 16;
            if (preNoiseThreshold > 0.05) {
                final int reach = Mth.ceil((double) numPoints / preNoiseThreshold) + 2;
                minX = Math.max(minX, pMinX - reach);
                maxX = Math.min(maxX, pMaxX + reach);
                minY = Math.max(minY, pMinY - reach);
                maxY = Math.min(maxY, pMaxY + reach);
                minZ = Math.max(minZ, pMinZ - reach);
                maxZ = Math.min(maxZ, pMaxZ + reach);
            }
            final double[] invCache = new double[numPoints];
            final List<Long> culledHits = new ArrayList<>();
            for (int gz = minZ; gz <= maxZ; gz++) {
                for (int gy = minY; gy <= maxY; gy++) {
                    for (int gx = minX; gx <= maxX; gx++) {
                        double rawSum = 0.0;
                        for (int pi = 0; pi < numPoints; pi++) {
                            final int dx = gx - px[pi];
                            final int dy = gy - py[pi];
                            final int dz = gz - pz[pi];
                            final double inv = Mth.invSqrt((double) (dx * dx + dy * dy + dz * dz + pOff[pi]));
                            invCache[pi] = inv;
                            rawSum += inv;
                        }
                        if (rawSum + maxNoiseTotal < outerCrust) {
                            continue;
                        }
                        totalCulledNoiseCalls++;
                        final double noiseOffset = noise.get(gx, gy, gz) * noiseMultiplier;
                        double distSumShell = 0.0;
                        for (int pi = 0; pi < numPoints; pi++) {
                            distSumShell += invCache[pi] + noiseOffset;
                        }
                        if (!(distSumShell < outerCrust)) {
                            final int layer = distSumShell >= innerAir ? 4 : (distSumShell >= innermost ? 3 : (distSumShell >= innerCrust ? 2 : 1));
                            culledHits.add((((long) gx & 0xFFL) << 24) | (((long) gy & 0xFFL) << 16) | (((long) gz & 0xFFL) << 8) | layer);
                        }
                    }
                }
            }
            assertEquals(vanillaHits, culledHits, "Geode analytical cull diverged for seed=" + seed);
        }

        assertTrue(
            totalCulledNoiseCalls * 10 < totalFullNoiseCalls * 3,
            "Expected >70% reduction in NormalNoise evaluations, got " + totalCulledNoiseCalls + " / " + totalFullNoiseCalls
        );
    }

    @Test
    void sculkFisherYatesScratchMatchesUtilShuffledCopyBitForBit() {
        final ObjectArrayList<Vec3i> base = new ObjectArrayList<>(18);
        BlockPos.betweenClosedStream(new BlockPos(-1, -1, -1), new BlockPos(1, 1, 1))
            .filter(p -> (p.getX() == 0 || p.getY() == 0 || p.getZ() == 0) && !p.equals(BlockPos.ZERO))
            .map(BlockPos::immutable)
            .forEach(base::add);
        final Vec3i[] baseArr = base.toArray(new Vec3i[0]);
        final Vec3i[] scratch = new Vec3i[18];

        for (int seed = 0; seed < 100; seed++) {
            final XoroshiroRandomSource r1 = new XoroshiroRandomSource(seed * 31L + 7L, seed * 97L + 13L);
            final XoroshiroRandomSource r2 = new XoroshiroRandomSource(seed * 31L + 7L, seed * 97L + 13L);
            final List<Vec3i> expected = Util.shuffledCopy(base, r1);

            System.arraycopy(baseArr, 0, scratch, 0, 18);
            for (int i = 18; i > 1; i--) {
                final int swapTo = r2.nextInt(i);
                final Vec3i tmp = scratch[i - 1];
                scratch[i - 1] = scratch[swapTo];
                scratch[swapTo] = tmp;
            }
            assertEquals(expected, Arrays.asList(scratch), "Shuffle order mismatch at seed=" + seed);
            assertEquals(r1.nextLong(), r2.nextLong(), "PRNG state diverged at seed=" + seed);
        }
    }

    @Test
    void tenuredHeapOccupancyIsWithinUnitInterval() {
        final double occ = AdaptiveChunkGenBackpressure.currentTenuredHeapOccupancy();
        assertTrue(Double.isFinite(occ) && occ >= 0.0 && occ <= 1.0, "Unexpected tenured occupancy: " + occ);
    }

    @Test
    void flatBackingDirtyOctantMaskRoundTripsAcrossAll64Octants() {
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState diamond = Blocks.DIAMOND_ORE.defaultBlockState();
        final byte[] flatBytes = new byte[512]; // 1-bit per voxel: alternating stone/air
        for (int i = 0; i < flatBytes.length; i++) {
            flatBytes[i] = (byte) 0xAA;
        }
        final dev.leafcraft.goldleaf.storage.GoldLeafFlatBlockSectionBacking backing =
            new dev.leafcraft.goldleaf.storage.GoldLeafFlatBlockSectionBacking(
                flatBytes,
                1,
                new BlockState[]{stone, air},
                new int[]{Block.getId(stone), Block.getId(air)},
                0,
                Block::stateById,
                Block::getId,
                "test-overworld"
            );
        final boolean[] mutated = new boolean[4096];
        for (int oy = 0; oy < 4; oy++) {
            for (int oz = 0; oz < 4; oz++) {
                for (int ox = 0; ox < 4; ox++) {
                    if (((ox + oy + oz) & 1) == 0) {
                        final int pos12 = ((oy * 4 + 1) << 8) | ((oz * 4 + 2) << 4) | (ox * 4 + 3);
                        backing.setByIndex(pos12, diamond);
                        mutated[pos12] = true;
                    }
                }
            }
        }
        for (int i = 0; i < 4096; i++) {
            final BlockState expected = mutated[i] ? diamond : (((i & 1) == 1) ? air : stone);
            assertEquals(expected, backing.getByIndex(i), "Flat backing octant-mask mismatch at pos12=" + i);
        }
    }

    @Test
    void offHeapWordCacheMatchesMaterializeOrdinalsAcrossMultipleBackingsAndDirtyOverrides() {
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        final int gravelId = Block.getId(Blocks.GRAVEL.defaultBlockState());
        final int[] voxA = new int[4096];
        final int[] voxB = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxA[i] = (i % 7 == 0) ? airId : ((i % 13 == 0) ? dirtId : stoneId);
            voxB[i] = (i % 5 == 0) ? gravelId : ((i % 11 == 0) ? airId : stoneId);
        }
        final GoldLeafOffHeapBlockSectionBacking backA = encodeDeltaRoaringBacking(voxA);
        final GoldLeafOffHeapBlockSectionBacking backB = encodeDeltaRoaringBacking(voxB);
        try {
            // Mutate one voxel in backA after priming the word cache to verify DirtyOverlay still wins.
            assertEquals(Block.stateById(voxA[17]), backA.getByIndex(17));
            backA.setByIndex(17, Blocks.GOLD_ORE.defaultBlockState());
            voxA[17] = Block.getId(Blocks.GOLD_ORE.defaultBlockState());

            for (int i = 0; i < 4096; i++) {
                assertEquals(Block.stateById(voxA[i]), backA.getByIndex(i), "Word-cache mismatch backA at " + i);
                assertEquals(Block.stateById(voxB[i]), backB.getByIndex(i), "Word-cache mismatch backB at " + i);
            }
        } finally {
            backA.releaseSnapshotLease();
            backB.releaseSnapshotLease();
        }
    }

    @Test
    void geodeTightPerlinBoundNeverExceededAcross100kSamples() {
        final NormalNoise params = NormalNoise.createParity(-4, 1.0);
        final Noise noise = params.create(new WorldgenRandom(new LegacyRandomSource(42424242L)));
        double maxAbs = 0.0;
        for (int z = -25; z < 25; z++) {
            for (int y = -20; y < 20; y++) {
                for (int x = -25; x < 25; x++) {
                    final double v = Math.abs(noise.get(x * 3, y * 3, z * 3));
                    if (v > maxAbs) {
                        maxAbs = v;
                    }
                }
            }
        }
        assertTrue(maxAbs < 1.50, "NormalNoise.createParity(-4, 1.0) exceeded tight analytical bound 1.50: maxAbs=" + maxAbs);
    }

    @Test
    void directFreshReleaseLatchProtectsInFlightReloadAndRunsDeferredReleaseOnce() {
        final dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer.DirectFreshReleaseLatch latch =
            new dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer.DirectFreshReleaseLatch();
        final java.util.concurrent.atomic.AtomicInteger flushCount = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger deferredCount = new java.util.concurrent.atomic.AtomicInteger();

        // Defer unload cold-backing release while async I/O write is still in flight.
        assertTrue(latch.deferOrRunIfReleased(deferredCount::incrementAndGet));
        assertEquals(0, deferredCount.get(), "Unload release must stay deferred until async flush completes");

        // Flush completion runs both onFlushComplete and deferred release exactly once.
        latch.release(flushCount::incrementAndGet, -1);
        assertEquals(1, flushCount.get());
        assertEquals(1, deferredCount.get());

        // Second release() is a no-op (S-002 no double-release).
        latch.release(flushCount::incrementAndGet, -1);
        assertEquals(1, flushCount.get());
        assertEquals(1, deferredCount.get());

        // Reload after flush must return null so caller reads freshly committed .lca instead of released sections.
        assertEquals(null, latch.tryCloneSourceData(null));

        // Late deferOrRunIfReleased after flush already completed executes immediately (zero slab leak).
        final java.util.concurrent.atomic.AtomicInteger lateCount = new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(false, latch.deferOrRunIfReleased(lateCount::incrementAndGet));
        assertEquals(1, lateCount.get());
    }

    @Test
    void nativeCpuLightScopedMatchesComputeChunkLightAndAvoidsStaleScratchAcrossChunks() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge.isAvailable(),
            "Native CPU light bridge required"
        );
        final net.minecraft.world.level.chunk.LevelChunkSection[] secsA =
            new net.minecraft.world.level.chunk.LevelChunkSection[4];
        final net.minecraft.world.level.chunk.LevelChunkSection[] secsB =
            new net.minecraft.world.level.chunk.LevelChunkSection[4];
        final net.minecraft.world.level.chunk.LevelChunkSection[] secsConditional =
            new net.minecraft.world.level.chunk.LevelChunkSection[4];
        final var blockStrategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        @SuppressWarnings("unchecked")
        final net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> dummyBiomes =
            org.mockito.Mockito.mock(net.minecraft.world.level.chunk.PalettedContainer.class);
        for (int s = 0; s < 4; s++) {
            final var cA = new net.minecraft.world.level.chunk.PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null);
            final var cB = new net.minecraft.world.level.chunk.PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null);
            final var cC = new net.minecraft.world.level.chunk.PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null);
            if (s == 0) {
                // Solid stone floor so sky light never leaks out the bottom
                for (int i = 0; i < 4096; i++) {
                    cA.set(i, Blocks.STONE.defaultBlockState());
                    cB.set(i, Blocks.STONE.defaultBlockState());
                    cC.set(i, Blocks.STONE.defaultBlockState());
                }
            } else if (s == 1) {
                // Chunk A: stone ceiling + glowstone block emitter; Chunk B: open air (zeroes stale bytes!)
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        cA.set(x, 8, z, Blocks.STONE.defaultBlockState());
                    }
                }
                cA.set(7, 4, 7, Blocks.GLOWSTONE.defaultBlockState());
                cC.set(3, 3, 3, Blocks.OAK_STAIRS.defaultBlockState());
            } else if (s == 2) {
                cB.set(4, 2, 4, Blocks.GLASS.defaultBlockState());
            }
            secsA[s] = new net.minecraft.world.level.chunk.LevelChunkSection(cA, dummyBiomes);
            secsA[s].recalcBlockCounts();
            secsB[s] = new net.minecraft.world.level.chunk.LevelChunkSection(cB, dummyBiomes);
            secsB[s].recalcBlockCounts();
            secsConditional[s] = new net.minecraft.world.level.chunk.LevelChunkSection(cC, dummyBiomes);
            secsConditional[s].recalcBlockCounts();
        }
        final net.minecraft.world.level.chunk.ChunkAccess chunkA = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
        final net.minecraft.world.level.chunk.ChunkAccess chunkB = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
        final net.minecraft.world.level.chunk.ChunkAccess chunkCond = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
        org.mockito.Mockito.when(chunkA.getSections()).thenReturn(secsA);
        org.mockito.Mockito.when(chunkB.getSections()).thenReturn(secsB);
        org.mockito.Mockito.when(chunkCond.getSections()).thenReturn(secsConditional);
        final Boolean[] empty = new Boolean[] {Boolean.FALSE, Boolean.FALSE, Boolean.FALSE, Boolean.TRUE};

        final var refA = NativeCpuLightEngine.computeChunkLight(chunkA, empty, true);
        final var refB = NativeCpuLightEngine.computeChunkLight(chunkB, empty, true);
        assertNotNull(refA);
        assertNotNull(refB);
        assertTrue(refA.hasBlockEmission());
        assertEquals(false, refB.hasBlockEmission());

        // Alternate A -> B -> A using scoped pooled scratch and verify bit-exact parity on every slice
        for (int iter = 0; iter < 4; iter++) {
            final var chunk = (iter & 1) == 0 ? chunkA : chunkB;
            final var expected = (iter & 1) == 0 ? refA : refB;
            final boolean[] invoked = {false};
            final boolean ok = NativeCpuLightEngine.computeChunkLightScoped(chunk, empty, true, actual -> {
                invoked[0] = true;
                assertEquals(expected.activeSections(), actual.activeSections());
                assertEquals(expected.hasBlockEmission(), actual.hasBlockEmission());
                final int secs = expected.activeSections();
                assertArrayEquals(
                    Arrays.copyOfRange(expected.secFlags(), 0, secs),
                    Arrays.copyOfRange(actual.secFlags(), 0, secs)
                );
                assertArrayEquals(
                    Arrays.copyOfRange(expected.skyNibbles(), 0, secs * 2048),
                    Arrays.copyOfRange(actual.skyNibbles(), 0, secs * 2048)
                );
                if (expected.hasBlockEmission()) {
                    assertNotNull(actual.blkNibbles());
                    assertArrayEquals(
                        Arrays.copyOfRange(expected.blkNibbles(), 0, secs * 2048),
                        Arrays.copyOfRange(actual.blkNibbles(), 0, secs * 2048)
                    );
                } else {
                    assertEquals(null, actual.blkNibbles());
                }
            });
            assertTrue(ok, "Scoped light computation must succeed");
            assertTrue(invoked[0], "Scoped consumer must be invoked synchronously");
        }

        // Conditionally opaque block (stairs) must return false without invoking consumer
        final boolean[] condInvoked = {false};
        assertEquals(false, NativeCpuLightEngine.computeChunkLightScoped(chunkCond, empty, true, l -> condInvoked[0] = true));
        assertEquals(false, condInvoked[0]);
        NativeCpuLightEngine.clearThreadLocalScratch();
    }

    @Test
    void dualNoiseProviderAndBlockPredicatesMatchVanillaBitExact() {
        final List<BlockState> states = List.of(
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.COARSE_DIRT.defaultBlockState(),
            Blocks.PODZOL.defaultBlockState(),
            Blocks.MOSS_BLOCK.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState()
        );
        final NormalNoise slowParams = NormalNoise.builder().setBaseOctave(-7).setOctaveCount(2).build();
        final NormalNoise fastParams = NormalNoise.builder().setBaseOctave(-4).setOctaveCount(2).build();
        final long seed = 8675309L;
        final float slowScale = 0.05F;
        final float fastScale = 0.25F;

        for (final net.minecraft.util.InclusiveRange<Integer> variety : List.of(
            new net.minecraft.util.InclusiveRange<>(1, 1),
            new net.minecraft.util.InclusiveRange<>(1, 8),
            new net.minecraft.util.InclusiveRange<>(2, 32)
        )) {
            final net.minecraft.world.level.levelgen.feature.stateproviders.DualNoiseProvider provider =
                new net.minecraft.world.level.levelgen.feature.stateproviders.DualNoiseProvider(
                    variety, slowParams, slowScale, seed, fastParams, fastScale, states
                );
            final Noise refSlow = slowParams.create(new WorldgenRandom(new LegacyRandomSource(seed)));
            final Noise refFast = fastParams.create(new WorldgenRandom(new LegacyRandomSource(seed)));
            final net.minecraft.util.RandomSource rng = new XoroshiroRandomSource(12345L);

            for (int x = -16; x < 16; x += 3) {
                for (int y = 40; y < 80; y += 7) {
                    for (int z = -16; z < 16; z += 3) {
                        final BlockPos pos = new BlockPos(x, y, z);
                        // Exact vanilla reference formula
                        final double vn = refSlow.get(x * slowScale, y * slowScale, z * slowScale);
                        final int localVariety = (int) Mth.clampedMap(vn, -1.0, 1.0, variety.minInclusive(), variety.maxInclusive() + 1);
                        final List<BlockState> possible = new ArrayList<>(localVariety);
                        for (int i = 0; i < localVariety; i++) {
                            final BlockPos off = pos.offset(i * 54545, 0, i * 34234);
                            final float sn = refSlow.get(off.getX() * slowScale, off.getY() * slowScale, off.getZ() * slowScale);
                            final float pv = Mth.clamp((1.0F + sn) / 2.0F, 0.0F, 0.9999F);
                            possible.add(states.get((int) (pv * states.size())));
                        }
                        final float fn = refFast.get(x * fastScale, y * fastScale, z * fastScale);
                        final float pvFinal = Mth.clamp((1.0F + fn) / 2.0F, 0.0F, 0.9999F);
                        final BlockState expected = possible.get((int) (pvFinal * possible.size()));

                        final BlockState actual = provider.getState(null, rng, pos);
                        assertEquals(expected, actual, "DualNoiseProvider mismatch at " + pos + " variety=" + variety);
                    }
                }
            }
        }

        // Verify AllOfPredicate, AnyOfPredicate, StateTestingPredicate (zero & non-zero offset)
        final net.minecraft.world.level.LevelAccessor mockLevel = org.mockito.Mockito.mock(net.minecraft.world.level.LevelAccessor.class);
        final BlockPos origin = new BlockPos(10, 64, -5);
        org.mockito.Mockito.when(mockLevel.getBlockState(origin)).thenReturn(Blocks.AIR.defaultBlockState());
        org.mockito.Mockito.when(mockLevel.getBlockState(origin.below())).thenReturn(Blocks.STONE.defaultBlockState());
        org.mockito.Mockito.when(mockLevel.getBlockState(origin.above())).thenReturn(Blocks.WATER.defaultBlockState());

        final var isAir = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(Blocks.AIR);
        final var belowStone = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(new Vec3i(0, -1, 0), List.of(Blocks.STONE));
        final var aboveDirt = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(new Vec3i(0, 1, 0), List.of(Blocks.DIRT));
        final var allPass = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.allOf(isAir, belowStone);
        final var allFail = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.allOf(isAir, aboveDirt);
        final var anyPass = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.anyOf(aboveDirt, belowStone);
        final var anyFail = net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.anyOf(aboveDirt);

        assertTrue(allPass.test(mockLevel, origin));
        assertEquals(false, allFail.test(mockLevel, origin));
        assertTrue(anyPass.test(mockLevel, origin));
        assertEquals(false, anyFail.test(mockLevel, origin));
    }

    @Test
    void countOnEveryLayerOctreeColumnScanAndNoiseProviderAndNoiseStackMatchVanillaBitExact() {
        // 1. Build a 6-section synthetic ChunkAccess (Y = -16..79) mixing uniform-AIR, uniform-STONE,
        //    Delta-Roaring .lca sections (with caves, water, bedrock), and FlatBitPack sections
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 0L, 4);
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        final int bedrockId = Block.getId(Blocks.BEDROCK.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());

        final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> dummyBiome =
            net.minecraft.core.Holder.direct(null);
        final var dummyBiomes = new net.minecraft.world.level.chunk.PalettedContainer<>(
            dummyBiome,
            net.minecraft.world.level.chunk.Strategy.createForBiomes(new net.minecraft.core.IdMap<>() {
                @Override
                public int getId(final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> value) {
                    return 0;
                }

                @Override
                public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> byId(final int id) {
                    return dummyBiome;
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> iterator() {
                    return List.of(dummyBiome).iterator();
                }
            }),
            null
        );

        try {
            // sec 0 (Y=-16..-1): Delta-Roaring with bedrock at ly=0, stone, cave pocket at ly=6..9, water at ly=10
            final int[] v0 = new int[4096];
            Arrays.fill(v0, stoneId);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    v0[(0 << 8) | (z << 4) | x] = bedrockId;
                    if ((x & 3) == 1) {
                        for (int ly = 6; ly <= 9; ly++) v0[(ly << 8) | (z << 4) | x] = airId;
                        v0[(10 << 8) | (z << 4) | x] = waterId;
                    }
                }
            }
            final GoldLeafOffHeapBlockSectionBacking b0 = encodeDeltaRoaringBacking(v0);

            // sec 1 (Y=0..15): uniform STONE
            final var sec1 = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 1, dummyBiomes, null, Blocks.STONE.defaultBlockState(),
                (short) 4096, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, null, 1
            );

            // sec 2 (Y=16..31): FlatBitPack with dirt shelf at ly=3..5 and air above
            final int[] v2 = new int[4096];
            Arrays.fill(v2, airId);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    for (int ly = 3; ly <= 5; ly++) {
                        v2[(ly << 8) | (z << 4) | x] = dirtId;
                    }
                }
            }
            final var res2 = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                v2, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
            assertNotNull(res2);
            assertNotNull(res2.compactedBacking());

            // sec 3 (Y=32..47): uniform AIR
            final var sec3 = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 3, dummyBiomes, null, Blocks.AIR.defaultBlockState(),
                (short) 0, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, null, 1
            );

            // sec 4 (Y=48..63): Delta-Roaring with floating stone ledge at ly=12..13 and dirty overlay water at ly=14
            final int[] v4 = new int[4096];
            Arrays.fill(v4, airId);
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    v4[(12 << 8) | (z << 4) | x] = stoneId;
                    v4[(13 << 8) | (z << 4) | x] = stoneId;
                }
            }
            final GoldLeafOffHeapBlockSectionBacking b4 = encodeDeltaRoaringBacking(v4);
            b4.setByIndex((14 << 8) | (2 << 4) | 1, Blocks.WATER.defaultBlockState());

            // sec 5 (Y=64..79): uniform AIR
            final var sec5 = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 5, dummyBiomes, null, Blocks.AIR.defaultBlockState(),
                (short) 0, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, null, 1
            );

            final var sec0 = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 0, dummyBiomes, b0, null,
                (short) 3000, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );
            final var sec2 = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 2, dummyBiomes, res2.compactedBacking(), null,
                (short) 768, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );
            final var sec4 = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 4, dummyBiomes, b4, null,
                (short) 128, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );

            final var sections = new net.minecraft.world.level.chunk.LevelChunkSection[] {sec0, sec1, sec2, sec3, sec4, sec5};
            final var mockChunk = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
            org.mockito.Mockito.when(mockChunk.getMinY()).thenReturn(-16);
            org.mockito.Mockito.when(mockChunk.getMaxY()).thenReturn(79);
            org.mockito.Mockito.when(mockChunk.getSections()).thenReturn(sections);
            org.mockito.Mockito.when(mockChunk.getSectionIndex(org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(inv -> ((int) inv.getArgument(0) >> 4) + 1);

            for (final int lx : new int[] {0, 1, 5, 10}) {
                for (final int lz : new int[] {0, 2, 9}) {
                    for (final int yStart : new int[] {85, 79, 64, 62, 31, 15, 0, -15, -16}) {
                        for (int layer = 0; layer <= 5; layer++) {
                            // Vanilla block-by-block reference
                            int expected = Integer.MAX_VALUE;
                            if (yStart > -16) {
                                int curLayer = 0;
                                BlockState cur = (yStart > 79)
                                    ? Blocks.AIR.defaultBlockState()
                                    : sections[(yStart >> 4) + 1].paper$getBlockStateByIndex(((yStart & 15) << 8) | (lz << 4) | lx);
                                for (int y = yStart; y >= -15; y--) {
                                    final int by = y - 1;
                                    final BlockState below = (by > 79)
                                        ? Blocks.AIR.defaultBlockState()
                                        : sections[(by >> 4) + 1].paper$getBlockStateByIndex(((by & 15) << 8) | (lz << 4) | lx);
                                    final boolean bEmpty = below.isAir() || below.is(Blocks.WATER) || below.is(Blocks.LAVA);
                                    final boolean cEmpty = cur.isAir() || cur.is(Blocks.WATER) || cur.is(Blocks.LAVA);
                                    if (!bEmpty && cEmpty && !below.is(Blocks.BEDROCK)) {
                                        if (curLayer == layer) {
                                            expected = by + 1;
                                            break;
                                        }
                                        curLayer++;
                                    }
                                    cur = below;
                                }
                            }
                            final int actual = net.minecraft.world.level.levelgen.placement.CountOnEveryLayerPlacement
                                .findOnGroundYPositionInChunk(mockChunk, lx, yStart, lz, layer);
                            assertEquals(expected, actual,
                                "CountOnEveryLayerPlacement mismatch lx=" + lx + " lz=" + lz + " yStart=" + yStart + " layer=" + layer);
                        }
                    }
                }
            }

            // 2. Verify NoiseProvider.goldleaf$containsBlock and NoiseStack.Perlin monomorphic parity
            final NormalNoise params = NormalNoise.createParity(-4, 1.0, 0.5, 0.25);
            final var np = new net.minecraft.world.level.levelgen.feature.stateproviders.NoiseProvider(
                42L, params, 0.05F, List.of(Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.MOSS_BLOCK.defaultBlockState())
            );
            assertTrue(np.goldleaf$containsBlock(Blocks.GRASS_BLOCK));
            assertTrue(np.goldleaf$containsBlock(Blocks.MOSS_BLOCK));
            assertEquals(false, np.goldleaf$containsBlock(Blocks.STONE));
            assertEquals(false, np.goldleaf$containsBlock(Blocks.AIR));

            final Noise stack = params.create(new WorldgenRandom(new LegacyRandomSource(42L)));
            assertTrue(stack instanceof net.minecraft.world.level.levelgen.synth.NoiseStack);
            final var ns = (net.minecraft.world.level.levelgen.synth.NoiseStack) stack;
            for (int i = 0; i < 64; i++) {
                final double x = i * 1.37 - 20.0;
                final double y = i * 0.73 - 10.0;
                final double z = i * -1.19 + 5.0;
                float expected3 = 0.0F;
                float expected2 = 0.0F;
                for (int l = 0; l < ns.paper$getLayerCount(); l++) {
                    final double f = ns.paper$getLayerFrequency(l);
                    final float a = ns.paper$getLayerAmplitude(l);
                    expected3 += a * ns.paper$getLayerNoise(l).get(x * f, y * f, z * f);
                    expected2 += a * ns.paper$getLayerNoise(l).get(x * f, y * f);
                }
                assertEquals(expected3, ns.get(x, y, z), "NoiseStack.Perlin 3D mismatch at i=" + i);
                assertEquals(expected2, ns.get(x, y), "NoiseStack.Perlin 2D mismatch at i=" + i);
            }

            b0.onDetachedFromContainer();
            res2.compactedBacking().onDetachedFromContainer();
            b4.onDetachedFromContainer();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void phase2bPrimitiveFeaturePlacerEnvironmentScanAndMatchingBlocksMatchVanillaBitExact() {
        final GoldLeafActivePinnedArena arena = GoldLeafActivePinnedArena.global();
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState caveAir = Blocks.CAVE_AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        final BlockState water = Blocks.WATER.defaultBlockState();

        final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> dummyBiome =
            net.minecraft.core.Holder.direct(null);
        final var dummyBiomes = new net.minecraft.world.level.chunk.PalettedContainer<>(
            dummyBiome,
            net.minecraft.world.level.chunk.Strategy.createForBiomes(new net.minecraft.core.IdMap<>() {
                @Override
                public int getId(final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> value) {
                    return 0;
                }

                @Override
                public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> byId(final int id) {
                    return dummyBiome;
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> iterator() {
                    return List.of(dummyBiome).iterator();
                }
            }),
            null
        );

        try {
            // 1. Verify MatchingBlocksPredicate direct fast-paths (sizes 0, 1, 4, 10) vs HolderSet.Direct
            final List<List<Block>> blockSets = List.of(
                List.of(),
                List.of(Blocks.STONE),
                List.of(Blocks.AIR, Blocks.WATER, Blocks.GRASS_BLOCK, Blocks.DIRT),
                List.of(
                    Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE,
                    Blocks.TUFF, Blocks.CALCITE, Blocks.DIRT, Blocks.GRAVEL, Blocks.SAND
                )
            );
            final BlockState[] probes = {
                air, caveAir, stone, dirt, grass, water,
                Blocks.GRANITE.defaultBlockState(), Blocks.SAND.defaultBlockState(), Blocks.BEDROCK.defaultBlockState()
            };
            for (final List<Block> list : blockSets) {
                final var holderSet = net.minecraft.core.HolderSet.direct(Block::builtInRegistryHolder, list);
                final var pred = new net.minecraft.world.level.levelgen.blockpredicates.MatchingBlocksPredicate(
                    net.minecraft.core.Vec3i.ZERO, holderSet
                );
                for (final BlockState st : probes) {
                    final boolean expected = st.is(holderSet);
                    final net.minecraft.world.level.WorldGenLevel stubLevel =
                        org.mockito.Mockito.mock(net.minecraft.world.level.WorldGenLevel.class);
                    org.mockito.Mockito.when(stubLevel.getBlockState(org.mockito.ArgumentMatchers.any(BlockPos.class)))
                        .thenReturn(st);
                    assertEquals(expected, pred.test(stubLevel, BlockPos.ZERO), "MatchingBlocksPredicate test mismatch");
                    assertEquals(expected, pred.goldleaf$testAt(stubLevel, 0, 0, 0, new BlockPos.MutableBlockPos()),
                        "MatchingBlocksPredicate testAt mismatch");
                    assertEquals(expected ? 1 : 0, pred.goldleaf$testUniformColumn(st, 0, 15, 0, 15),
                        "MatchingBlocksPredicate testUniformColumn mismatch");
                }
            }

            // 2. Verify EnvironmentScanPlacement octant/section-accelerated scan vs vanilla block-by-block loop
            // Build 5 sections covering y = [-16..63] with uniform STONE, uniform CAVE_AIR, FlatBitPack mixed,
            // Delta-Roaring + dirty overlay, and uniform AIR.
            final var sections = new net.minecraft.world.level.chunk.LevelChunkSection[5];
            sections[0] = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 0, dummyBiomes, null, stone,
                (short) 4096, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, null, 1
            );
            sections[1] = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 1, dummyBiomes, null, caveAir,
                (short) 0, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, null, 1
            );

            final int[] flatIds = new int[4096];
            final int airId = Block.getId(air);
            final int stoneId = Block.getId(stone);
            final int dirtId = Block.getId(dirt);
            Arrays.fill(flatIds, airId);
            for (int ly = 0; ly < 4; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        flatIds[(ly << 8) | (lz << 4) | lx] = stoneId;
                    }
                }
            }
            flatIds[(9 << 8) | (5 << 4) | 3] = dirtId; // single dirt in octant y=8..11
            final var res2 = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                flatIds, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
            assertNotNull(res2);
            assertNotNull(res2.compactedBacking());
            sections[2] = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 2, dummyBiomes, res2.compactedBacking(), null,
                (short) 1025, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );

            final int[] sec3Ids = new int[4096];
            Arrays.fill(sec3Ids, airId);
            sec3Ids[(12 << 8) | (5 << 4) | 3] = stoneId;
            final GoldLeafOffHeapBlockSectionBacking b3 = encodeDeltaRoaringBacking(sec3Ids);
            b3.setByIndex((2 << 8) | (5 << 4) | 3, dirt); // dirty overlay inside octant y=0..3
            sections[3] = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 3, dummyBiomes, b3, null,
                (short) 2, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 1
            );

            sections[4] = net.minecraft.world.level.chunk.LevelChunkSection.paper$createDirectBackedLazy(
                null, null, null, 4, dummyBiomes, null, air,
                (short) 0, (short) 0, (short) 0, (short) 0, (short) 0,
                net.minecraft.world.level.chunk.LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, null, 1
            );

            final var mockChunk = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
            org.mockito.Mockito.when(mockChunk.getMinY()).thenReturn(-16);
            org.mockito.Mockito.when(mockChunk.getMaxY()).thenReturn(63);
            org.mockito.Mockito.when(mockChunk.getSections()).thenReturn(sections);
            org.mockito.Mockito.when(mockChunk.getSectionIndex(org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(inv -> (((int) inv.getArgument(0)) >> 4) + 1);

            final var mockLevel = org.mockito.Mockito.mock(net.minecraft.world.level.WorldGenLevel.class);
            org.mockito.Mockito.when(mockLevel.getMinY()).thenReturn(-16);
            org.mockito.Mockito.when(mockLevel.getMaxY()).thenReturn(63);
            org.mockito.Mockito.when(mockLevel.getHeight()).thenReturn(80);
            org.mockito.Mockito.when(mockLevel.isOutsideBuildHeight(org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(inv -> {
                    final int y = inv.getArgument(0);
                    return y < -16 || y > 63;
                });
            org.mockito.Mockito.when(mockLevel.getBlockState(org.mockito.ArgumentMatchers.any(BlockPos.class)))
                .thenAnswer(inv -> {
                    final BlockPos p = inv.getArgument(0);
                    final int y = p.getY();
                    if (y < -16 || y > 63) {
                        return air;
                    }
                    return sections[(y >> 4) + 1].paper$getBlockStateByIndex(((y & 15) << 8) | ((p.getZ() & 15) << 4) | (p.getX() & 15));
                });

            final var regionChunks = new net.minecraft.world.level.chunk.ChunkAccess[9];
            regionChunks[4] = mockChunk;
            final var mockGen = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkGenerator.class);
            org.mockito.Mockito.when(mockGen.getMinY()).thenReturn(-16);
            org.mockito.Mockito.when(mockGen.getGenDepth()).thenReturn(80);
            final var ctx = new net.minecraft.world.level.levelgen.placement.PlacementContext(
                mockLevel, mockGen, java.util.Optional.empty(), false, regionChunks, -16, -16
            );

            final var predicates = List.of(
                new net.minecraft.world.level.levelgen.blockpredicates.HasSturdyFacePredicate(
                    new net.minecraft.core.Vec3i(0, -1, 0), net.minecraft.core.Direction.UP
                ),
                net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(Blocks.STONE, Blocks.DIRT),
                net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.allOf(
                    net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(Blocks.AIR),
                    net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.hasSturdyFace(
                        net.minecraft.core.Direction.DOWN, net.minecraft.core.Direction.UP
                    )
                )
            );
            final var allowedList = List.of(
                net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.alwaysTrue(),
                net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(Blocks.AIR),
                net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.not(
                    net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(Blocks.STONE)
                )
            );
            final BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
            for (final var dir : new net.minecraft.core.Direction[] {net.minecraft.core.Direction.DOWN, net.minecraft.core.Direction.UP}) {
                for (final var target : predicates) {
                    for (final var allowed : allowedList) {
                        for (final int maxSteps : new int[] {1, 4, 16, 32}) {
                            final var scan = net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement.scanningFor(
                                dir, target, allowed, maxSteps
                            );
                            for (final int lx : new int[] {0, 3}) {
                                final int lz = (lx == 3) ? 5 : 0;
                                for (int y0 = -16; y0 <= 63; y0 += 3) {
                                    // Vanilla reference loop
                                    int expected = Integer.MIN_VALUE;
                                    final BlockPos.MutableBlockPos vp = new BlockPos.MutableBlockPos(lx, y0, lz);
                                    if (allowed.test(mockLevel, vp)) {
                                        boolean returned = false;
                                        for (int s = 0; s < maxSteps; s++) {
                                            if (target.test(mockLevel, vp)) {
                                                expected = vp.getY();
                                                returned = true;
                                                break;
                                            }
                                            vp.move(dir);
                                            if (mockLevel.isOutsideBuildHeight(vp.getY())) {
                                                returned = true;
                                                break;
                                            }
                                            if (!allowed.test(mockLevel, vp)) {
                                                break;
                                            }
                                        }
                                        if (!returned && target.test(mockLevel, vp)) {
                                            expected = vp.getY();
                                        }
                                    }
                                    final int actual = scan.goldleaf$scanVertical(ctx, lx, y0, lz, scratch);
                                    assertEquals(expected, actual,
                                        "EnvironmentScanPlacement mismatch dir=" + dir + " y0=" + y0 + " maxSteps=" + maxSteps + " lx=" + lx);
                                }
                            }
                        }
                    }
                }
            }

            // 3. Verify FeaturePlacer primitive (x,y,z) pipeline preserves exact DFS order & RNG state vs vanilla boxed loop
            final List<BlockPos> actualPositions = new java.util.ArrayList<>();
            final net.minecraft.world.level.levelgen.feature.Feature recordingFeature =
                new net.minecraft.world.level.levelgen.feature.Feature() {
                    @Override
                    public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.feature.Feature> codec() {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public boolean place(
                        final net.minecraft.world.level.WorldGenLevel lvl,
                        final net.minecraft.world.level.chunk.ChunkGenerator gen,
                        final net.minecraft.util.RandomSource rnd,
                        final BlockPos orig
                    ) {
                        actualPositions.add(orig);
                        rnd.nextInt(7); // verify RNG order at leaf
                        return true;
                    }
                };
            final net.minecraft.world.level.levelgen.placement.PlacementModifier customMod =
                new net.minecraft.world.level.levelgen.placement.PlacementModifier() {
                    @Override
                    public void modify(
                        final net.minecraft.world.level.levelgen.placement.PlacementContext c,
                        final net.minecraft.util.RandomSource r,
                        final BlockPos o,
                        final java.util.function.Consumer<BlockPos> out
                    ) {
                        out.accept(o.offset(0, 1, 0));
                        if (r.nextBoolean()) {
                            out.accept(o.offset(1, 0, 0));
                        }
                    }

                    @Override
                    public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.placement.PlacementModifier> codec() {
                        throw new UnsupportedOperationException();
                    }
                };
            final List<net.minecraft.world.level.levelgen.placement.PlacementModifier> chain = List.of(
                net.minecraft.world.level.levelgen.placement.CountPlacement.of(5),
                net.minecraft.world.level.levelgen.placement.InSquarePlacement.spread(),
                net.minecraft.world.level.levelgen.placement.HeightRangePlacement.uniform(
                    net.minecraft.world.level.levelgen.VerticalAnchor.absolute(-8),
                    net.minecraft.world.level.levelgen.VerticalAnchor.absolute(40)
                ),
                net.minecraft.world.level.levelgen.placement.OffsetPlacement.of(0, 1, 0),
                customMod,
                net.minecraft.world.level.levelgen.placement.BlockPredicateFilter.forPredicate(
                    net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate.matchesBlocks(Blocks.AIR, Blocks.CAVE_AIR)
                )
            );
            final var placedFeature = new net.minecraft.world.level.levelgen.placement.PlacedFeature(
                net.minecraft.core.Holder.direct(recordingFeature), chain
            );
            final var rngActual = new XoroshiroRandomSource(123456789L);
            final var placer = new net.minecraft.world.level.levelgen.placement.FeaturePlacer(mockLevel, mockGen, regionChunks, -16, -16);
            placer.place(placedFeature, rngActual, new BlockPos(0, 0, 0));

            // Vanilla reference boxed DFS stack
            final List<BlockPos> expectedPositions = new java.util.ArrayList<>();
            final var rngExpected = new XoroshiroRandomSource(123456789L);
            final var refCtx = new net.minecraft.world.level.levelgen.placement.PlacementContext(
                mockLevel, mockGen, java.util.Optional.empty(), false, regionChunks, -16, -16
            );
            final List<BlockPos> posStack = new java.util.ArrayList<>();
            final List<Integer> idxStack = new java.util.ArrayList<>();
            final List<BlockPos> modOut = new java.util.ArrayList<>();
            posStack.add(new BlockPos(0, 0, 0));
            idxStack.add(0);
            while (!posStack.isEmpty()) {
                final BlockPos p = posStack.removeLast();
                final int mi = idxStack.removeLast();
                modOut.clear();
                chain.get(mi).modify(refCtx, rngExpected, p, modOut::add);
                if (mi + 1 < chain.size()) {
                    for (int k = modOut.size() - 1; k >= 0; k--) {
                        posStack.add(modOut.get(k));
                        idxStack.add(mi + 1);
                    }
                } else {
                    for (final BlockPos np : modOut) {
                        expectedPositions.add(np);
                        rngExpected.nextInt(7);
                    }
                }
            }
            assertEquals(expectedPositions, actualPositions, "FeaturePlacer primitive DFS positions mismatch");
            assertEquals(rngExpected.nextLong(), rngActual.nextLong(), "FeaturePlacer primitive RNG post-state mismatch");

            res2.compactedBacking().onDetachedFromContainer();
            b3.onDetachedFromContainer();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void phase2dPerlin2dAndNoiseProviderSingleStateAndDualNoiseSingleVarietyMatchBitExact() {
        final NormalNoise params = NormalNoise.createParity(-5, 1.0, 0.5, 0.25, 0.125);
        final Noise stack = params.create(new WorldgenRandom(new LegacyRandomSource(987654321L)));
        for (int i = 0; i < 128; i++) {
            final double x = i * 3.17 - 150.0;
            final double z = i * -2.41 + 90.0;
            assertEquals(stack.get(x, 0.0, z), stack.get(x, z),
                "PerlinNoise 2D y==0 fast-path must match 3D get(x, 0.0, z) bit-exact at i=" + i);
        }
        // Also verify wrap boundary (> 1.6777216E7)
        assertEquals(stack.get(2.5E7, 0.0, -3.1E7), stack.get(2.5E7, -3.1E7),
            "PerlinNoise 2D wrap boundary mismatch");

        final var stubLevel = org.mockito.Mockito.mock(net.minecraft.world.level.WorldGenLevel.class);
        final var rng = new XoroshiroRandomSource(42L);
        final var singleNp = new net.minecraft.world.level.levelgen.feature.stateproviders.NoiseProvider(
            77L, params, 0.05F, List.of(Blocks.MOSS_BLOCK.defaultBlockState(), Blocks.MOSS_BLOCK.defaultBlockState())
        );
        assertEquals(Blocks.MOSS_BLOCK.defaultBlockState(), singleNp.getState(stubLevel, rng, new BlockPos(12, 64, -33)));

        final var singleVarDual = new net.minecraft.world.level.levelgen.feature.stateproviders.DualNoiseProvider(
            new net.minecraft.util.InclusiveRange<>(1, 1),
            params,
            0.05F,
            77L,
            params,
            0.1F,
            List.of(Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.DIRT.defaultBlockState(), Blocks.COARSE_DIRT.defaultBlockState())
        );
        // With variety=[1,1], chosenIdx is always 0 -> slowNoise(x, y, z) directly
        final var slowRef = new net.minecraft.world.level.levelgen.feature.stateproviders.NoiseProvider(
            77L, params, 0.05F, List.of(Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.DIRT.defaultBlockState(), Blocks.COARSE_DIRT.defaultBlockState())
        );
        for (int i = 0; i < 64; i++) {
            final BlockPos p = new BlockPos(i * 7 - 100, 64, i * -5 + 30);
            assertEquals(slowRef.getState(stubLevel, rng, p), singleVarDual.getState(stubLevel, rng, p),
                "DualNoiseProvider variety=[1,1] mismatch at " + p);
        }
    }

    @Test
    void phase2eZeroAllocRngBulkSectionCarvingMaskAndSplineParity() {
        // 1. XoroshiroPositionalRandomFactory.goldleaf$nextFloatAt bit-exact parity (including zero-state fallback)
        final var posFactory = new XoroshiroRandomSource.XoroshiroPositionalRandomFactory(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        for (int i = -32; i < 32; i++) {
            final int x = i * 17;
            final int y = i * 3 + 60;
            final int z = i * -29;
            assertEquals(posFactory.at(x, y, z).nextFloat(), posFactory.goldleaf$nextFloatAt(x, y, z),
                "goldleaf$nextFloatAt mismatch at (" + x + "," + y + "," + z + ")");
        }
        final long exactZeroLo = net.minecraft.util.Mth.getSeed(11, -5, 23);
        final var zeroEdgeFactory = new XoroshiroRandomSource.XoroshiroPositionalRandomFactory(exactZeroLo, 0L);
        assertEquals(zeroEdgeFactory.at(11, -5, 23).nextFloat(), zeroEdgeFactory.goldleaf$nextFloatAt(11, -5, 23),
            "goldleaf$nextFloatAt (s0|s1)==0L fallback mismatch");

        // 2. XoroshiroRandomSource.setSeed in-place reseed bit-exact parity
        final var reused = new XoroshiroRandomSource(1L);
        for (final long seed : new long[] {0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 8675309L, 42L}) {
            reused.setSeed(seed);
            final var fresh = new XoroshiroRandomSource(seed);
            for (int k = 0; k < 16; k++) {
                assertEquals(fresh.nextLong(), reused.nextLong(), "setSeed mismatch for seed=" + seed + " step=" + k);
            }
        }

        // 3. BulkSectionAccess S-002 exact acquire/release parity across 0, 1, 2, 3, and 4 distinct sections
        for (final int distinctCount : new int[] {0, 1, 2, 3, 4}) {
            final var mockLevel = org.mockito.Mockito.mock(net.minecraft.world.level.LevelAccessor.class);
            final var mockChunk = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.ChunkAccess.class);
            final var sections = new net.minecraft.world.level.chunk.LevelChunkSection[4];
            final int[] acquires = new int[4];
            final int[] releases = new int[4];
            for (int s = 0; s < 4; s++) {
                final int idx = s;
                sections[s] = org.mockito.Mockito.mock(net.minecraft.world.level.chunk.LevelChunkSection.class);
                org.mockito.Mockito.doAnswer(inv -> {
                    acquires[idx]++;
                    return null;
                }).when(sections[s]).acquire();
                org.mockito.Mockito.doAnswer(inv -> {
                    releases[idx]++;
                    return null;
                }).when(sections[s]).release();
                org.mockito.Mockito.when(mockChunk.getSection(idx)).thenReturn(sections[idx]);
            }
            org.mockito.Mockito.when(mockLevel.getSectionsCount()).thenReturn(4);
            org.mockito.Mockito.when(mockLevel.getSectionIndex(org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(inv -> ((int) inv.getArgument(0)) >> 4);
            org.mockito.Mockito.when(mockLevel.getChunk(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(mockChunk);

            final var access = new net.minecraft.world.level.chunk.BulkSectionAccess(mockLevel);
            // Visit distinct sections twice in alternating order to exercise inline LRU swap + map promotion
            for (int pass = 0; pass < 2; pass++) {
                for (int s = 0; s < distinctCount; s++) {
                    final var got = access.getSection(new BlockPos(3, (s << 4) + 5, 7));
                    assertEquals(sections[s], got, "Wrong section returned for distinctCount=" + distinctCount + " s=" + s);
                }
            }
            access.close();
            access.close(); // idempotent double-close safety
            for (int s = 0; s < 4; s++) {
                final int expected = s < distinctCount ? 1 : 0;
                assertEquals(expected, acquires[s], "Acquire count mismatch distinctCount=" + distinctCount + " s=" + s);
                assertEquals(expected, releases[s], "Release count mismatch distinctCount=" + distinctCount + " s=" + s);
            }
        }

        // 4. CarvingMask.goldleaf$reset reuse vs height mismatch
        final var mask = new net.minecraft.world.level.chunk.CarvingMask(-63, 312);
        mask.carve(3, 10, 5);
        assertEquals(false, mask.isEmpty());
        assertTrue(mask.goldleaf$reset(-63, 312));
        assertTrue(mask.isEmpty(), "CarvingMask must be empty after reset");
        assertEquals(false, mask.goldleaf$reset(-63, 120), "Mismatched height must return false");

        // 5. SplineFunction.Sampler.sampleValue ThreadLocal frame pool parity (nested splines)
        final var innerCoord = new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction.Coordinate(
            new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(0.5F)
        );
        final var innerSpline = net.minecraft.util.CubicSpline.builder(innerCoord)
            .addPoint(0.0F, 1.0F)
            .addPoint(1.0F, 3.0F)
            .build();
        final var outerCoord = new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction.Coordinate(
            new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction(innerSpline)
        );
        final var outerSpline = net.minecraft.util.CubicSpline.builder(outerCoord)
            .addPoint(1.0F, 10.0F)
            .addPoint(3.0F, 30.0F)
            .build();
        final var outerFn = new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction(outerSpline);
        final var compiled = outerFn.compileSampler(
            org.mockito.Mockito.mock(net.minecraft.world.level.levelgen.densityfunction.DensityFunction.CompileContext.class)
        );
        final var ctx = net.minecraft.world.level.levelgen.densityfunction.SamplerContext.EMPTY_UNCACHED;
        final var vol = new net.minecraft.world.level.levelgen.densityfunction.DensityVolume(2, 2, 2, 0, 0, 0, 1, 1, 1);
        final var buf = net.minecraft.world.level.levelgen.densityfunction.DensityBuffer.createUnpooled(vol.size());
        compiled.sampleVolume(ctx, buf, vol);
        for (int i = 0; i < 8; i++) {
            assertEquals(buf.get(i), compiled.sampleValue(ctx, i & 1, (i >> 1) & 1, (i >> 2) & 1),
                "Nested SplineFunction ThreadLocal PointSplineInput mismatch at i=" + i);
        }
    }
}
