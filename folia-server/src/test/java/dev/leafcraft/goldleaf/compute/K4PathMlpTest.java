package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 unit and hardware-parity tests for Tier-2 Hybrid {@code K4} ({@code INT8} MLP +
 * {@code A*} stuck-fallback) pathfinding ({@code goldleaf-ADR-035} §2.4, §2.6).
 *
 * @governedBy goldleaf-ADR-035, goldleaf-ADR-008, goldleaf-ADR-028, goldleaf-ADR-029
 * @trace F-001, S-001, S-002, S-004, S-005
 */
public final class K4PathMlpTest {

    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @Test
    void bundledModelBitExactParityAcrossPythonJavaC11AndOpenCl() throws IOException {
        final byte[] raw = K4PathMlpModel.readBundledRawBytes();
        final K4PathMlpModel.ReferenceSamples ref = K4PathMlpModel.readReferenceSamples(raw);
        assertNotNull(ref, "Bundled k4_model_small.bin should include Python reference samples");
        assertTrue(ref.n() >= 100, "Expected at least 100 reference samples, got " + ref.n());

        try (K4PathMlpModel model = K4PathMlpModel.fromBytes(raw, "test-bundled")) {
            assertEquals(32, model.dIn());
            assertEquals(64, model.h1());
            assertEquals(32, model.h2());
            assertEquals(16, model.dOut());

            final int n = ref.n();
            final int[] javaLogits = new int[n * model.dOut()];
            final int[] javaPacked = new int[n];
            model.evalJava(ref.xIn(), n, javaLogits, javaPacked);
            assertArrayEquals(ref.refLogits(), javaLogits, "Java INT8 forward pass must match Python bit-for-bit");

            if (GoldLeafNativeBridge.isAvailable()) {
                try (Arena arena = Arena.ofConfined()) {
                    final MemorySegment xSeg = arena.allocate((long) ref.xIn().length, 32L);
                    MemorySegment.copy(ref.xIn(), 0, xSeg, ValueLayout.JAVA_BYTE, 0L, ref.xIn().length);
                    final MemorySegment outLogitsSeg = arena.allocate((long) javaLogits.length * 4L, 32L);
                    final MemorySegment outPackedSeg = arena.allocate((long) n * 4L, 32L);

                    assertTrue(model.evalNativeC11(xSeg, outLogitsSeg, outPackedSeg, n), "C11 K4 eval should succeed");
                    final int[] cLogits = new int[javaLogits.length];
                    final int[] cPacked = new int[n];
                    for (int i = 0; i < cLogits.length; i++) {
                        cLogits[i] = outLogitsSeg.get(INT_LE, (long) i * 4L);
                    }
                    for (int i = 0; i < n; i++) {
                        cPacked[i] = outPackedSeg.get(INT_LE, (long) i * 4L);
                    }
                    assertArrayEquals(ref.refLogits(), cLogits, "C11 INT8 logits must match Python bit-for-bit");
                    assertArrayEquals(javaPacked, cPacked, "C11 packed actions must match Java bit-for-bit");
                }
            }

            if (GoldLeafOpenClBridge.initialize() > 0) {
                final int[] gpuLogits = new int[n * model.dOut()];
                assertTrue(model.evalGpuOpenCl(ref.xIn(), n, false, gpuLogits), "OpenCL K4 logit eval should succeed");
                assertArrayEquals(ref.refLogits(), gpuLogits, "OpenCL GPU INT8 logits must match Python bit-for-bit");

                final int[] gpuPacked = new int[n];
                assertTrue(model.evalGpuOpenCl(ref.xIn(), n, true, gpuPacked), "OpenCL K4 packed eval should succeed");
                assertArrayEquals(javaPacked, gpuPacked, "OpenCL GPU packed actions must match Java bit-for-bit");
            }
        }
    }

    @Test
    void rejectsCorruptOrTruncatedWeightFilesFailClosed() {
        assertThrows(IOException.class, () -> K4PathMlpModel.fromBytes(new byte[16], "short"));
        final byte[] badMagic = new byte[64];
        System.arraycopy("BADMAGIC".getBytes(StandardCharsets.US_ASCII), 0, badMagic, 0, 8);
        assertThrows(IOException.class, () -> K4PathMlpModel.fromBytes(badMagic, "bad-magic"));

        final byte[] truncated = new byte[48];
        System.arraycopy(K4PathMlpModel.MAGIC.getBytes(StandardCharsets.US_ASCII), 0, truncated, 0, 8);
        truncated[8] = 32;  // dIn = 32
        truncated[12] = 64; // h1 = 64
        truncated[16] = 32; // h2 = 32
        truncated[20] = 16; // dOut = 16
        assertThrows(IOException.class, () -> K4PathMlpModel.fromBytes(truncated, "truncated"));
    }

    @Test
    void validateStepActionEnforcesS001WalkabilityAndDiagonalCornerClearance() {
        final byte[] flat = new byte[9]; // all dy = 0 (walkable)
        assertEquals(0, K4PathPlanner.validateStepAction(5, flat, 10, 10, 9, 10)); // +X allowed
        assertEquals(Integer.MIN_VALUE, K4PathPlanner.validateStepAction(4, flat, 10, 10, 9, 10)); // STAY rejected
        assertEquals(Integer.MIN_VALUE, K4PathPlanner.validateStepAction(3, flat, 10, 10, 9, 10)); // backtrack rejected

        // Diagonal (+1, +1) = idx 8 requires cardinal corners idx 5 (+1,0) and idx 7 (0,+1) clear
        assertEquals(0, K4PathPlanner.validateStepAction(8, flat, 10, 10, 9, 10));
        final byte[] cornerBlocked = flat.clone();
        cornerBlocked[5] = (byte) -128; // block (+1, 0)
        assertEquals(Integer.MIN_VALUE, K4PathPlanner.validateStepAction(8, cornerBlocked, 10, 10, 9, 10));

        // Steep drop (-2) or blocked (-128) rejected
        final byte[] steep = flat.clone();
        steep[1] = -2;
        assertEquals(Integer.MIN_VALUE, K4PathPlanner.validateStepAction(1, steep, 10, 10, 9, 10));
        steep[1] = 1; // 1-block step-up allowed
        assertEquals(1, K4PathPlanner.validateStepAction(1, steep, 10, 10, 9, 10));
    }

    @Test
    void softOverflowHysteresisEnablesK4BeforeTier3DabThrottling() {
        final EntityOverflowGovernor gov = new EntityOverflowGovernor();
        assertEquals(EntityOverflowGovernor.State.NORMAL, gov.state());

        // Enter SOFT_OVERFLOW at 35 ms (< 42 ms HARD_OVERFLOW)
        assertEquals(
            EntityOverflowGovernor.State.SOFT_OVERFLOW,
            gov.recordTickDurationMs(37.0D, 35.0D, 30.0D, 42.0D, 36.0D, 48.0D)
        );
        // SOFT_OVERFLOW must NOT engage Tier 3 DAB throttling (interval stays 1)
        assertEquals(1, EntityOverflowGovernor.computeTickInterval(gov.state(), 64.0f * 64.0f, 16, 8));

        // Stay in SOFT_OVERFLOW inside hysteresis band [30, 35)
        for (int i = 0; i < 12; i++) {
            gov.recordTickDurationMs(32.0D, 35.0D, 30.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.SOFT_OVERFLOW, gov.state());

        // Escalate to HARD_OVERFLOW when ticks hit 45 ms
        for (int i = 0; i < 30; i++) {
            gov.recordTickDurationMs(45.0D, 35.0D, 30.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.HARD_OVERFLOW, gov.state());
        assertTrue(EntityOverflowGovernor.computeTickInterval(gov.state(), 64.0f * 64.0f, 16, 8) >= 2);

        // Cool down to 25 ms -> drops through SOFT_OVERFLOW back to NORMAL
        for (int i = 0; i < 40; i++) {
            gov.recordTickDurationMs(25.0D, 35.0D, 30.0D, 42.0D, 36.0D, 48.0D);
        }
        assertEquals(EntityOverflowGovernor.State.NORMAL, gov.state());
    }

    @Test
    void acquirePoiNegativeCacheEnforcesTtlSectionIsolationAndProximityBypass() {
        final AcquirePoiReachabilityCache cache = new AcquirePoiReachabilityCache();
        final net.minecraft.core.BlockPos mobA = new net.minecraft.core.BlockPos(4, 100, 4);
        final net.minecraft.core.BlockPos mobB = new net.minecraft.core.BlockPos(6, 100, 6); // same 4x4x4 cell (1, 25, 1)
        final net.minecraft.core.BlockPos mobOtherCellSameSection = new net.minecraft.core.BlockPos(12, 100, 12); // different 4x4x4 cell
        final net.minecraft.core.BlockPos mobOtherSection = new net.minecraft.core.BlockPos(20, 100, 4); // section (1, 6, 0)
        final net.minecraft.core.BlockPos farPoi = new net.minecraft.core.BlockPos(30, 100, 30);
        final net.minecraft.core.BlockPos nearPoi = new net.minecraft.core.BlockPos(8, 100, 4); // distSq = 16 <= 36

        // Distant POI cached for same 4x4x4 cell, isolated from other cells/sections, expires after jittered TTL (+/-25%)
        cache.recordUnreachableWithTtl(mobA, farPoi, 1000L, 80);
        assertTrue(cache.isNegativelyCachedUnchecked(mobA, farPoi, 1000L));
        assertTrue(cache.isNegativelyCachedUnchecked(mobB, farPoi, 1059L));
        assertEquals(false, cache.isNegativelyCachedUnchecked(mobOtherCellSameSection, farPoi, 1010L));
        assertEquals(false, cache.isNegativelyCachedUnchecked(mobB, farPoi, 1101L));
        assertEquals(false, cache.isNegativelyCachedUnchecked(mobOtherSection, farPoi, 1010L));

        // Proximity bypass (<= 6 blocks) protects 1x1 trading halls and iron farms
        cache.recordUnreachableWithTtl(mobA, nearPoi, 1000L, 80);
        assertEquals(false, cache.isNegativelyCachedUnchecked(mobA, nearPoi, 1001L));

        // Multi-target nearest selection picks the closest candidate
        final net.minecraft.core.BlockPos midPoi = new net.minecraft.core.BlockPos(10, 100, 10);
        final net.minecraft.core.BlockPos chosen = K4PathPlanner.selectNearestTarget(
            mobA,
            java.util.Set.of(farPoi, midPoi, nearPoi)
        );
        assertEquals(nearPoi, chosen);
    }
}
