package dev.leafcraft.goldleaf.nativeaccel;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.network.LcaAntiXrayFastPath;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaNativeCodecSpi;
import io.github.dailystruggle.anvil.audit.LcauNativeCodecSpi;
import io.github.dailystruggle.anvil.pitr.LcpNativeCodecSpi;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential parity, ABI handshake, ISA override, kill-switch, slab-pool lifecycle, and config
 * bounds tests for {@link GoldLeafNativeBridge} ({@code goldleaf-ADR-028}).
 */
class GoldLeafNativeBridgeTest {

    @AfterEach
    void restoreDefaults() {
        System.clearProperty("goldleaf.native.disable");
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg != null && cfg.nativeAccel != null) {
            cfg.nativeAccel.enabled = true;
            cfg.nativeAccel.antiXray = true;
            cfg.nativeAccel.lcaCodec = true;
            cfg.nativeAccel.pitrCodec = true;
            cfg.nativeAccel.auditCodec = true;
        }
        GoldLeafNativeBridge.clearThreadLocalScratch();
        if (GoldLeafNativeBridge.isAvailable()) {
            GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
        }
    }

    @Test
    void testLibraryLoadsWithExpectedAbiAndServiceLoaderSpi() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native.so must load on Linux test runner");
        assertEquals(GoldLeafNativeBridge.EXPECTED_ABI_VERSION, GoldLeafNativeBridge.abiVersion());
        final int activeIsa = GoldLeafNativeBridge.activeIsa();
        assertTrue(
            activeIsa == GoldLeafNativeBridge.ISA_SCALAR
                || activeIsa == GoldLeafNativeBridge.ISA_AVX2
                || activeIsa == GoldLeafNativeBridge.ISA_NEON
                || activeIsa == GoldLeafNativeBridge.ISA_NEON_DOTPROD
                || activeIsa == GoldLeafNativeBridge.ISA_AVX512
                || activeIsa == GoldLeafNativeBridge.ISA_AVX512_VNNI,
            "Unexpected active ISA: " + activeIsa
        );
        assertFalse(GoldLeafNativeBridge.isaDisplayName(activeIsa).startsWith("UNKNOWN"));
        assertEquals("AVX-512", GoldLeafNativeBridge.isaDisplayName(GoldLeafNativeBridge.ISA_AVX512));
        assertEquals("AVX-512+VNNI", GoldLeafNativeBridge.isaDisplayName(GoldLeafNativeBridge.ISA_AVX512_VNNI));
        final String arch = NativeLibraryFallbackCompiler.normalizeArch(System.getProperty("os.arch", ""));
        if ("x86_64".equals(arch)) {
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_NEON));
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_NEON_DOTPROD));
            if (activeIsa < GoldLeafNativeBridge.ISA_AVX512) {
                assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AVX512));
            }
            if (activeIsa < GoldLeafNativeBridge.ISA_AVX512_VNNI) {
                assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AVX512_VNNI));
            }
        } else if ("aarch64".equals(arch)) {
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AVX2));
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AVX512));
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AVX512_VNNI));
        }
        assertNotNull(LcaNativeCodecSpi.active(), "GoldLeafLcaNativeCodecProvider must be discovered via ServiceLoader");
        assertNotNull(LcauNativeCodecSpi.active(), "GoldLeafLcauNativeCodecProvider must be discovered via ServiceLoader");
        assertNotNull(LcpNativeCodecSpi.active(), "GoldLeafLcpNativeCodecProvider must be discovered via ServiceLoader");
    }

    @Test
    void testKillSwitchAndConfigFlagsDisableNativeCleanly() {
        System.setProperty("goldleaf.native.disable", "true");
        assertFalse(GoldLeafNativeBridge.isAvailable());
        assertFalse(GoldLeafNativeBridge.isAntiXrayEnabled());
        assertFalse(GoldLeafNativeBridge.isLcaCodecEnabled());
        assertFalse(GoldLeafNativeBridge.isPitrCodecEnabled());
        assertFalse(GoldLeafNativeBridge.isAuditCodecEnabled());
        assertNull(LcaNativeCodecSpi.active());
        assertNull(LcauNativeCodecSpi.active());
        assertNull(LcpNativeCodecSpi.active());

        System.clearProperty("goldleaf.native.disable");
        assertTrue(GoldLeafNativeBridge.isAvailable());

        GoldLeafConfig.get().nativeAccel.antiXray = false;
        assertFalse(GoldLeafNativeBridge.isAntiXrayEnabled());
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled());
        assertTrue(GoldLeafNativeBridge.isPitrCodecEnabled());
        assertTrue(GoldLeafNativeBridge.isAuditCodecEnabled());

        GoldLeafConfig.get().nativeAccel.pitrCodec = false;
        assertFalse(GoldLeafNativeBridge.isPitrCodecEnabled());
        assertNull(LcpNativeCodecSpi.active());
        assertNotNull(LcauNativeCodecSpi.active());

        GoldLeafConfig.get().nativeAccel.auditCodec = false;
        assertFalse(GoldLeafNativeBridge.isAuditCodecEnabled());
        assertNull(LcauNativeCodecSpi.active());
    }

    @Test
    void testConfigValidationRejectsOutOfRangeSlabCap() {
        final GoldLeafConfig tooLow = GoldLeafConfig.defaults();
        tooLow.nativeAccel.offheapSlabMaxMb = 3;
        assertThrows(ConfigurateException.class, tooLow::validate);

        final GoldLeafConfig tooHigh = GoldLeafConfig.defaults();
        tooHigh.nativeAccel.offheapSlabMaxMb = 513;
        assertThrows(ConfigurateException.class, tooHigh::validate);
    }

    @Test
    void testAntiXrayBitExactParityAcrossJavaScalarAndAvx2() {
        final Random rng = new Random(0x20261128L);
        final int[] src = new int[LcaAntiXrayFastPath.SECTION_BLOCKS];
        final boolean[] hiddenOreMask = new boolean[32];
        final boolean[] opaqueMask = new boolean[32];
        hiddenOreMask[3] = true;
        hiddenOreMask[7] = true;
        for (int i = 1; i < 20; i++) {
            opaqueMask[i] = true;
        }
        final int[] replMode2 = {3, 7, 11, 13, 17};

        for (int trial = 0; trial < 8; trial++) {
            for (int i = 0; i < src.length; i++) {
                src[i] = rng.nextInt(10) == 0 ? 0 : (1 + rng.nextInt(19));
            }
            final boolean boundaryOpaque = (trial & 1) == 1;

            // Pure Java reference
            GoldLeafConfig.get().nativeAccel.antiXray = false;
            final long javaOctree = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(src, 0);
            final int[] javaOut1 = new int[4096];
            final int[] javaOut2 = new int[4096];
            final LcaAntiXrayFastPath.ObfuscationStats javaStats1 = LcaAntiXrayFastPath.obfuscateEngineMode1(
                src, javaOut1, javaOctree, hiddenOreMask, opaqueMask, 1, boundaryOpaque
            );
            final LcaAntiXrayFastPath.ObfuscationStats javaStats2 = LcaAntiXrayFastPath.obfuscateEngineMode2(
                src, javaOut2, javaOctree, opaqueMask, replMode2, boundaryOpaque
            );

            // Native scalar & auto (AVX2 on AVX2 hosts)
            GoldLeafConfig.get().nativeAccel.antiXray = true;
            for (final int isa : new int[]{GoldLeafNativeBridge.ISA_SCALAR, GoldLeafNativeBridge.ISA_AUTO}) {
                GoldLeafNativeBridge.setIsaOverride(isa);
                final long nativeOctree = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(src, 0);
                assertEquals(javaOctree, nativeOctree, "octree mismatch for isa=" + isa);

                final int[] nativeOut1 = new int[4096];
                final LcaAntiXrayFastPath.ObfuscationStats nativeStats1 = LcaAntiXrayFastPath.obfuscateEngineMode1(
                    src, nativeOut1, nativeOctree, hiddenOreMask, opaqueMask, 1, boundaryOpaque
                );
                assertEquals(javaStats1, nativeStats1, "mode1 stats mismatch for isa=" + isa);
                assertArrayEquals(javaOut1, nativeOut1, "mode1 output mismatch for isa=" + isa);

                final int[] nativeOut2 = new int[4096];
                final LcaAntiXrayFastPath.ObfuscationStats nativeStats2 = LcaAntiXrayFastPath.obfuscateEngineMode2(
                    src, nativeOut2, nativeOctree, opaqueMask, replMode2, boundaryOpaque
                );
                assertEquals(javaStats2, nativeStats2, "mode2 stats mismatch for isa=" + isa);
                assertArrayEquals(javaOut2, nativeOut2, "mode2 output mismatch for isa=" + isa);
            }
        }
    }

    @Test
    void testLcaFlatBitpackEncodeAndUnpackBitExactParity() {
        final Random rng = new Random(0xA11CE55L);
        final int[][] cases = {
            {4, 2}, {4, 4}, {4, 6}, {4, 16},
            {5, 20}, {6, 40}, {7, 90}, {8, 200}
        };
        for (final int[] tc : cases) {
            final int storageBits = tc[0];
            final int palLen = tc[1];
            final int[] palette = new int[palLen];
            for (int i = 0; i < palLen; i++) {
                palette[i] = i;
            }
            final int entriesPerLong = 64 / storageBits;
            final int longs = (4096 + entriesPerLong - 1) / entriesPerLong;
            final long[] raw = new long[longs];
            for (int i = 0; i < 4096; i++) {
                final int val = rng.nextInt(palLen);
                final int w = i / entriesPerLong;
                final int shift = (i % entriesPerLong) * storageBits;
                raw[w] |= ((long) val) << shift;
            }

            // Pure Java reference
            GoldLeafConfig.get().nativeAccel.lcaCodec = false;
            final byte[] javaEncoded = LcaBlockSection.encodeFlatBitpackFromSimpleBitStorage(palette, storageBits, raw);
            assertNotNull(javaEncoded);

            // Native scalar & auto (AVX2)
            GoldLeafConfig.get().nativeAccel.lcaCodec = true;
            for (final int isa : new int[]{GoldLeafNativeBridge.ISA_SCALAR, GoldLeafNativeBridge.ISA_AUTO}) {
                GoldLeafNativeBridge.setIsaOverride(isa);
                final byte[] nativeEncoded = LcaBlockSection.encodeFlatBitpackFromSimpleBitStorage(palette, storageBits, raw);
                assertArrayEquals(
                    javaEncoded, nativeEncoded,
                    "LCA flat-bitpack mismatch for storageBits=" + storageBits + " palLen=" + palLen + " isa=" + isa
                );
            }
        }
    }

    @Test
    void testOffHeapSlabPoolCapRecycleAndDeterministicClose() {
        try (NativeOffHeapSlabPool pool = new NativeOffHeapSlabPool(8192L, 4096L)) {
            final NativeOffHeapSlabPool.Slab s1 = pool.tryAcquire(2048L);
            final NativeOffHeapSlabPool.Slab s2 = pool.tryAcquire(4096L);
            assertNotNull(s1);
            assertNotNull(s2);
            assertEquals(8192L, pool.allocatedBytes());

            // Cap reached -> must return null rather than growing unboundedly (S-002)
            assertNull(pool.tryAcquire(64L));
            // Oversized request -> must return null
            assertNull(pool.tryAcquire(4097L));

            final MemorySegment seg = s1.segment();
            seg.set(ValueLayout.JAVA_INT, 0L, 0xCAFEBABE);
            assertEquals(0xCAFEBABE, seg.get(ValueLayout.JAVA_INT, 0L));

            s1.close();
            final NativeOffHeapSlabPool.Slab recycled = pool.tryAcquire(1024L);
            assertNotNull(recycled);
            assertEquals(8192L, pool.allocatedBytes());
            recycled.close();
            s2.close();
        }
    }

    @Test
    void testNativeOreVeinRasterizeBatchParityAndOverflow() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be loaded for ore rasterizer test");
        final int veinCount = 2;
        final java.nio.ByteBuffer metaBuf = java.nio.ByteBuffer.allocateDirect(veinCount * 4 * Integer.BYTES).order(java.nio.ByteOrder.nativeOrder());
        final java.nio.IntBuffer meta = metaBuf.asIntBuffer();
        meta.put(new int[]{
            10, 20, 10, 17 | (10 << 8) | (10 << 16),
            14, -24, 18, 9 | (6 << 8) | (6 << 16)
        });
        final java.nio.ByteBuffer relBuf = java.nio.ByteBuffer.allocateDirect(veinCount * 6 * Float.BYTES).order(java.nio.ByteOrder.nativeOrder());
        final java.nio.FloatBuffer rel = relBuf.asFloatBuffer();
        rel.put(new float[]{
            2.0f, 7.0f, 2.0f, 6.0f, 2.0f, 7.0f,
            1.0f, 4.0f, 1.0f, 4.0f, 1.0f, 4.0f
        });
        final java.nio.ByteBuffer seedsBuf = java.nio.ByteBuffer.allocateDirect(veinCount * 2 * Long.BYTES).order(java.nio.ByteOrder.nativeOrder());
        final java.nio.LongBuffer seeds = seedsBuf.asLongBuffer();
        seeds.put(new long[]{
            0x123456789ABCDEF0L, 0x0FEDCBA987654321L,
            0xCAFEBABE1337BEEFL, 0xDEADBEEF42424242L
        });
        final java.nio.ByteBuffer slicesBuf = java.nio.ByteBuffer.allocateDirect(veinCount * 2 * Integer.BYTES).order(java.nio.ByteOrder.nativeOrder());
        final java.nio.IntBuffer slices = slicesBuf.asIntBuffer();
        final java.nio.ByteBuffer voxelsBuf = java.nio.ByteBuffer.allocateDirect(4096 * Integer.BYTES).order(java.nio.ByteOrder.nativeOrder());
        final java.nio.IntBuffer voxels = voxelsBuf.asIntBuffer();
        final java.nio.ByteBuffer totalBuf = java.nio.ByteBuffer.allocateDirect(Integer.BYTES).order(java.nio.ByteOrder.nativeOrder());
        final java.nio.IntBuffer total = totalBuf.asIntBuffer();

        assertTrue(GoldLeafNativeBridge.oreRasterizeVeinsBatch(
            MemorySegment.ofBuffer(metaBuf),
            MemorySegment.ofBuffer(relBuf),
            MemorySegment.ofBuffer(seedsBuf),
            veinCount,
            0, 0, -64, 319,
            MemorySegment.ofBuffer(slicesBuf),
            MemorySegment.ofBuffer(voxelsBuf),
            4096,
            MemorySegment.ofBuffer(totalBuf)
        ));
        final int totalVoxels = total.get(0);
        assertTrue(totalVoxels > 0, "expected rasterized ore voxels");
        assertEquals(0, slices.get(0));
        assertTrue(slices.get(1) > 0);
        assertEquals(slices.get(1), slices.get(2));
        assertTrue(slices.get(3) > 0);
        assertEquals(slices.get(1) + slices.get(3), totalVoxels);
        for (int i = 0; i < totalVoxels; i++) {
            final int p = voxels.get(i);
            final int rx = p & 63;
            final int rz = (p >>> 6) & 63;
            final int ry = (p >>> 12) & 511;
            assertTrue(rx >= 0 && rx < 48, "rx out of 3x3 region bounds: " + rx);
            assertTrue(rz >= 0 && rz < 48, "rz out of 3x3 region bounds: " + rz);
            assertTrue(ry >= 0 && ry <= 383, "ry out of build bounds: " + ry);
        }

        // Tight output buffer must fail closed per-vein with slice count == -1
        assertTrue(GoldLeafNativeBridge.oreRasterizeVeinsBatch(
            MemorySegment.ofBuffer(metaBuf),
            MemorySegment.ofBuffer(relBuf),
            MemorySegment.ofBuffer(seedsBuf),
            veinCount,
            0, 0, -64, 319,
            MemorySegment.ofBuffer(slicesBuf),
            MemorySegment.ofBuffer(voxelsBuf),
            4,
            MemorySegment.ofBuffer(totalBuf)
        ));
        assertEquals(-1, slices.get(1), "overflowed vein must report -1 for fail-closed fallback");
    }

    @Test
    void testNativeCpuLightParityAndBottomLeak() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be loaded for native light test");
        final int secs = 3;
        final int H = secs * 16;
        final byte[] voxelInfo = new byte[secs * 4096];
        // Section 0: solid opaque floor at y=0..7, cave air y=8..15
        for (int y = 0; y < 8; y++) {
            Arrays.fill(voxelInfo, y * 256, (y + 1) * 256, (byte) 15);
        }
        // Section 1: overhang roof at y=24 with a 4x4 skylight hole, translucent water (op=2) at y=16..18
        Arrays.fill(voxelInfo, 24 * 256, 25 * 256, (byte) 15);
        for (int z = 6; z < 10; z++) {
            for (int x = 6; x < 10; x++) {
                voxelInfo[(24 << 8) | (z << 4) | x] = 0;
            }
        }
        for (int y = 16; y <= 18; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    voxelInfo[(y << 8) | (z << 4) | x] = 2;
                }
            }
        }
        // Place torch (em=14) in the cave at (3, 10, 3) and glowstone (em=15, op=15) at (12, 12, 12)
        voxelInfo[(10 << 8) | (3 << 4) | 3] = (byte) (14 << 4);
        voxelInfo[(12 << 8) | (12 << 4) | 12] = (byte) ((15 << 4) | 15);

        final io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight nativeLight =
            dev.leafcraft.goldleaf.worldgen.NativeCpuLightEngine.computePacked(voxelInfo, secs, true);
        assertNotNull(nativeLight);
        assertFalse(nativeLight.hasBottomLeak(), "solid floor at y=0 must prevent bottom leak");

        // Pure-Java exact fixed-point reference
        final int[] skyRef = new int[secs * 4096];
        final int[] blkRef = new int[secs * 4096];
        for (int col = 0; col < 256; col++) {
            boolean open = true;
            for (int y = H - 1; y >= 0; y--) {
                final int idx = (y << 8) | col;
                final int info = voxelInfo[idx] & 0xFF;
                final int op = info & 15;
                final int em = info >>> 4;
                if (open) {
                    if (op == 0) {
                        skyRef[idx] = 15;
                    } else {
                        open = false;
                    }
                }
                blkRef[idx] = em;
            }
        }
        for (int iter = 0; iter < 32; iter++) {
            boolean changed = false;
            for (int y = H - 1; y >= 0; y--) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final int idx = (y << 8) | (z << 4) | x;
                        final int op = voxelInfo[idx] & 15;
                        if (op >= 15) continue;
                        final int atten = Math.max(1, op);
                        int ms = (y == H - 1) ? 15 : skyRef[idx + 256];
                        int mb = (y == H - 1) ? 0 : blkRef[idx + 256];
                        if (y > 0) { ms = Math.max(ms, skyRef[idx - 256]); mb = Math.max(mb, blkRef[idx - 256]); }
                        if (x > 0) { ms = Math.max(ms, skyRef[idx - 1]); mb = Math.max(mb, blkRef[idx - 1]); }
                        if (x < 15) { ms = Math.max(ms, skyRef[idx + 1]); mb = Math.max(mb, blkRef[idx + 1]); }
                        if (z > 0) { ms = Math.max(ms, skyRef[idx - 16]); mb = Math.max(mb, blkRef[idx - 16]); }
                        if (z < 15) { ms = Math.max(ms, skyRef[idx + 16]); mb = Math.max(mb, blkRef[idx + 16]); }
                        if (ms - atten > skyRef[idx]) { skyRef[idx] = ms - atten; changed = true; }
                        if (mb - atten > blkRef[idx]) { blkRef[idx] = mb - atten; changed = true; }
                    }
                }
            }
            if (!changed) break;
        }
        for (int s = 0; s < secs; s++) {
            for (int ly = 0; ly < 16; ly++) {
                for (int pair = 0; pair < 128; pair++) {
                    final int idx0 = ((s * 16 + ly) << 8) | (pair << 1);
                    final int expSky = (skyRef[idx0 + 1] << 4) | skyRef[idx0];
                    final int expBlk = (blkRef[idx0 + 1] << 4) | blkRef[idx0];
                    final int off = s * 2048 + (ly << 7) + pair;
                    assertEquals(expSky, nativeLight.skyNibbles()[off] & 0xFF, "sky mismatch at s=" + s + " ly=" + ly + " pair=" + pair);
                    assertEquals(expBlk, nativeLight.blkNibbles()[off] & 0xFF, "blk mismatch at s=" + s + " ly=" + ly + " pair=" + pair);
                }
            }
        }

        // Open a hole down to y=0 -> must flag bottom leak
        for (int y = 0; y < H; y++) {
            voxelInfo[(y << 8) | (7 << 4) | 7] = 0;
        }
        final io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight leakLight =
            dev.leafcraft.goldleaf.worldgen.NativeCpuLightEngine.computePacked(voxelInfo, secs, false);
        assertNotNull(leakLight);
        assertTrue(leakLight.hasBottomLeak(), "sky column reaching y=0 must flag bottom leak");
    }

    @Test
    void testNativeLcaDeltaRoaringUnpackParity() {
        assertTrue(GoldLeafNativeBridge.isLcaCodecEnabled(), "LCA native codec must be enabled");
        final Random rng = new Random(0xBEEF1337L);

        // Pattern 1: sparse singletons + runs + two-runs + delta arrays (partial octreeMask64)
        final int[] sparse = new int[4096];
        Arrays.fill(sparse, 10);
        sparse[5] = 20;
        for (int i = 100; i < 118; i++) sparse[i] = 30;
        for (int i = 300; i < 305; i++) sparse[i] = 40;
        for (int i = 320; i < 326; i++) sparse[i] = 40;
        for (int i = 0; i < 40; i++) sparse[1024 + i * 7] = 50;

        // Pattern 2: layered terrain with dense bitmaps & runs across full section
        final int[] layered = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int idx = (y << 8) | (z << 4) | x;
                    if (y < 6) {
                        layered[idx] = 100;
                    } else if (y < 10) {
                        layered[idx] = ((x + z) % 3 == 0) ? 101 : 102;
                    } else if (y == 10) {
                        layered[idx] = 103;
                    } else {
                        layered[idx] = (rng.nextInt(19) == 0) ? 104 : 105;
                    }
                }
            }
        }

        for (final int[] pattern : new int[][]{sparse, layered}) {
            final LcaBlockSection section = LcaBlockSection.encodeFromRuntimeVoxels(pattern);
            assertNotNull(section);

            GoldLeafConfig.get().nativeAccel.lcaCodec = false;
            final int[] javaOut = new int[4096];
            section.materializeOrdinals(javaOut);

            GoldLeafConfig.get().nativeAccel.lcaCodec = true;
            final int[] nativeOut = new int[4096];
            section.materializeOrdinals(nativeOut);

            assertArrayEquals(javaOut, nativeOut, "Native DELTA_ROARING unpack must match Java bit-for-bit");
        }
    }

    @Test
    void testAvx2Mode1Mode2AndFlatBitpackParity() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native.so must be available");
        final Random rng = new Random(0xA1B2C3D4L);

        // Anti-Xray Mode 1 & Mode 2 (Java vs Native Scalar vs Native AVX2, pow2 & non-pow2 replacements)
        final int[] src = new int[4096];
        final boolean[] opaque = new boolean[19];
        final boolean[] hidden = new boolean[19];
        opaque[1] = true; opaque[2] = true; opaque[17] = true; opaque[18] = true;
        hidden[17] = true; hidden[18] = true;
        for (int i = 0; i < 4096; i++) {
            final int r = rng.nextInt(100);
            if (r < 14) src[i] = 0;
            else if (r < 20) src[i] = (r & 1) == 0 ? 17 : 18;
            else src[i] = (r & 1) == 0 ? 1 : 2;
        }
        final long octree = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(src, 0);
        final int[] replPow2 = new int[] { 1, 2, 17, 18 };
        final int[] replNonPow2 = new int[] { 1, 17, 18 };

        try {
            for (final boolean bound : new boolean[] { false, true }) {
                GoldLeafConfig.get().nativeAccel.antiXray = false;
                final int[] m1Java = new int[4096];
                final var m1JavaSt = LcaAntiXrayFastPath.obfuscateEngineMode1(src, m1Java, octree, hidden, opaque, 1, bound);
                final int[] m2pJava = new int[4096];
                final var m2pJavaSt = LcaAntiXrayFastPath.obfuscateEngineMode2(src, m2pJava, octree, opaque, replPow2, bound);
                final int[] m2nJava = new int[4096];
                final var m2nJavaSt = LcaAntiXrayFastPath.obfuscateEngineMode2(src, m2nJava, octree, opaque, replNonPow2, bound);

                GoldLeafConfig.get().nativeAccel.antiXray = true;
                for (final int isa : new int[] { GoldLeafNativeBridge.ISA_SCALAR, GoldLeafNativeBridge.ISA_AVX2 }) {
                    if (isa == GoldLeafNativeBridge.ISA_AVX2 && GoldLeafNativeBridge.setIsaOverride(isa) < 0) {
                        continue;
                    }
                    GoldLeafNativeBridge.setIsaOverride(isa);
                    final int[] m1Nat = new int[4096];
                    final var m1NatSt = LcaAntiXrayFastPath.obfuscateEngineMode1(src, m1Nat, octree, hidden, opaque, 1, bound);
                    assertArrayEquals(m1Java, m1Nat, "Mode 1 mismatch isa=" + isa + " bound=" + bound);
                    assertEquals(m1JavaSt, m1NatSt, "Mode 1 stats mismatch isa=" + isa + " bound=" + bound);

                    final int[] m2pNat = new int[4096];
                    final var m2pNatSt = LcaAntiXrayFastPath.obfuscateEngineMode2(src, m2pNat, octree, opaque, replPow2, bound);
                    assertArrayEquals(m2pJava, m2pNat, "Mode 2 pow2 mismatch isa=" + isa + " bound=" + bound);
                    assertEquals(m2pJavaSt, m2pNatSt, "Mode 2 pow2 stats mismatch isa=" + isa + " bound=" + bound);

                    final int[] m2nNat = new int[4096];
                    final var m2nNatSt = LcaAntiXrayFastPath.obfuscateEngineMode2(src, m2nNat, octree, opaque, replNonPow2, bound);
                    assertArrayEquals(m2nJava, m2nNat, "Mode 2 non-pow2 mismatch isa=" + isa + " bound=" + bound);
                    assertEquals(m2nJavaSt, m2nNatSt, "Mode 2 non-pow2 stats mismatch isa=" + isa + " bound=" + bound);
                }
            }

            // .lca FLAT_BITPACK encode & unpack across bit widths 4..8 (Java vs Scalar vs AVX2)
            for (final int bits : new int[] { 4, 5, 6, 7, 8 }) {
                final int palLen = Math.min(200, (1 << bits) - 2);
                final int epl = 64 / bits;
                final long[] raw = new long[(4096 + epl - 1) / epl];
                final int[] palIds = new int[palLen];
                for (int p = 0; p < palLen; p++) palIds[p] = p;
                final int[] voxels = new int[4096];
                for (int i = 0; i < 4096; i++) {
                    final int ord = rng.nextInt(palLen);
                    voxels[i] = ord;
                    raw[i / epl] |= ((long) ord) << ((i % epl) * bits);
                }
                GoldLeafConfig.get().nativeAccel.lcaCodec = false;
                final byte[] javaEnc = LcaBlockSection.encodeFlatBitpackFromSimpleBitStorage(palIds, bits, raw);
                final LcaBlockSection sec = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
                assertNotNull(sec);
                final int[] javaUnp = new int[4096];
                sec.materializeOrdinals(javaUnp);

                GoldLeafConfig.get().nativeAccel.lcaCodec = true;
                for (final int isa : new int[] { GoldLeafNativeBridge.ISA_SCALAR, GoldLeafNativeBridge.ISA_AVX2 }) {
                    if (isa == GoldLeafNativeBridge.ISA_AVX2 && GoldLeafNativeBridge.setIsaOverride(isa) < 0) {
                        continue;
                    }
                    GoldLeafNativeBridge.setIsaOverride(isa);
                    final byte[] natEnc = LcaBlockSection.encodeFlatBitpackFromSimpleBitStorage(palIds, bits, raw);
                    assertArrayEquals(javaEnc, natEnc, "FLAT_BITPACK encode mismatch bits=" + bits + " isa=" + isa);
                    final int[] natUnp = new int[4096];
                    sec.materializeOrdinals(natUnp);
                    assertArrayEquals(javaUnp, natUnp, "FLAT_BITPACK unpack mismatch bits=" + bits + " isa=" + isa);
                }
            }
        } finally {
            GoldLeafNativeBridge.setIsaOverride(GoldLeafNativeBridge.ISA_AUTO);
            GoldLeafConfig.get().nativeAccel.antiXray = true;
            GoldLeafConfig.get().nativeAccel.lcaCodec = true;
        }
    }

    @Test
    void testFallbackCacheRejectsPoisonedDigestAndEnforcesOwnerOnlyPermissions() throws Exception {
        final java.nio.file.Path tempRoot = java.nio.file.Files.createTempDirectory("goldleaf-cache-sec-");
        try {
            final java.nio.file.Path cacheRoot = tempRoot.resolve("private-cache");
            final byte[] authentic = "GOLDLEAF-AUTHENTIC-NATIVE-BINARY-PAYLOAD-V1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            final byte[] poisoned = "GOLDLEAF-POISONED!-NATIVE-BINARY-PAYLOAD-V1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(authentic.length, poisoned.length, "Poisoned payload must match exact byte length");

            final java.nio.file.Path extracted = NativeLibraryFallbackCompiler.extractToPrivateCache(cacheRoot, authentic, "libmock.so");
            assertArrayEquals(authentic, java.nio.file.Files.readAllBytes(extracted));
            if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                final var perms = java.nio.file.Files.getPosixFilePermissions(extracted);
                assertFalse(perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
                assertFalse(perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE));
            }

            // Overwrite cached library with same-length poisoned bytes -> extractor must detect SHA-256 mismatch and restore authentic bytes
            java.nio.file.Files.write(extracted, poisoned);
            final java.nio.file.Path revalidated = NativeLibraryFallbackCompiler.extractToPrivateCache(cacheRoot, authentic, "libmock.so");
            assertArrayEquals(authentic, java.nio.file.Files.readAllBytes(revalidated),
                "Same-length poisoned cached library must be rejected by SHA-256 verification (CWE-377/426)");

            // Symlink at cache root must be refused fail-closed and redirected to a safe private directory
            final java.nio.file.Path realTarget = tempRoot.resolve("real-target");
            java.nio.file.Files.createDirectories(realTarget);
            final java.nio.file.Path symlinkRoot = tempRoot.resolve("symlink-cache");
            java.nio.file.Files.createSymbolicLink(symlinkRoot, realTarget);
            final java.nio.file.Path safeFallback = NativeLibraryFallbackCompiler.extractToPrivateCache(symlinkRoot, authentic, "libmock.so");
            assertFalse(safeFallback.startsWith(symlinkRoot), "Symlink cache root must be refused fail-closed");
            assertArrayEquals(authentic, java.nio.file.Files.readAllBytes(safeFallback));
        } finally {
            try (var walk = java.nio.file.Files.walk(tempRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (final java.io.IOException ignored) {
                        // cleanup
                    }
                });
            }
        }
    }

    @Test
    void testUnsatisfiedLinkErrorOnPrebuiltRetriesBundledSourceCompile() throws Throwable {
        final String osName = System.getProperty("os.name", "");
        final String osArch = System.getProperty("os.arch", "");
        if (NativeLibraryFallbackCompiler.resolveHostCompiler(osName) == null) {
            return;
        }
        final java.nio.file.Path tempRoot = java.nio.file.Files.createTempDirectory("goldleaf-ule-fallback-");
        try {
            final java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
            try (var arena = java.lang.foreign.Arena.ofConfined()) {
                final var loaded = NativeLibraryFallbackCompiler.loadWithSourceFallback(
                    "goldleaf_native",
                    GoldLeafNativeBridge.class,
                    osName,
                    osArch,
                    tempRoot,
                    path -> {
                        if (attempts.getAndIncrement() == 0) {
                            throw new UnsatisfiedLinkError("simulated GLIBC_2.38 not found for " + path);
                        }
                        return java.lang.foreign.SymbolLookup.libraryLookup(path, arena);
                    }
                );
                assertNotNull(loaded, "Fallback source compile must recover from prebuilt UnsatisfiedLinkError");
                assertTrue(loaded.compiledFromSource(), "Second attempt must come from bundled C11 source compile");
                assertEquals(2, attempts.get(), "Loader must try prebuilt first and then source-compiled library");
                final var abiFn = java.lang.foreign.Linker.nativeLinker().downcallHandle(
                    loaded.handle().findOrThrow("goldleaf_native_abi_version"),
                    java.lang.foreign.FunctionDescriptor.of(ValueLayout.JAVA_INT)
                );
                assertEquals(GoldLeafNativeBridge.EXPECTED_ABI_VERSION, (int) abiFn.invokeExact());
            }

            // disableSourceFallback=true must fail closed without compiling when prebuilt throws UnsatisfiedLinkError
            System.setProperty("goldleaf.native.disableSourceFallback", "true");
            try {
                final java.util.concurrent.atomic.AtomicInteger disabledAttempts = new java.util.concurrent.atomic.AtomicInteger();
                assertThrows(
                    UnsatisfiedLinkError.class,
                    () -> NativeLibraryFallbackCompiler.loadWithSourceFallback(
                        "goldleaf_native",
                        GoldLeafNativeBridge.class,
                        osName,
                        osArch,
                        tempRoot,
                        path -> {
                            disabledAttempts.incrementAndGet();
                            throw new UnsatisfiedLinkError("simulated incompatible libc");
                        }
                    )
                );
                assertEquals(1, disabledAttempts.get(), "disableSourceFallback must not retry source compile");
            } finally {
                System.clearProperty("goldleaf.native.disableSourceFallback");
            }
        } finally {
            try (var walk = java.nio.file.Files.walk(tempRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (final java.io.IOException ignored) {
                        // cleanup
                    }
                });
            }
        }
    }
}
