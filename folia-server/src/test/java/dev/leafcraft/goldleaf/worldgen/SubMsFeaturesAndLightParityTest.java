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
}
