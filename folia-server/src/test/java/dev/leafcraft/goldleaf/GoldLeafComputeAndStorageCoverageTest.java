package dev.leafcraft.goldleaf;

import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.K4PathMlpModel;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import dev.leafcraft.goldleaf.storage.ColdChunkSavePolicy;
import dev.leafcraft.goldleaf.worldgen.CompactLcaChunkFrameBuilder;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafComputeAndStorageCoverageTest {

    private static GoldLeafWorkloadArbiter.ArbiterPolicy makePolicy(
        final long quietNanos,
        final int vramSharePct,
        final long maxVram,
        final long p2Nanos,
        final int maxConc,
        final int lendPct,
        final int minEnt,
        final int maxCap,
        final String backend,
        final double ovEnter,
        final double ovExit,
        final double ovEmerg,
        final int ovDist,
        final int ovInt,
        final String k4Mode,
        final double k4Enter,
        final double k4Exit,
        final int k4Horiz,
        final int k4Cool,
        final String k4Weights
    ) {
        return new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, quietNanos, vramSharePct, maxVram, p2Nanos, maxConc, lendPct,
            true, 4, true, 4, true, 4, true, 4, true, 4,
            true, minEnt, maxCap, backend,
            true, ovEnter, ovExit, ovEmerg, ovDist, ovInt,
            true, k4Mode, k4Enter, k4Exit, true, k4Horiz, k4Cool, k4Weights
        );
    }

    @Test
    void arbiterPolicyValidationAndFromConfigBranches() {
        final long qOk = TimeUnit.MILLISECONDS.toNanos(100L);
        final long p2Ok = TimeUnit.MILLISECONDS.toNanos(4L);
        final var valid = makePolicy(qOk, 50, 64L * 1024 * 1024, p2Ok, 2, 20, 16, 1024, null, 40.0, 30.0, 48.0, 16, 8, "unknown", 35.0, 25.0, 4, 40, null);
        assertEquals("auto", valid.entitySlabBackend());
        assertEquals("overflow", valid.entityK4Mode());
        assertEquals("", valid.entityK4WeightsPath());
        assertTrue(valid.maxSteadyStateVramBytes() > 0L);

        assertThrows(IllegalArgumentException.class, () -> makePolicy(1L, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 5, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 95, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 0, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, 1L, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, TimeUnit.MILLISECONDS.toNanos(20L), 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 0, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, -1, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 85, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 0, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 100, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 70000, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", Double.NaN, 30, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 0.5, 0.2, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 40, 48, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 35, 16, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, -1, 8, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 1, "overflow", 35, 25, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 0.5, 0.2, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 35, 4, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 0, 40, ""));
        assertThrows(IllegalArgumentException.class, () -> makePolicy(qOk, 50, 1024, p2Ok, 1, 20, 16, 1024, "auto", 40, 30, 48, 16, 8, "overflow", 35, 25, 4, 5, ""));

        assertNotNull(GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(null));
        assertNotNull(GoldLeafWorkloadArbiter.ArbiterPolicy.fromConfig(null));
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        cfg.entities.fastPathfinding = "always";
        cfg.entities.advanced.backend = "cpu";
        final var fromCfg = GoldLeafWorkloadArbiter.ArbiterPolicy.fromGlobalConfig(cfg);
        assertEquals("cpu", fromCfg.entitySlabBackend());
        assertEquals("always", fromCfg.entityK4Mode());
    }

    @Test
    void computeAndWorldgenRecordsEqualityHashCodeAndToString() {
        final byte[] ord = new byte[4096];
        assertThrows(IllegalArgumentException.class, () -> new LcaSectionPackKernel.SectionInput(new byte[10], new int[]{0, 1}));
        assertThrows(IllegalArgumentException.class, () -> new LcaSectionPackKernel.SectionInput(ord, new int[]{0}));
        final var si1 = new LcaSectionPackKernel.SectionInput(ord, new int[]{0, 1});
        final var si2 = new LcaSectionPackKernel.SectionInput(ord.clone(), new int[]{0, 1});
        assertEquals(si1, si1);
        assertEquals(si1, si2);
        assertEquals(si1.hashCode(), si2.hashCode());
        assertTrue(si1.toString().contains("SectionInput"));
        assertNotEquals(si1, "other");
        final byte[] ord2 = ord.clone();
        ord2[0] = 1;
        assertNotEquals(si1, new LcaSectionPackKernel.SectionInput(ord2, new int[]{0, 1}));
        assertNotEquals(si1, new LcaSectionPackKernel.SectionInput(ord, new int[]{0, 2}));

        final var dh1 = new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 2, 3, 4L, new int[]{1, 2}, -1);
        final var dh2 = new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 2, 3, 4L, new int[]{1, 2}, -1);
        assertEquals(dh1, dh1);
        assertEquals(dh1, dh2);
        assertEquals(dh1.hashCode(), dh2.hashCode());
        assertTrue(dh1.toString().contains("DirectSlotHeader"));
        assertNotEquals(dh1, "other");
        assertNotEquals(dh1, LcaSectionPackKernel.DirectSlotHeader.fallback());
        assertNotEquals(dh1, LcaSectionPackKernel.DirectSlotHeader.uniform(5));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 64, 16, 2, 3, 4L, new int[]{1, 2}, -1));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 32, 32, 2, 3, 4L, new int[]{1, 2}, -1));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 9, 3, 4L, new int[]{1, 2}, -1));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 2, 9, 4L, new int[]{1, 2}, -1));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 2, 3, 9L, new int[]{1, 2}, -1));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 2, 3, 4L, new int[]{1, 9}, -1));
        assertNotEquals(dh1, new LcaSectionPackKernel.DirectSlotHeader(1, 32, 16, 2, 3, 4L, new int[]{1, 2}, 9));

        final ByteBuffer bIn = ByteBuffer.allocate(32);
        final ByteBuffer bOut = ByteBuffer.allocate(32);
        final var pb1 = new LcaSectionPackKernel.PackedBatch(1, bIn, 16, bOut, 16, new int[]{1}, 64);
        final var pb2 = new LcaSectionPackKernel.PackedBatch(1, bIn, 16, bOut, 16, new int[]{1}, 64);
        assertEquals(pb1, pb1);
        assertEquals(pb1, pb2);
        assertEquals(pb1.hashCode(), pb2.hashCode());
        assertTrue(pb1.toString().contains("PackedBatch"));
        assertNotNull(pb1.toDispatchRequest());
        assertNotEquals(pb1, "other");
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(2, bIn, 16, bOut, 16, new int[]{1}, 64));
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(1, ByteBuffer.allocate(32).put(0, (byte) 1), 16, bOut, 16, new int[]{1}, 64));
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(1, bIn, 8, bOut, 16, new int[]{1}, 64));
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(1, bIn, 16, ByteBuffer.allocate(32).put(0, (byte) 1), 16, new int[]{1}, 64));
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(1, bIn, 16, bOut, 8, new int[]{1}, 64));
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(1, bIn, 16, bOut, 16, new int[]{2}, 64));
        assertNotEquals(pb1, new LcaSectionPackKernel.PackedBatch(1, bIn, 16, bOut, 16, new int[]{1}, 128));

        final var rs1 = new K4PathMlpModel.ReferenceSamples(1, 2, 3, new byte[]{1, 2}, new int[]{3, 4, 5});
        final var rs2 = new K4PathMlpModel.ReferenceSamples(1, 2, 3, new byte[]{1, 2}, new int[]{3, 4, 5});
        assertEquals(rs1, rs1);
        assertEquals(rs1, rs2);
        assertEquals(rs1.hashCode(), rs2.hashCode());
        assertTrue(rs1.toString().contains("ReferenceSamples"));
        assertNotEquals(rs1, "other");
        assertNotEquals(rs1, new K4PathMlpModel.ReferenceSamples(2, 2, 3, new byte[]{1, 2}, new int[]{3, 4, 5}));
        assertNotEquals(rs1, new K4PathMlpModel.ReferenceSamples(1, 9, 3, new byte[]{1, 2}, new int[]{3, 4, 5}));
        assertNotEquals(rs1, new K4PathMlpModel.ReferenceSamples(1, 2, 9, new byte[]{1, 2}, new int[]{3, 4, 5}));
        assertNotEquals(rs1, new K4PathMlpModel.ReferenceSamples(1, 2, 3, new byte[]{9, 2}, new int[]{3, 4, 5}));
        assertNotEquals(rs1, new K4PathMlpModel.ReferenceSamples(1, 2, 3, new byte[]{1, 2}, new int[]{9, 4, 5}));

        final var snap = new RawChunkFrameSnapshot(new byte[64], 4000, -4, 1, 0, new int[]{0}, 3);
        final var br1 = new CompactLcaChunkFrameBuilder.BuildResult(snap, 1, 2, 3, new int[]{10}, new int[]{5});
        final var br2 = new CompactLcaChunkFrameBuilder.BuildResult(snap, 1, 2, 3, new int[]{10}, new int[]{5});
        assertEquals(64, br1.frameByteLength());
        assertEquals(br1, br1);
        assertEquals(br1, br2);
        assertEquals(br1.hashCode(), br2.hashCode());
        assertTrue(br1.toString().contains("BuildResult"));
        assertNotEquals(br1, "other");
        assertNotEquals(br1, new CompactLcaChunkFrameBuilder.BuildResult(new RawChunkFrameSnapshot(new byte[65], 4000, -4, 1, 0, new int[]{0}, 3), 1, 2, 3, new int[]{10}, new int[]{5}));
        assertNotEquals(br1, new CompactLcaChunkFrameBuilder.BuildResult(snap, 9, 2, 3, new int[]{10}, new int[]{5}));
        assertNotEquals(br1, new CompactLcaChunkFrameBuilder.BuildResult(snap, 1, 9, 3, new int[]{10}, new int[]{5}));
        assertNotEquals(br1, new CompactLcaChunkFrameBuilder.BuildResult(snap, 1, 2, 9, new int[]{10}, new int[]{5}));
        assertNotEquals(br1, new CompactLcaChunkFrameBuilder.BuildResult(snap, 1, 2, 3, new int[]{99}, new int[]{5}));
        assertNotEquals(br1, new CompactLcaChunkFrameBuilder.BuildResult(snap, 1, 2, 3, new int[]{10}, new int[]{99}));
    }

    @Test
    void coldChunkSavePolicyAllDecisionPaths() {
        final ColdChunkSavePolicy policy = new ColdChunkSavePolicy();
        ColdChunkSavePolicy.exitNaturalTick();
        ColdChunkSavePolicy.enterNaturalTick();
        policy.shouldIgnoreNaturalTickModification();
        ColdChunkSavePolicy.exitNaturalTick();

        assertEquals(0, policy.revisitCount(null, 42L));
        assertEquals(1, policy.recordFreshGeneration(null, 42L));
        assertEquals(1, policy.revisitCount("default", 42L));
        assertEquals(2, policy.recordFreshGeneration("world", 99L) + policy.recordFreshGeneration("world", 99L) - 1);

        assertFalse(policy.shouldSkipSave("world", true, true, false, false, 0L, 1L, false, 100L, 2));
        // ProtoChunk paths
        assertFalse(policy.shouldSkipSave("world", false, false, false, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("world", false, true, true, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("world", false, true, false, true, 0L, 1L, true, 100L, 2));
        assertTrue(policy.shouldSkipSave("world", false, true, false, false, 0L, 1L, true, 100L, 2));
        // LevelChunk paths
        assertFalse(policy.shouldSkipSave("world", true, false, false, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("world", true, true, true, false, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("world", true, true, false, true, 0L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("world", true, true, false, false, 200L, 1L, true, 100L, 2));
        assertFalse(policy.shouldSkipSave("world", true, true, false, false, 0L, 99L, true, 100L, 2));
        assertTrue(policy.shouldSkipSave("world", true, true, false, false, 0L, 777L, true, 100L, 2));
    }

    @Test
    void lshdRemoteShardRpcClientErrorAndEdgePaths() throws Exception {
        final GoldLeafConfig.Network netCfg = new GoldLeafConfig.Network();
        netCfg.leafShardTier4RpcEnabled = false;
        assertNull(LshdRemoteShardRpcClient.fromConfig(netCfg, (k, x, z) -> "s1", (s, b) -> {}));
        netCfg.leafShardTier4RpcEnabled = true;
        assertThrows(IllegalArgumentException.class, () -> new LshdRemoteShardRpcClient((k, x, z) -> "s1", (s, b) -> {}, 0L, 1));
        assertThrows(IllegalArgumentException.class, () -> new LshdRemoteShardRpcClient((k, x, z) -> "s1", (s, b) -> {}, 100L, 0));

        final AtomicReference<byte[]> lastSent = new AtomicReference<>();
        try (LshdRemoteShardRpcClient client = new LshdRemoteShardRpcClient((k, x, z) -> "s1", (s, b) -> lastSent.set(b), 1_000L, 1)) {
            assertTrue(client.isRemoteOwned(0L, 0, 0));
            assertFalse(client.onResponseFrameReceived(new byte[]{1, 2, 3}));

            // Unknown requestId response
            final byte[] unknownErr = LshdRemoteShardRpcClient.encodeProbeResponseError(9999L, "boom");
            assertFalse(client.onResponseFrameReceived(unknownErr));

            // Backpressure cap + error response correlation
            final CompletableFuture<RawChunkFrameSnapshot> f1 = client.fetchRemoteChunkFrame("minecraft:the_nether", 1L, 1, 2, s -> 0);
            assertEquals(1, client.pendingCount());
            final CompletableFuture<RawChunkFrameSnapshot> fOver = client.fetchRemoteChunkFrame(2L, 3, 4, s -> 0);
            assertTrue(fOver.isCompletedExceptionally());

            final long reqId = LshdRemoteShardRpcClient.decodeProbeRequest(lastSent.get()).requestId();
            assertTrue(client.onResponseFrameReceived(LshdRemoteShardRpcClient.encodeProbeResponseError(reqId, "remote err")));
            assertThrows(ExecutionException.class, f1::get);

            // Correlated malformed response frame (valid header + reqId, truncated body)
            final CompletableFuture<RawChunkFrameSnapshot> f2 = client.fetchRemoteChunkFrame(3L, 5, 6, s -> 0);
            final long reqId2 = LshdRemoteShardRpcClient.decodeProbeRequest(lastSent.get()).requestId();
            final byte[] badFrame = LshdRemoteShardRpcClient.encodeProbeResponseError(reqId2, "x");
            final byte[] truncated = java.util.Arrays.copyOf(badFrame, 15);
            assertTrue(client.onResponseFrameReceived(truncated));
            assertThrows(ExecutionException.class, f2::get);

            // Close cancels remaining pending RPCs
            final CompletableFuture<RawChunkFrameSnapshot> f3 = client.fetchRemoteChunkFrame(4L, 7, 8, s -> 0);
            client.close();
            client.close();
            assertTrue(client.isClosed());
            assertTrue(f3.isCompletedExceptionally());
            assertFalse(client.isRemoteOwned(0L, 0, 0));
            assertTrue(client.fetchRemoteChunkFrame(0L, 0, 0, s -> 0).isCompletedExceptionally());
        }
    }
}
