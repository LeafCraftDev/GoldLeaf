package dev.leafcraft.goldleaf;

import dev.leafcraft.goldleaf.diagnostics.WatchdogContextContributor;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.storage.ErasureCodedPeerBlobStore;
import io.papermc.paper.compute.ComputeService;
import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafValueRecordsCoverageTest {

    @Test
    void computeServiceKernelDescriptorAndDispatchRequestValidationAndEquality() {
        final ComputeService.CpuKernelExecutor noop = (in, state, out, params, work) -> {};
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor(" ", "k", "fn", "src", "", 16, 16, 0, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", " ", "fn", "src", "", 16, 16, 0, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", "k", " ", "src", "", 16, 16, 0, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", "k", "fn", " ", "", 16, 16, 0, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", "k", "fn", "src", "", -1, 16, 0, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", "k", "fn", "src", "", 16, 0, 0, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", "k", "fn", "src", "", 16, 16, -1, 1, noop));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.KernelDescriptor("o", "k", "fn", "src", "", 16, 16, 0, 0, noop));
        final ComputeService.KernelDescriptor kd = new ComputeService.KernelDescriptor("o", "k", "fn", "src", "", 16, 16, 0, 1, noop);
        assertEquals("k", kd.kernelId());

        final ByteBuffer in = ByteBuffer.allocate(32);
        final ByteBuffer out = ByteBuffer.allocate(32);
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.DispatchRequest(in, -1, out, 16, new int[0], 1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.DispatchRequest(in, 64, out, 16, new int[0], 1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.DispatchRequest(in, 8, out, 0, new int[0], 1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.DispatchRequest(in, 8, out, 64, new int[0], 1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.DispatchRequest(in, 8, out, 16, new int[0], 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new ComputeService.DispatchRequest(in, 8, out, 16, new int[0], 1, -1, false));

        final ComputeService.DispatchRequest r1 = new ComputeService.DispatchRequest(in, 8, out, 16, new int[]{1, 2}, 4, 2, true);
        final ComputeService.DispatchRequest r2 = new ComputeService.DispatchRequest(in, 8, out, 16, new int[]{1, 2}, 4, 2, true);
        assertEquals(r1, r1);
        assertEquals(r1, r2);
        assertEquals(r1.hashCode(), r2.hashCode());
        assertTrue(r1.toString().contains("DispatchRequest"));
        assertNotEquals(r1, "other");
        assertNotEquals(r1, new ComputeService.DispatchRequest(ByteBuffer.allocate(32).put(0, (byte) 1), 8, out, 16, new int[]{1, 2}, 4, 2, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 4, out, 16, new int[]{1, 2}, 4, 2, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 8, ByteBuffer.allocate(32).put(0, (byte) 1), 16, new int[]{1, 2}, 4, 2, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 8, out, 8, new int[]{1, 2}, 4, 2, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 8, out, 16, new int[]{1, 3}, 4, 2, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 8, out, 16, new int[]{1, 2}, 8, 2, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 8, out, 16, new int[]{1, 2}, 4, 1, true));
        assertNotEquals(r1, new ComputeService.DispatchRequest(in, 8, out, 16, new int[]{1, 2}, 4, 2, false));
    }

    @Test
    void shardStateApiRecordsValidationAndEquality() {
        final UUID eid = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> new ShardStateContributor.CompanionEntityRecord(eid, " ", ShardStateContributor.CompanionRole.MOUNT, 0, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, Double.NaN, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 0, 0, 0, new byte[ShardStateContributor.MAX_COMPANION_NBT_BYTES + 1]));

        final var c1 = new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 1.0, 2.0, 3.0, new byte[]{1, 2});
        final var c2 = new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 1.0, 2.0, 3.0, new byte[]{1, 2});
        assertEquals(c1, c1);
        assertEquals(c1, c2);
        assertEquals(c1.hashCode(), c2.hashCode());
        assertTrue(c1.toString().contains("CompanionEntityRecord"));
        assertNotEquals(c1, "other");
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(UUID.randomUUID(), "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 1.0, 2.0, 3.0, new byte[]{1, 2}));
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:wolf", ShardStateContributor.CompanionRole.MOUNT, 1.0, 2.0, 3.0, new byte[]{1, 2}));
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.LEASHED, 1.0, 2.0, 3.0, new byte[]{1, 2}));
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 9.0, 2.0, 3.0, new byte[]{1, 2}));
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 1.0, 9.0, 3.0, new byte[]{1, 2}));
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 1.0, 2.0, 9.0, new byte[]{1, 2}));
        assertNotEquals(c1, new ShardStateContributor.CompanionEntityRecord(eid, "minecraft:horse", ShardStateContributor.CompanionRole.MOUNT, 1.0, 2.0, 3.0, new byte[]{9}));

        assertThrows(IllegalArgumentException.class, () -> new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[ShardStateContributor.MAX_CONTRIBUTION_PAYLOAD_BYTES + 1], List.of()));
        final var sc1 = new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{5}, List.of(c1));
        final var sc2 = new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{5}, List.of(c2));
        assertEquals(sc1, sc1);
        assertEquals(sc1, sc2);
        assertEquals(sc1.hashCode(), sc2.hashCode());
        assertTrue(sc1.toString().contains("StateContribution"));
        assertNotEquals(sc1, "other");
        assertNotEquals(sc1, new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.FIELD_DELTA, 1L, new byte[]{5}, List.of(c1)));
        assertNotEquals(sc1, new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 2L, new byte[]{5}, List.of(c1)));
        assertNotEquals(sc1, new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{6}, List.of(c1)));
        assertNotEquals(sc1, new ShardStateContributor.StateContribution(ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{5}, List.of()));

        assertThrows(IllegalArgumentException.class, () -> new ShardStateService.SharedStateEntry(" ", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new ShardStateService.SharedStateEntry("ns", " ", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[ShardStateService.MAX_SHARED_STATE_PAYLOAD_BYTES + 1]));
        final var e1 = new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[]{7});
        final var e2 = new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[]{7});
        assertEquals(e1, e1);
        assertEquals(e1, e2);
        assertEquals(e1.hashCode(), e2.hashCode());
        assertTrue(e1.toString().contains("SharedStateEntry"));
        assertNotEquals(e1, "other");
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns2", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[]{7}));
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns", "k2", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[]{7}));
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.FIELD_DELTA, 1L, 10L, "s1", new byte[]{7}));
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 2L, 10L, "s1", new byte[]{7}));
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 20L, "s1", new byte[]{7}));
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s2", new byte[]{7}));
        assertNotEquals(e1, new ShardStateService.SharedStateEntry("ns", "k", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, 10L, "s1", new byte[]{8}));
    }

    @Test
    void watchdogStalledTickContextAndStorageAndShardingRecordsEquality() {
        final StackTraceElement[] st = new StackTraceElement[]{new StackTraceElement("C", "m", "C.java", 1)};
        final var w1 = new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st, 0, 2, 1, 3, 9);
        final var w2 = new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st.clone(), 0, 2, 1, 3, 9);
        assertEquals(w1, w1);
        assertEquals(w1, w2);
        assertEquals(w1.hashCode(), w2.hashCode());
        assertTrue(w1.toString().contains("StalledTickContext"));
        assertNotEquals(w1, "other");
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world2", 1, 2, 5.0, "t1", false, st, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 9, 2, 5.0, "t1", false, st, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 9, 5.0, "t1", false, st, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 9.0, "t1", false, st, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t2", false, st, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", true, st, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, null, 0, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st, 9, 2, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st, 0, 9, 1, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st, 0, 2, 9, 3, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st, 0, 2, 1, 9, 9));
        assertNotEquals(w1, new WatchdogContextContributor.StalledTickContext("world", 1, 2, 5.0, "t1", false, st, 0, 2, 1, 3, 8));

        final var sf1 = new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 1L, 10, 11, 12, new byte[]{1, 2});
        final var sf2 = new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 1L, 10, 11, 12, new byte[]{1, 2});
        assertEquals(sf1, sf1);
        assertEquals(sf1, sf2);
        assertEquals(sf1.hashCode(), sf2.hashCode());
        assertTrue(sf1.toString().contains("StoredFragment"));
        assertNotEquals(sf1, "other");
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(3, 1, 0, 1L, 10, 11, 12, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 2, 0, 1L, 10, 11, 12, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 1, 1L, 10, 11, 12, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 2L, 10, 11, 12, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 1L, 20, 11, 12, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 1L, 10, 21, 12, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 1L, 10, 11, 22, new byte[]{1, 2}));
        assertNotEquals(sf1, new ErasureCodedPeerBlobStore.StoredFragment(2, 1, 0, 1L, 10, 11, 12, new byte[]{9}));

        final UUID pid = UUID.randomUUID();
        final var rp1 = new GoldLeafShardEngine.ReplicatedPlayerDataRecord(pid, 100L, new byte[]{3, 4});
        final var rp2 = new GoldLeafShardEngine.ReplicatedPlayerDataRecord(pid, 100L, new byte[]{3, 4});
        assertEquals(rp1, rp1);
        assertEquals(rp1, rp2);
        assertEquals(rp1.hashCode(), rp2.hashCode());
        assertTrue(rp1.toString().contains("ReplicatedPlayerDataRecord"));
        assertNotEquals(rp1, "other");
        assertNotEquals(rp1, new GoldLeafShardEngine.ReplicatedPlayerDataRecord(UUID.randomUUID(), 100L, new byte[]{3, 4}));
        assertNotEquals(rp1, new GoldLeafShardEngine.ReplicatedPlayerDataRecord(pid, 200L, new byte[]{3, 4}));
        assertNotEquals(rp1, new GoldLeafShardEngine.ReplicatedPlayerDataRecord(pid, 100L, new byte[]{9}));
    }

    @Test
    void peerTransportRecordsEqualityHashCodeAndToString() {
        final var hb1 = new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 1L, new long[]{1}, new int[]{2}, new int[]{3}, 1);
        final var hb2 = new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 1L, new long[]{1}, new int[]{2}, new int[]{3}, 1);
        assertEquals(hb1, hb1);
        assertEquals(hb1, hb2);
        assertEquals(hb1.hashCode(), hb2.hashCode());
        assertTrue(hb1.toString().contains("HaloVoxelBatch"));
        assertNotEquals(hb1, "other");
        assertNotEquals(hb1, new GoldLeafShardPeerTransport.HaloVoxelBatch("w2", 1L, new long[]{1}, new int[]{2}, new int[]{3}, 1));
        assertNotEquals(hb1, new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 2L, new long[]{1}, new int[]{2}, new int[]{3}, 1));
        assertNotEquals(hb1, new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 1L, new long[]{9}, new int[]{2}, new int[]{3}, 1));
        assertNotEquals(hb1, new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 1L, new long[]{1}, new int[]{9}, new int[]{3}, 1));
        assertNotEquals(hb1, new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 1L, new long[]{1}, new int[]{2}, new int[]{9}, 1));
        assertNotEquals(hb1, new GoldLeafShardPeerTransport.HaloVoxelBatch("w", 1L, new long[]{1}, new int[]{2}, new int[]{3}, 2));

        final var v11a = new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 3, 4L, 5, new byte[]{1}, new int[]{2});
        final var v11b = new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 3, 4L, 5, new byte[]{1}, new int[]{2});
        assertEquals(v11a, v11a);
        assertEquals(v11a, v11b);
        assertEquals(v11a.hashCode(), v11b.hashCode());
        assertTrue(v11a.toString().contains("HaloVoxelBatchV11"));
        assertNotEquals(v11a, "other");
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w2", 1L, 3, 4L, 5, new byte[]{1}, new int[]{2}));
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 2L, 3, 4L, 5, new byte[]{1}, new int[]{2}));
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 9, 4L, 5, new byte[]{1}, new int[]{2}));
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 3, 9L, 5, new byte[]{1}, new int[]{2}));
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 3, 4L, 9, new byte[]{1}, new int[]{2}));
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 3, 4L, 5, new byte[]{9}, new int[]{2}));
        assertNotEquals(v11a, new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 3, 4L, 5, new byte[]{1}, new int[]{9}));
        assertFalse(new GoldLeafShardPeerTransport.HaloVoxelBatchV11("w", 1L, 0, 4L, 5, new byte[0], new int[0]).hasCausalMicroDeltas());

        final var ms1 = new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 1, 2, "s1", new int[]{0}, new long[]{10L});
        final var ms2 = new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 1, 2, "s1", new int[]{0}, new long[]{10L});
        assertEquals(ms1, ms1);
        assertEquals(ms1, ms2);
        assertEquals(ms1.hashCode(), ms2.hashCode());
        assertTrue(ms1.toString().contains("LcaManifestSync"));
        assertNotEquals(ms1, "other");
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w2", "region", 1, 2, "s1", new int[]{0}, new long[]{10L}));
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w", "poi", 1, 2, "s1", new int[]{0}, new long[]{10L}));
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 9, 2, "s1", new int[]{0}, new long[]{10L}));
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 1, 9, "s1", new int[]{0}, new long[]{10L}));
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 1, 2, "s2", new int[]{0}, new long[]{10L}));
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 1, 2, "s1", new int[]{9}, new long[]{10L}));
        assertNotEquals(ms1, new GoldLeafShardPeerTransport.LcaManifestSync("w", "region", 1, 2, "s1", new int[]{0}, new long[]{99L}));

        final var cd1 = new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 2, 3, 4L, 5, new byte[]{1});
        final var cd2 = new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 2, 3, 4L, 5, new byte[]{1});
        assertEquals(cd1, cd1);
        assertEquals(cd1, cd2);
        assertEquals(cd1.hashCode(), cd2.hashCode());
        assertTrue(cd1.toString().contains("LcaChunkDelta"));
        assertNotEquals(cd1, "other");
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w2", "region", 1, 2, 3, 4L, 5, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "poi", 1, 2, 3, 4L, 5, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 9, 2, 3, 4L, 5, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 9, 3, 4L, 5, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 2, 9, 4L, 5, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 2, 3, 9L, 5, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 2, 3, 4L, 9, new byte[]{1}));
        assertNotEquals(cd1, new GoldLeafShardPeerTransport.LcaChunkDelta("w", "region", 1, 2, 3, 4L, 5, new byte[]{9}));

        final UUID uid = UUID.randomUUID();
        final var ps1 = new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 1L, 0, 2, 3, new byte[]{1});
        final var ps2 = new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 1L, 0, 2, 3, new byte[]{1});
        assertEquals(ps1, ps1);
        assertEquals(ps1, ps2);
        assertEquals(ps1.hashCode(), ps2.hashCode());
        assertTrue(ps1.toString().contains("PlayerStateSnapshotFragment"));
        assertNotEquals(ps1, "other");
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w2", uid, "s1", "s2", 1L, 0, 2, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", UUID.randomUUID(), "s1", "s2", 1L, 0, 2, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s9", "s2", 1L, 0, 2, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s9", 1L, 0, 2, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 9L, 0, 2, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 1L, 1, 2, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 1L, 0, 9, 3, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 1L, 0, 2, 9, new byte[]{1}));
        assertNotEquals(ps1, new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment("w", uid, "s1", "s2", 1L, 0, 2, 3, new byte[]{9}));

        final var ss1 = new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 1L, 2L, "s1", 3, new byte[]{1});
        final var ss2 = new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 1L, 2L, "s1", 3, new byte[]{1});
        assertEquals(ss1, ss1);
        assertEquals(ss1, ss2);
        assertEquals(ss1.hashCode(), ss2.hashCode());
        assertTrue(ss1.toString().contains("SharedStateSync"));
        assertNotEquals(ss1, "other");
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns2", "k", 0, 1L, 2L, "s1", 3, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k2", 0, 1L, 2L, "s1", 3, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 1, 1L, 2L, "s1", 3, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 9L, 2L, "s1", 3, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 1L, 9L, "s1", 3, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 1L, 2L, "s2", 3, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 1L, 2L, "s1", 9, new byte[]{1}));
        assertNotEquals(ss1, new GoldLeafShardPeerTransport.SharedStateSync("ns", "k", 0, 1L, 2L, "s1", 3, new byte[]{9}));

        final UUID reqId = UUID.randomUUID();
        final var ec1 = new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1});
        final var ec2 = new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1});
        assertEquals(ec1, ec1);
        assertEquals(ec1, ec2);
        assertEquals(ec1.hashCode(), ec2.hashCode());
        assertTrue(ec1.toString().contains("EcBlobOp"));
        assertNotEquals(ec1, "other");
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(2, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, UUID.randomUUID(), "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s2", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w2", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "poi", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 9, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 9, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 9, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 9, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 9, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 9L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 9, 5, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 9, 6, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 9, 0, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 9, 1, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 9, 0, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 9, 7L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 9L, new byte[]{1}));
        assertNotEquals(ec1, new GoldLeafShardPeerTransport.EcBlobOp(1, reqId, "s1", "w", "region", 1, 2, 0, 2, 1, 3L, 4, 5, 6, 0, 1, 0, 7L, new byte[]{9}));

        final var pd1 = new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", uid, 10L, true, 20L, new byte[]{1});
        final var pd2 = new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", uid, 10L, true, 20L, new byte[]{1});
        assertEquals(pd1, pd1);
        assertEquals(pd1, pd2);
        assertEquals(pd1.hashCode(), pd2.hashCode());
        assertTrue(pd1.toString().contains("PlayerDataBackupOp"));
        assertNotEquals(pd1, "other");
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(2, reqId, "s1", uid, 10L, true, 20L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, UUID.randomUUID(), "s1", uid, 10L, true, 20L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s2", uid, 10L, true, 20L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", UUID.randomUUID(), 10L, true, 20L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", uid, 99L, true, 20L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", uid, 10L, false, 20L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", uid, 10L, true, 99L, new byte[]{1}));
        assertNotEquals(pd1, new GoldLeafShardPeerTransport.PlayerDataBackupOp(1, reqId, "s1", uid, 10L, true, 20L, new byte[]{9}));
    }
}
