package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 parity and lifecycle verification for {@link EntityComputeSlab}
 * ({@code goldleaf-ADR-008}, {@code goldleaf-ADR-027}, {@code goldleaf-ADR-028}).
 */
class EntityComputeSlabParityTest {

    @Test
    void cpuNativeAndOpenClGpuMatchJavaReferenceAndVanillaPushFormula() throws Exception {
        final int nEntities = 1900;
        final int nPlayers = 96;
        final int nArchetypes = 8;
        final int maxCollisions = 8;
        final int modeFlags = EntityComputeSlab.packModeFlags(
            EntityComputeSlab.MODE_K1 | EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_K3,
            maxCollisions
        );

        try (EntityComputeSlab refSlab = new EntityComputeSlab(2048, false);
             EntityComputeSlab cpuSlab = new EntityComputeSlab(2048, false);
             EntityComputeSlab gpuSlab = new EntityComputeSlab(2048, true)) {

            assertTrue(refSlab.tryAcquireForWrite(0));
            assertTrue(cpuSlab.tryAcquireForWrite(0));
            assertTrue(gpuSlab.tryAcquireForWrite(0));

            populateDeterministicWorld(refSlab, 0, nEntities, nPlayers, nArchetypes);
            populateDeterministicWorld(cpuSlab, 0, nEntities, nPlayers, nArchetypes);
            populateDeterministicWorld(gpuSlab, 0, nEntities, nPlayers, nArchetypes);

            refSlab.evalJavaReference(0, nEntities, nPlayers, nArchetypes, modeFlags);

            assertTrue(GoldLeafNativeBridge.isAvailable(), "Tier-1 C11 native library should be loaded in test JVM");
            assertTrue(cpuSlab.evalCpu(0, nEntities, nPlayers, nArchetypes, modeFlags));
            assertEquals(EntityComputeSlab.STATE_READY, cpuSlab.bufferState(0));
            assertSlabOutputsEqual("C11-Native", refSlab, 0, cpuSlab, 0, nEntities, maxCollisions);

            if (GoldLeafOpenClBridge.isAvailable()) {
                assertTrue(gpuSlab.isGpuBacked(), "GPU slab must be GPU-backed when OpenCL GPU is available");
                assertTrue(gpuSlab.submitGpuAsync(0, nEntities, nPlayers, nArchetypes, modeFlags));
                int pollRc = 0;
                final long deadline = System.nanoTime() + 5_000_000_000L;
                while (pollRc == 0 && System.nanoTime() < deadline) {
                    pollRc = gpuSlab.pollGpuComplete(0);
                    if (pollRc == 0) {
                        Thread.onSpinWait();
                    }
                }
                assertEquals(1, pollRc, "OpenCL async entity slab dispatch must complete cleanly");
                assertEquals(EntityComputeSlab.STATE_READY, gpuSlab.bufferState(0));
                assertSlabOutputsEqual("OpenCL-GPU", refSlab, 0, gpuSlab, 0, nEntities, maxCollisions);
            }
        }
    }

    @Test
    void k2PushVectorMatchesExactVanillaSymmetryAndComplexNeighborForcesFallback() {
        try (EntityComputeSlab slab = new EntityComputeSlab(256, true)) {
            assertTrue(slab.tryAcquireForWrite(0));
            // Entities 0 & 1 overlap at dx = 0.25, dz = 0.10 -> exact vanilla push
            slab.writeEntity(0, 0, 10.25f, 64.0f, 20.10f, 0.30f, 0.90f, 0.30f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
            slab.writeEntity(0, 1, 10.00f, 64.0f, 20.00f, 0.30f, 0.90f, 0.30f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
            // Entity 2 (simple) overlaps Entity 3 (complex, e.g. boat/player) -> both must report cram = -1
            slab.writeEntity(0, 2, 50.00f, 64.0f, 50.00f, 0.30f, 0.90f, 0.30f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
            slab.writeEntity(0, 3, 50.20f, 64.0f, 50.00f, 0.50f, 0.90f, 0.50f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE);
            // Entity 4 isolated -> cram = 0, push = (0, 0)
            slab.writeEntity(0, 4, 100.00f, 64.0f, 100.00f, 0.30f, 0.90f, 0.30f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);

            final int mode = EntityComputeSlab.packModeFlags(EntityComputeSlab.MODE_K2, 8);
            assertTrue(slab.evalCpu(0, 5, 0, 0, mode));

            // Vanilla formula: xa = 0.25, za = 0.10, dd = sqrt(0.25) = 0.5, pow = min(1, 1/0.5) = 1.0
            // single push = (xa/0.5)*1.0*0.05 = 0.025; net symmetric pair push = 2 * 0.025 = 0.05
            final float expectedDx = 0.05f;
            final float expectedDz = 0.02f;
            assertEquals(1, slab.readOutCramCount(0, 0));
            assertEquals(expectedDx, slab.readOutPushDx(0, 0), 1e-5f);
            assertEquals(expectedDz, slab.readOutPushDz(0, 0), 1e-5f);
            assertEquals(1, slab.readOutCramCount(0, 1));
            assertEquals(-expectedDx, slab.readOutPushDx(0, 1), 1e-5f);
            assertEquals(-expectedDz, slab.readOutPushDz(0, 1), 1e-5f);

            assertEquals(-1, slab.readOutCramCount(0, 2), "Simple entity touching complex neighbor must fall back");
            assertEquals(-1, slab.readOutCramCount(0, 3), "Complex entity must fall back");
            assertEquals(0, slab.readOutCramCount(0, 4), "Isolated entity must report 0 cramming");
            assertEquals(0.0f, slab.readOutPushDx(0, 4), 1e-6f);
            assertEquals(0.0f, slab.readOutPushDz(0, 4), 1e-6f);
        }
    }

    @Test
    void oversizedEntityForcesFallbackAndDoubleBufferLifecycleIsIdempotent() {
        try (EntityComputeSlab slab = new EntityComputeSlab(256, false)) {
            assertTrue(slab.tryAcquireForWrite(0));
            assertFalse(slab.tryAcquireForWrite(0), "Already-acquired buffer must reject second writer");
            assertTrue(slab.tryAcquireForWrite(1), "Second ping-pong buffer must be independently acquirable");

            slab.writeEntity(0, 0, 0.0f, 64.0f, 0.0f, 0.30f, 0.90f, 0.30f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
            slab.writeEntity(0, 1, 200.0f, 64.0f, 200.0f, 2.5f, 2.5f, 2.5f, 0.0f,
                EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_OVERSIZED);

            final int modeNormal = EntityComputeSlab.packModeFlags(EntityComputeSlab.MODE_K2, 8);
            slab.evalCpu(0, 2, 0, 0, modeNormal);
            assertEquals(0, slab.readOutCramCount(0, 0));
            assertEquals(-1, slab.readOutCramCount(0, 1));

            final int modeOversized = EntityComputeSlab.packModeFlags(
                EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_REGION_HAS_OVERSIZED, 8);
            slab.evalCpu(0, 2, 0, 0, modeOversized);
            assertEquals(-1, slab.readOutCramCount(0, 0));
            assertEquals(-1, slab.readOutCramCount(0, 1));

            slab.releaseBufferToIdle(0);
            slab.releaseBufferToIdle(1);
            assertEquals(EntityComputeSlab.STATE_IDLE, slab.bufferState(0));
            assertEquals(EntityComputeSlab.STATE_IDLE, slab.bufferState(1));

            slab.close();
            slab.close(); // S-002 idempotent double-close
            assertTrue(slab.isClosed());
            assertFalse(slab.tryAcquireForWrite(0));
        }
    }

    @Test
    void configDefaultsOffAndValidatesBounds() throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        cfg.validate();
        assertFalse(cfg.entities.gpuAcceleration);
        assertEquals(256, cfg.entities.advanced.minEntities);
        assertEquals(16384, cfg.entities.advanced.maxEntitiesPerRegion);
        assertEquals("auto", cfg.entities.advanced.backend);

        cfg.entities.advanced.backend = "npu-invalid";
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.entities.advanced.backend = "gpu";
        cfg.entities.advanced.maxEntitiesPerRegion = 100;
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void trackerDeltaSlabC11MatchesJavaBitExactAndClosesCleanly() {
        final int n = 1024;
        final Random rng = new Random(0x7EAC4E21L);
        try (RegionEntityTrackerSlab slab = new RegionEntityTrackerSlab();
             java.lang.foreign.Arena refArena = java.lang.foreign.Arena.ofConfined()) {
            assertTrue(slab.ensureCapacity(n) >= n);
            final java.lang.foreign.MemorySegment refIn = refArena.allocate((long) n * RegionEntityTrackerSlab.RECORD_STRIDE, 64L);
            final java.lang.foreign.MemorySegment refOut = refArena.allocate(n, 64L);
            final java.lang.foreign.ValueLayout.OfDouble dLe =
                java.lang.foreign.ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);
            final java.lang.foreign.ValueLayout.OfFloat fLe =
                java.lang.foreign.ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);

            int stationary = 0;
            int moved = 0;
            for (int i = 0; i < n; i++) {
                final double bx = (rng.nextDouble() - 0.5D) * 2000.0D;
                final double by = 64.0D + (rng.nextDouble() - 0.5D) * 40.0D;
                final double bz = (rng.nextDouble() - 0.5D) * 2000.0D;
                double cx = bx;
                double cy = by;
                double cz = bz;
                float yRot = (rng.nextFloat() - 0.5f) * 720.0f;
                float xRot = (rng.nextFloat() - 0.5f) * 180.0f;
                float headRot = (rng.nextFloat() - 0.5f) * 720.0f;
                byte lastY = net.minecraft.util.Mth.packDegrees(yRot);
                byte lastX = net.minecraft.util.Mth.packDegrees(xRot);
                byte lastH = net.minecraft.util.Mth.packDegrees(headRot);

                switch (i % 6) {
                    case 0 -> { /* exact stationary */ }
                    case 1 -> { /* sub-epsilon position jitter */
                        cx += 1.0e-4D;
                        cy -= 1.0e-4D;
                        cz += 1.0e-4D;
                    }
                    case 2 -> cx += 0.05D; // pos changed
                    case 3 -> yRot += 3.5f; // yaw changed
                    case 4 -> headRot -= 4.2f; // head yaw changed
                    default -> {
                        cz -= 0.02D;
                        xRot += 2.8f;
                        headRot += 5.0f;
                    }
                }
                slab.writeRecord(i, cx, cy, cz, bx, by, bz, yRot, xRot, headRot, lastY, lastX, lastH);
                final long off = (long) i * RegionEntityTrackerSlab.RECORD_STRIDE;
                refIn.set(dLe, off, cx);
                refIn.set(dLe, off + 8L, cy);
                refIn.set(dLe, off + 16L, cz);
                refIn.set(dLe, off + 24L, bx);
                refIn.set(dLe, off + 32L, by);
                refIn.set(dLe, off + 40L, bz);
                refIn.set(fLe, off + 48L, yRot);
                refIn.set(fLe, off + 52L, xRot);
                refIn.set(fLe, off + 56L, headRot);
                refIn.set(java.lang.foreign.ValueLayout.JAVA_BYTE, off + 60L, lastY);
                refIn.set(java.lang.foreign.ValueLayout.JAVA_BYTE, off + 61L, lastX);
                refIn.set(java.lang.foreign.ValueLayout.JAVA_BYTE, off + 62L, lastH);
                refIn.set(java.lang.foreign.ValueLayout.JAVA_BYTE, off + 63L, (byte) 0);
            }

            assertTrue(slab.evaluateBatch(n));
            RegionEntityTrackerSlab.evaluateJavaReference(refIn, refOut, n);
            for (int i = 0; i < n; i++) {
                final byte expected = refOut.get(java.lang.foreign.ValueLayout.JAVA_BYTE, i);
                final byte actual = slab.readFlags(i);
                assertEquals(expected, actual, "tracker delta mismatch at " + i);
                if (expected == 0) {
                    stationary++;
                } else {
                    moved++;
                }
            }
            assertTrue(stationary > 250 && moved > 500, "expected mix of stationary/moved: " + stationary + "/" + moved);
            slab.close();
            assertTrue(slab.isClosed());
            slab.close(); // idempotent S-002 teardown
        }
    }

    private static void populateDeterministicWorld(
        final EntityComputeSlab slab,
        final int bufIdx,
        final int nEntities,
        final int nPlayers,
        final int nArchetypes
    ) {
        final Random rng = new Random(0x5EED1900L);

        for (int a = 0; a < nArchetypes; a++) {
            for (int b = 0; b < EntityComputeSlab.MAX_BEHAVIORS; b++) {
                if (b % 5 == 0) {
                    slab.writeBehaviorRule(bufIdx, nEntities, nArchetypes, a, b, 0L, 0L, 0L, 0L);
                } else {
                    final long rp0 = (1L << rng.nextInt(64)) | (1L << rng.nextInt(64));
                    final long rp1 = rng.nextBoolean() ? (1L << rng.nextInt(64)) : 0L;
                    final long ra0 = (1L << rng.nextInt(64)) & ~rp0;
                    final long ra1 = rng.nextBoolean() ? ((1L << rng.nextInt(64)) & ~rp1) : 0L;
                    slab.writeBehaviorRule(bufIdx, nEntities, nArchetypes, a, b, rp0, rp1, ra0, ra1);
                }
            }
        }

        for (int p = 0; p < nPlayers; p++) {
            slab.writePlayer(
                bufIdx,
                nEntities,
                p,
                (rng.nextFloat() - 0.5f) * 200.0f,
                64.0f + (rng.nextFloat() - 0.5f) * 20.0f,
                (rng.nextFloat() - 0.5f) * 200.0f
            );
        }

        for (int i = 0; i < nEntities; i++) {
            final float x;
            final float z;
            if (i < 400) {
                x = (rng.nextFloat() - 0.5f) * 16.0f;
                z = (rng.nextFloat() - 0.5f) * 16.0f;
            } else {
                x = (rng.nextFloat() - 0.5f) * 240.0f;
                z = (rng.nextFloat() - 0.5f) * 240.0f;
            }
            final float y = 64.0f + (rng.nextFloat() - 0.5f) * 4.0f;
            final int arch = i % nArchetypes;
            int flags = EntityComputeSlab.FLAG_PUSHABLE | (arch << 8);
            if (i % 25 != 0) {
                flags |= EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;
            }
            if (i % 3 == 0) {
                flags |= EntityComputeSlab.FLAG_HAS_BRAIN;
            }
            final long mem0 = rng.nextLong();
            final long mem1 = rng.nextLong();
            final long cand = rng.nextLong();
            slab.writeEntity(bufIdx, i, x, y, z, 0.35f, 0.90f, 0.35f, 0.0f, flags);
            slab.writeEntityK1(bufIdx, nEntities, i, mem0, mem1, cand);
        }
    }

    private static void assertSlabOutputsEqual(
        final String label,
        final EntityComputeSlab expected,
        final int expBuf,
        final EntityComputeSlab actual,
        final int actBuf,
        final int nEntities,
        final int maxCollisions
    ) {
        int zeroCram = 0;
        int posCram = 0;
        int fallbackCram = 0;
        for (int i = 0; i < nEntities; i++) {
            assertEquals(
                expected.readOutBehMask(expBuf, i),
                actual.readOutBehMask(actBuf, i),
                label + " K1 behMask mismatch at entity " + i
            );
            final int expCram = expected.readOutCramCount(expBuf, i);
            final int actCram = actual.readOutCramCount(actBuf, i);
            assertEquals(expCram, actCram, label + " K2 cramCount mismatch at entity " + i);
            if (expCram == 0) {
                zeroCram++;
            } else if (expCram > 0) {
                posCram++;
            } else {
                fallbackCram++;
            }
            if (expCram >= 0 && expCram <= maxCollisions) {
                assertEquals(
                    expected.readOutPushDx(expBuf, i),
                    actual.readOutPushDx(actBuf, i),
                    1e-4f,
                    label + " K2 pushDx mismatch at entity " + i
                );
                assertEquals(
                    expected.readOutPushDz(expBuf, i),
                    actual.readOutPushDz(actBuf, i),
                    1e-4f,
                    label + " K2 pushDz mismatch at entity " + i
                );
            }
            assertEquals(
                expected.readOutNearestPlayerIdx(expBuf, i),
                actual.readOutNearestPlayerIdx(actBuf, i),
                label + " K3 nearestPlayerIdx mismatch at entity " + i
            );
            final float expD2 = expected.readOutNearestPlayerDist2(expBuf, i);
            final float actD2 = actual.readOutNearestPlayerDist2(actBuf, i);
            assertEquals(expD2, actD2, Math.max(1e-3f, Math.abs(expD2) * 1e-5f),
                label + " K3 nearestPlayerDist2 mismatch at entity " + i);
        }
        assertTrue(zeroCram > 0 && posCram > 0 && fallbackCram > 0,
            "Test world must exercise zero (" + zeroCram + "), positive (" + posCram + "), and fallback (" + fallbackCram + ") K2 cases");
    }

    @Test
    void k2DeduplicatesColliding3x3SpatialHashBucketsInJavaAndNativeC() {
        // Cell (-997, -870) has 3x3 neighbors (dx=+1, dz=0) and (dx=0, dz=+1) that both hash to bucket 1418.
        final int cx = -997;
        final int cz = -870;
        final int h1 = (((cx + 1) * 73856093) ^ (cz * 19349663)) & (EntityComputeSlab.CELL_BUCKETS - 1);
        final int h2 = ((cx * 73856093) ^ ((cz + 1) * 19349663)) & (EntityComputeSlab.CELL_BUCKETS - 1);
        assertEquals(h1, h2, "Regression fixture must trigger a 3x3 spatial-hash bucket collision");

        final float x0 = cx * 4.0f + 3.9f; // cell (-997, -870)
        final float x1 = cx * 4.0f + 4.1f; // cell (-996, -870), distance 0.2f < halfW0 + halfW1 = 0.7f
        final float z = cz * 4.0f + 2.0f;
        final int flags = EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;

        // Exact vanilla single-pair push repulsion for xa = x0 - x1 = -0.2f, za = 0
        final float dd = (float) Math.sqrt(0.2f);
        final float expectedDx0 = (-0.2f / dd) * Math.min(1.0f, 1.0f / dd) * 0.10f;

        try (EntityComputeSlab javaSlab = new EntityComputeSlab(64, false);
             EntityComputeSlab nativeSlab = new EntityComputeSlab(64, false)) {
            javaSlab.writeEntity(0, 0, x0, 64.0f, z, 0.35f, 0.90f, 0.35f, 0.0f, flags);
            javaSlab.writeEntity(0, 1, x1, 64.0f, z, 0.35f, 0.90f, 0.35f, 0.0f, flags);
            javaSlab.evalJavaReference(0, 2, 0, 0, EntityComputeSlab.MODE_K2 | (24 << 16));
            assertEquals(1, javaSlab.readOutCramCount(0, 0), "Java K2 must count colliding-bucket neighbor exactly once");
            assertEquals(expectedDx0, javaSlab.readOutPushDx(0, 0), 1e-4f, "Java K2 must not double push force on hash collision");

            if (GoldLeafNativeBridge.isAvailable()) {
                nativeSlab.writeEntity(0, 0, x0, 64.0f, z, 0.35f, 0.90f, 0.35f, 0.0f, flags);
                nativeSlab.writeEntity(0, 1, x1, 64.0f, z, 0.35f, 0.90f, 0.35f, 0.0f, flags);
                assertTrue(nativeSlab.evalCpu(0, 2, 0, 0, EntityComputeSlab.MODE_K2 | (24 << 16)));
                assertEquals(1, nativeSlab.readOutCramCount(0, 0), "Native C K2 must count colliding-bucket neighbor exactly once");
                assertEquals(expectedDx0, nativeSlab.readOutPushDx(0, 0), 1e-4f, "Native C K2 must not double push force on hash collision");
            }
        }
    }

    @Test
    void dynamic32kHashResizingFluctuatingCountsAndMobFilteredK3MatchReferenceAndReleaseOffHeap() throws Exception {
        dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer.drainQuiescentForTests();
        final long liveBefore = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.liveAllocatedBytes();
        final int[] tickSizes = { 10_000, 200, 12_000 };
        final int nPlayers = 50;
        final int maxCollisions = 8;
        final int modeFlags = EntityComputeSlab.packModeFlags(
            EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_K3 | EntityComputeSlab.MODE_K3_FILTER_MOBS,
            maxCollisions
        );

        try (EntityComputeSlab refSlab = new EntityComputeSlab(12_288, false);
             EntityComputeSlab cpuSlab = new EntityComputeSlab(12_288, false)) {
            assertTrue(
                dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.liveAllocatedBytes() > liveBefore,
                "CPU EntityComputeSlab must allocate via NativeOffHeapAllocator GlobalSession"
            );
            final Random rng = new Random(0xC11F17EL);
            for (final int nEntities : tickSizes) {
                for (int p = 0; p < nPlayers; p++) {
                    final float px = (p % 7) * 671.0f - 2000.0f;
                    final float py = 70.0f + (p % 5) * 4.0f;
                    final float pz = (p / 7) * 671.0f - 2000.0f;
                    refSlab.writePlayer(0, nEntities, p, px, py, pz);
                    cpuSlab.writePlayer(0, nEntities, p, px, py, pz);
                }
                for (int i = 0; i < nEntities; i++) {
                    final int cell = i % nPlayers;
                    final float baseX = (cell % 7) * 671.0f - 2000.0f;
                    final float baseZ = (cell / 7) * 671.0f - 2000.0f;
                    final float x = baseX + (i < 64 ? (i % 4) * 0.25f : (rng.nextFloat() - 0.5f) * 200.0f);
                    final float y = 64.0f + (i < 64 ? 0.0f : (rng.nextFloat() - 0.5f) * 16.0f);
                    final float z = baseZ + (i < 64 ? (i / 4) * 0.25f : (rng.nextFloat() - 0.5f) * 200.0f);
                    int flags = 0;
                    if (i % 10 != 0) {
                        flags |= EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE;
                    }
                    if (i % 4 != 0) {
                        flags |= EntityComputeSlab.FLAG_DESPAWN_ELIGIBLE;
                    }
                    refSlab.writeEntity(0, i, x, y, z, 0.30f, 0.90f, 0.30f, 0.0f, flags);
                    cpuSlab.writeEntity(0, i, x, y, z, 0.30f, 0.90f, 0.30f, 0.0f, flags);
                }

                refSlab.evalJavaReference(0, nEntities, nPlayers, 0, modeFlags);
                assertTrue(cpuSlab.evalCpu(0, nEntities, nPlayers, 0, modeFlags));

                for (int i = 0; i < nEntities; i++) {
                    assertEquals(refSlab.readOutCramCount(0, i), cpuSlab.readOutCramCount(0, i),
                        "Cram mismatch at N=" + nEntities + " idx=" + i);
                    assertEquals(refSlab.readOutPushDx(0, i), cpuSlab.readOutPushDx(0, i), 1e-4f,
                        "pushDx mismatch at N=" + nEntities + " idx=" + i);
                    assertEquals(refSlab.readOutPushDz(0, i), cpuSlab.readOutPushDz(0, i), 1e-4f,
                        "pushDz mismatch at N=" + nEntities + " idx=" + i);
                    assertEquals(refSlab.readOutNearestPlayerIdx(0, i), cpuSlab.readOutNearestPlayerIdx(0, i),
                        "npIdx mismatch at N=" + nEntities + " idx=" + i);
                    final float expD2 = refSlab.readOutNearestPlayerDist2(0, i);
                    final float actD2 = cpuSlab.readOutNearestPlayerDist2(0, i);
                    if (i % 4 == 0) {
                        assertEquals(-1, cpuSlab.readOutNearestPlayerIdx(0, i), "Non-mob entity must skip K3 under MODE_K3_FILTER_MOBS");
                        assertEquals(Float.MAX_VALUE, actD2, "Non-mob entity must retain Float.MAX_VALUE sentinel");
                    } else {
                        assertEquals(expD2, actD2, Math.max(1e-2f, Math.abs(expD2) * 1e-5f),
                            "K3 dist2 mismatch at N=" + nEntities + " idx=" + i);
                    }
                }
            }
        }
        final long liveAfter = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.liveAllocatedBytes();
        assertTrue(
            liveAfter <= liveBefore,
            "Closing CPU EntityComputeSlabs must release all NativeOffHeapAllocator blocks (S-002): before="
                + liveBefore + ", after=" + liveAfter
        );
    }
}
