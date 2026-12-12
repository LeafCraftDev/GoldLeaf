package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.ShardPlacementPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 verification suite for {@link ErasureCodedPeerBlobStore} and LSHD {@code 0x21}
 * ({@code goldleaf-ADR-036} §3.7, {@code S-002}, {@code S-004}, {@code S-005}).
 */
class ErasureCodedPeerBlobStoreTest {

    @Test
    void lshd0x21CodecRoundTripAuthAndTamperRejection() throws Exception {
        final byte[] payload = randomBytes(4_096, 11L);
        final GoldLeafShardPeerTransport.EcBlobOp op = new GoldLeafShardPeerTransport.EcBlobOp(
            GoldLeafShardPeerTransport.EC_OP_PUT_CHUNK,
            UUID.randomUUID(),
            "shard-a",
            "minecraft:overworld",
            "region",
            3,
            -2,
            1,
            2,
            1,
            1001L,
            8_192,
            0x12345678,
            GoldLeafShardPeerTransport.computeCrc32c(payload),
            0,
            2,
            GoldLeafShardPeerTransport.EC_STATUS_OK,
            1_700_000_000_000L,
            payload
        );
        final byte[] encoded = GoldLeafShardPeerTransport.encodeEcBlobOp(op, "super-secret-key");
        final GoldLeafShardPeerTransport.EcBlobOp decoded =
            GoldLeafShardPeerTransport.decodeEcBlobOp(encoded, "super-secret-key");
        assertEquals(op.op(), decoded.op());
        assertEquals(op.requestId(), decoded.requestId());
        assertEquals(op.originShardId(), decoded.originShardId());
        assertEquals(op.shardIndex(), decoded.shardIndex());
        assertEquals(op.generation(), decoded.generation());
        assertArrayEquals(op.payload(), decoded.payload());

        // Wrong secret must fail closed (S-004)
        assertThrows(
            IOException.class,
            () -> GoldLeafShardPeerTransport.decodeEcBlobOp(encoded, "wrong-secret")
        );

        // Single-bit payload tamper must fail CRC-32C/HMAC check (S-004)
        final byte[] tampered = encoded.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertThrows(
            IOException.class,
            () -> GoldLeafShardPeerTransport.decodeEcBlobOp(tampered, "super-secret-key")
        );
    }

    @Test
    void raid5ClusterOverEngineSurvivesSingleNodeLossAndFailsClosedOnDualLoss(@TempDir final Path tempDir)
        throws Exception {
        final List<String> nodeIds = List.of("shard-a", "shard-b", "shard-c");
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final Set<String> offlineNodes = ConcurrentHashMap.newKeySet();
        final Map<String, GoldLeafShardEngine> engines = new LinkedHashMap<>();
        final Map<String, ErasureCodedPeerBlobStore> stores = new LinkedHashMap<>();
        final ExecutorService offTick = Executors.newFixedThreadPool(3);

        try {
            for (final String id : nodeIds) {
                final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
                cfg.enabled = true;
                cfg.nodeId = id;
                cfg.clusterSecret = "ec-cluster-secret";
                final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable(id);
                final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
                    id,
                    Set.copyOf(nodeIds),
                    (targetId, bytes) -> {
                        if (offlineNodes.contains(targetId) || offlineNodes.contains(id)) {
                            return;
                        }
                        final GoldLeafShardEngine targetEngine = engines.get(targetId);
                        if (targetEngine != null) {
                            targetEngine.onInboundFrame(id, bytes);
                        }
                    }
                );
                final GoldLeafShardEngine engine = new GoldLeafShardEngine(
                    cfg,
                    leaseTable,
                    transport,
                    LcaResidencyManager.global(),
                    clock::get
                );
                engine.setOffTickExecutor(offTick);
                engines.put(id, engine);
            }

            // Seed mutual heartbeats so all 3 shards see each other as healthy candidates
            for (final String id : nodeIds) {
                final GoldLeafShardEngine engine = engines.get(id);
                for (final String peer : nodeIds) {
                    if (!peer.equals(id)) {
                        final var hb = new GoldLeafShardPeerTransport.ShardHeartbeatLoad(
                            peer, "global", "127.0.0.1", 25565, "127.0.0.1", 25575,
                            1L, 1L, 10_000, 12_000, 0, 0, 100_000L, 1_000, 100, 40_000, 0, clock.get()
                        );
                        engine.onInboundFrame(peer, GoldLeafShardPeerTransport.encodeShardHeartbeatLoad(hb, "ec-cluster-secret"));
                    }
                }
                stores.put(id, new ErasureCodedPeerBlobStore(
                    engine,
                    tempDir.resolve("ec-" + id),
                    2,
                    1,
                    3_000L
                ));
            }

            // Upload > 120 KiB blob (exercises multi-chunk 0x21 UDP fragmentation)
            final byte[] originalBlob = randomBytes(125_000, 2026L);
            final Path sourceFile = tempDir.resolve("r.4.-3.lca");
            Files.write(sourceFile, originalBlob);

            final ErasureCodedPeerBlobStore uploader = stores.get("shard-a");
            assertFalse(uploader.hasRegion("minecraft:overworld", "region", 4, -3));
            uploader.uploadRegionAtomic("minecraft:overworld", "region", 4, -3, sourceFile);
            assertTrue(uploader.hasRegion("minecraft:overworld", "region", 4, -3));

            // Kill shard-c (1 node lost -> RAID-5 (2,1) must still probe true & reconstruct bit-identically)
            offlineNodes.add("shard-c");
            assertTrue(uploader.hasRegion("minecraft:overworld", "region", 4, -3));
            final Path hydrated = tempDir.resolve("hydrated-raid5.lca");
            assertTrue(uploader.fetchRegionIfPresent("minecraft:overworld", "region", 4, -3, hydrated));
            assertArrayEquals(originalBlob, Files.readAllBytes(hydrated));

            // Upload while shard-c is down must fail closed (cannot commit full k+m=3 stripe)
            assertThrows(
                IOException.class,
                () -> uploader.uploadRegionAtomic("minecraft:overworld", "region", 5, 5, sourceFile)
            );

            // Kill shard-b as well (2 nodes lost -> < k=2 surviving fragments -> fail-closed IOException)
            offlineNodes.add("shard-b");
            assertFalse(uploader.hasRegion("minecraft:overworld", "region", 4, -3));
            assertThrows(
                IOException.class,
                () -> uploader.fetchRegionIfPresent("minecraft:overworld", "region", 4, -3, tempDir.resolve("fail.lca"))
            );
        } finally {
            stores.values().forEach(ErasureCodedPeerBlobStore::close);
            engines.values().forEach(GoldLeafShardEngine::close);
            offTick.shutdownNow();
        }
    }

    @Test
    void raid6ClusterSurvivesDualNodeLossAndCorruptFragmentRejection(@TempDir final Path tempDir) throws Exception {
        final List<String> nodeIds = List.of("n0", "n1", "n2", "n3", "n4", "n5");
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final Set<String> offline = ConcurrentHashMap.newKeySet();
        final Map<String, ErasureCodedPeerBlobStore> stores = new LinkedHashMap<>();
        final ExecutorService pool = Executors.newFixedThreadPool(4);

        final List<ShardPlacementPolicy.ShardCandidate> allCandidates = new ArrayList<>();
        for (final String id : nodeIds) {
            allCandidates.add(new ShardPlacementPolicy.ShardCandidate(id, "global", 1_000, 0, 5.0D, true));
        }

        try {
            for (final String id : nodeIds) {
                stores.put(id, new ErasureCodedPeerBlobStore(
                    id,
                    tempDir.resolve("ec-" + id),
                    4,
                    2,
                    3_000L,
                    () -> {
                        final List<ShardPlacementPolicy.ShardCandidate> healthy = new ArrayList<>();
                        for (final var c : allCandidates) {
                            if (!offline.contains(c.shardId())) {
                                healthy.add(c);
                            }
                        }
                        return healthy;
                    },
                    (target, op) -> {
                        if (offline.contains(target) || offline.contains(id)) {
                            return false;
                        }
                        final ErasureCodedPeerBlobStore dest = stores.get(target);
                        if (dest == null) {
                            return false;
                        }
                        pool.execute(() -> dest.handleInboundOp(op));
                        return true;
                    },
                    clock::get
                ));
            }

            final byte[] blob = randomBytes(160_013, 777L);
            final Path src = tempDir.resolve("r.0.0.lca");
            Files.write(src, blob);
            stores.get("n0").uploadRegionAtomic("minecraft:overworld", "region", 0, 0, src);

            // Corrupt n1's on-disk fragment and take n5 offline (1 corrupt + 1 offline = 2 lost out of 6)
            final Path corruptFrag = stores.get("n1").resolveFragmentPath("minecraft:overworld", "region", 0, 0);
            final byte[] rawFrag = Files.readAllBytes(corruptFrag);
            rawFrag[rawFrag.length - 1] ^= (byte) 0xFF;
            Files.write(corruptFrag, rawFrag);
            offline.add("n5");

            assertTrue(stores.get("n0").hasRegion("minecraft:overworld", "region", 0, 0));
            final Path dst = tempDir.resolve("hydrated-raid6.lca");
            assertTrue(stores.get("n0").fetchRegionIfPresent("minecraft:overworld", "region", 0, 0, dst));
            assertArrayEquals(blob, Files.readAllBytes(dst));
        } finally {
            stores.values().forEach(ErasureCodedPeerBlobStore::close);
            pool.shutdownNow();
        }
    }

    @Test
    void shardedColdStorageCoordinatorEvictsAndHydratesThroughErasureStore(@TempDir final Path tempDir)
        throws Exception {
        final List<String> nodeIds = List.of("s1", "s2", "s3");
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final Set<String> offline = ConcurrentHashMap.newKeySet();
        final Map<String, ErasureCodedPeerBlobStore> stores = new LinkedHashMap<>();
        final ExecutorService pool = Executors.newFixedThreadPool(3);

        final List<ShardPlacementPolicy.ShardCandidate> allCandidates = List.of(
            new ShardPlacementPolicy.ShardCandidate("s1", "global", 1_000, 0, 5.0D, true),
            new ShardPlacementPolicy.ShardCandidate("s2", "global", 1_000, 0, 5.0D, true),
            new ShardPlacementPolicy.ShardCandidate("s3", "global", 1_000, 0, 5.0D, true)
        );

        try {
            for (final String id : nodeIds) {
                stores.put(id, new ErasureCodedPeerBlobStore(
                    id,
                    tempDir.resolve("ec-" + id),
                    2,
                    1,
                    3_000L,
                    () -> allCandidates.stream().filter(c -> !offline.contains(c.shardId())).toList(),
                    (target, op) -> {
                        if (offline.contains(target) || offline.contains(id)) {
                            return false;
                        }
                        final ErasureCodedPeerBlobStore dest = stores.get(target);
                        if (dest == null) {
                            return false;
                        }
                        pool.execute(() -> dest.handleInboundOp(op));
                        return true;
                    },
                    clock::get
                ));
            }

            final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("s1");
            try (ShardedColdStorageCoordinator coordinator = new ShardedColdStorageCoordinator(
                stores.get("s1"),
                leaseTable,
                1L, // 1-byte cap to force LRU eviction after upload
                60,
                false,
                0,
                0,
                false,
                null,
                System::nanoTime
            )) {
                final Path regionDir = tempDir.resolve("world/region");
                Files.createDirectories(regionDir);
                final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
                final LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(
                    regionDir,
                    storageCfg,
                    "minecraft:overworld"
                );
                provider.close();
                final Path localRegion = regionDir.resolve("r.2.2.lca");
                final byte[] data = randomBytes(32_768, 909L);
                Files.write(localRegion, data);

                coordinator.markDirtyRegion("minecraft:overworld", "region", 2, 2, localRegion, provider);
                assertEquals(1, coordinator.flushDirtyRegions());
                assertEquals(1, coordinator.evictColdLocalRegionsIfNeeded());
                assertFalse(Files.exists(localRegion), "Evicted local .lca file must be deleted once durable in RAID-5");

                // Simulate s3 crashing before hydration
                offline.add("s3");
                assertTrue(coordinator.hydrateIfMissingLocally("minecraft:overworld", "region", 2, 2, localRegion, provider));
                assertArrayEquals(data, Files.readAllBytes(localRegion));
            }
        } finally {
            stores.values().forEach(ErasureCodedPeerBlobStore::close);
            pool.shutdownNow();
        }
    }

    @Test
    void configValidationRejectsInvalidErasureBoundsFailClosed() throws Exception {
        final GoldLeafConfig valid = new GoldLeafConfig();
        valid.sharding.storage.coldStoreMode = "erasure_coded_peer";
        valid.sharding.storage.erasureDataShards = 4;
        valid.sharding.storage.erasureParityShards = 2;
        valid.sharding.storage.erasureRpcTimeoutMs = 3_000L;
        valid.validate();
        assertEquals("ERASURE_CODED_PEER", valid.sharding.storage.coldStoreMode);

        final GoldLeafConfig badMode = new GoldLeafConfig();
        badMode.sharding.storage.coldStoreMode = "RAID0";
        assertThrows(ConfigurateException.class, badMode::validate);

        final GoldLeafConfig badK = new GoldLeafConfig();
        badK.sharding.storage.erasureDataShards = 0;
        assertThrows(ConfigurateException.class, badK::validate);

        final GoldLeafConfig badM = new GoldLeafConfig();
        badM.sharding.storage.erasureParityShards = 9;
        assertThrows(ConfigurateException.class, badM::validate);

        final GoldLeafConfig badTimeout = new GoldLeafConfig();
        badTimeout.sharding.storage.erasureRpcTimeoutMs = 0L;
        assertThrows(ConfigurateException.class, badTimeout::validate);
    }

    @Test
    void raid5StripeHealsOntoReplacementPeerAndSurvivesSecondFailure(@TempDir final Path tempDir) throws Exception {
        final List<String> allNodeIds = List.of("n0", "n1", "n2", "n3", "n4");
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final Set<String> offline = ConcurrentHashMap.newKeySet();
        offline.add("n4"); // Replacement node n4 has not joined yet
        final Map<String, ErasureCodedPeerBlobStore> stores = new LinkedHashMap<>();
        final ExecutorService pool = Executors.newFixedThreadPool(5);

        final List<ShardPlacementPolicy.ShardCandidate> allCandidates = allNodeIds.stream()
            .map(id -> new ShardPlacementPolicy.ShardCandidate(id, "global", 1_000, 0, 5.0D, true))
            .toList();

        try {
            for (final String id : allNodeIds) {
                stores.put(id, new ErasureCodedPeerBlobStore(
                    id,
                    tempDir.resolve("ec-" + id),
                    3,
                    1,
                    3_000L,
                    () -> allCandidates.stream().filter(c -> !offline.contains(c.shardId())).toList(),
                    (target, op) -> {
                        if (offline.contains(target) || offline.contains(id)) {
                            return false;
                        }
                        final ErasureCodedPeerBlobStore dest = stores.get(target);
                        if (dest == null) {
                            return false;
                        }
                        pool.execute(() -> dest.handleInboundOp(op));
                        return true;
                    },
                    clock::get
                ));
            }

            final Path src = tempDir.resolve("region-source.lca");
            final byte[] original = randomBytes(40_960, 777L);
            Files.write(src, original);
            stores.get("n0").uploadRegionAtomic("minecraft:overworld", "region", 5, -3, src);

            // Prolonged outage: n3 dies permanently and replacement node n4 joins
            offline.add("n3");
            offline.remove("n4");

            // Background heal rebuilds the degraded RAID-5 stripe onto (n0, n1, n2, n4)
            assertEquals(1, stores.get("n0").healDegradedBlobs());
            org.junit.jupiter.api.Assertions.assertNotNull(
                stores.get("n4").readLocalFragment("minecraft:overworld", "region", 5, -3),
                "Replacement peer n4 must receive a healed fragment");

            // Second node (n2) also dies permanently — blob must STILL reconstruct intact!
            offline.add("n2");
            final Path recovered = tempDir.resolve("region-recovered.lca");
            assertTrue(stores.get("n0").fetchRegionIfPresent("minecraft:overworld", "region", 5, -3, recovered));
            assertArrayEquals(original, Files.readAllBytes(recovered));
        } finally {
            stores.values().forEach(ErasureCodedPeerBlobStore::close);
            pool.shutdownNow();
        }
    }

    @Test
    void reedSolomonStripeHelpersMatchFullEncodeAndReconstructAcrossEdgeLengths() {
        final int[] lengths = {0, 1, 7, 65_535, 65_536, 65_537, 196_613};
        final int[][] configs = {{2, 1}, {3, 1}, {4, 2}};
        final int stripeCap = 65_536;
        for (final int[] cfg : configs) {
            final int k = cfg[0];
            final int m = cfg[1];
            final int total = k + m;
            for (final int len : lengths) {
                final byte[] payload = randomBytes(len, 1009L * k + len);
                final byte[][] refShards = ReedSolomonCodec.encode(payload, k, m);
                final int shardSize = len == 0 ? 0 : (len + k - 1) / k;

                final byte[][] streamedParity = new byte[m][shardSize];
                if (shardSize > 0) {
                    final int cap = Math.min(stripeCap, shardSize);
                    final byte[][] dataIn = new byte[k][cap];
                    final byte[][] parityOut = new byte[m][cap];
                    for (int off = 0; off < shardSize; off += cap) {
                        final int step = Math.min(cap, shardSize - off);
                        for (int c = 0; c < k; c++) {
                            System.arraycopy(refShards[c], off, dataIn[c], 0, step);
                        }
                        ReedSolomonCodec.encodeStripe(dataIn, parityOut, step, k, m);
                        for (int p = 0; p < m; p++) {
                            System.arraycopy(parityOut[p], 0, streamedParity[p], off, step);
                        }
                    }
                }
                for (int p = 0; p < m; p++) {
                    assertArrayEquals(refShards[k + p], streamedParity[p], "Parity mismatch for k=" + k + " m=" + m + " len=" + len);
                }

                // Reconstruct losing up to m data shards using buildDecodeMatrix + decodeStripe
                final int[] selectedRows = new int[k];
                int idx = 0;
                for (int i = m; i < total && idx < k; i++) {
                    selectedRows[idx++] = i;
                }
                final int[][] inverse = ReedSolomonCodec.buildDecodeMatrix(selectedRows, k, m);
                final byte[] recovered = new byte[len];
                if (shardSize > 0) {
                    final int cap = Math.min(stripeCap, shardSize);
                    final byte[][] inStripes = new byte[k][cap];
                    final byte[][] outStripes = new byte[k][cap];
                    for (int off = 0; off < shardSize; off += cap) {
                        final int step = Math.min(cap, shardSize - off);
                        for (int r = 0; r < k; r++) {
                            System.arraycopy(refShards[selectedRows[r]], off, inStripes[r], 0, step);
                        }
                        ReedSolomonCodec.decodeStripe(inStripes, inverse, outStripes, step, k);
                        for (int d = 0; d < k; d++) {
                            final int pos = d * shardSize + off;
                            if (pos < len) {
                                final int copyLen = Math.min(step, len - pos);
                                System.arraycopy(outStripes[d], 0, recovered, pos, copyLen);
                            }
                        }
                    }
                }
                assertArrayEquals(payload, recovered, "Decoded payload mismatch for k=" + k + " m=" + m + " len=" + len);
            }
        }
    }

    @Test
    void streamingMultiStripeUploadFetchAndDegradedRecoveryFreesAllNativeParityBlocks(@TempDir final Path tempDir)
        throws Exception {
        final List<String> nodeIds = List.of("n0", "n1", "n2", "n3", "n4", "n5");
        final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        final Set<String> offline = ConcurrentHashMap.newKeySet();
        final Map<String, ErasureCodedPeerBlobStore> stores = new LinkedHashMap<>();
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        final List<ShardPlacementPolicy.ShardCandidate> allCandidates = nodeIds.stream()
            .map(id -> new ShardPlacementPolicy.ShardCandidate(id, "global", 1_000, 0, 5.0D, true))
            .toList();

        final long liveNativeBefore = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.liveAllocatedBytes();
        final long allocsBefore = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalAllocations();
        final long freesBefore = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalFrees();
        try {
            for (final String id : nodeIds) {
                stores.put(id, new ErasureCodedPeerBlobStore(
                    id,
                    tempDir.resolve("ec-" + id),
                    4,
                    2,
                    5_000L,
                    () -> allCandidates.stream().filter(c -> !offline.contains(c.shardId())).toList(),
                    (target, op) -> {
                        if (offline.contains(target) || offline.contains(id)) {
                            return false;
                        }
                        final ErasureCodedPeerBlobStore dest = stores.get(target);
                        if (dest == null) {
                            return false;
                        }
                        pool.execute(() -> dest.handleInboundOp(op));
                        return true;
                    },
                    clock::get
                ));
            }

            // 1. Multi-stripe (> 64 KiB * 4 = 256 KiB) non-aligned blob
            final byte[] bigBlob = randomBytes(524_309, 2026L);
            final Path srcBig = tempDir.resolve("r.7.-9.lca");
            Files.write(srcBig, bigBlob);
            final ErasureCodedPeerBlobStore uploader = stores.get("n0");
            uploader.uploadRegionAtomic("minecraft:overworld", "region", 7, -9, srcBig);
            assertEquals(
                0L,
                uploader.activeParityBytes(),
                "ErasureCodedPeerBlobStore must deterministically free all off-heap parity blocks after upload (S-002)"
            );
            assertEquals(
                2L,
                dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalAllocations() - allocsBefore,
                "Expected exactly m=2 off-heap parity block allocations during upload"
            );
            assertTrue(
                dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalFrees() - freesBefore >= 2L,
                "Expected at least m=2 off-heap parity block frees during upload (S-002)"
            );
            assertTrue(
                dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.liveAllocatedBytes() <= liveNativeBefore,
                "Global live off-heap bytes must not increase after upload (Cleaner may reclaim prior tests' blocks)"
            );

            // Fast-path fetch (all 6 healthy)
            final Path fastOut = tempDir.resolve("out-fast.lca");
            assertTrue(stores.get("n0").fetchRegionIfPresent("minecraft:overworld", "region", 7, -9, fastOut));
            assertArrayEquals(bigBlob, Files.readAllBytes(fastOut));

            // Degraded fetch (2 nodes offline -> exercises multi-stripe parity reconstruction)
            offline.add("n1");
            offline.add("n4");
            final Path degradedOut = tempDir.resolve("out-degraded.lca");
            assertTrue(stores.get("n0").fetchRegionIfPresent("minecraft:overworld", "region", 7, -9, degradedOut));
            assertArrayEquals(bigBlob, Files.readAllBytes(degradedOut));

            // 2. Empty 0-byte blob edge case
            offline.clear();
            final Path srcEmpty = tempDir.resolve("r.8.-9.lca");
            Files.write(srcEmpty, new byte[0]);
            stores.get("n0").uploadRegionAtomic("minecraft:overworld", "region", 8, -9, srcEmpty);
            final Path emptyOut = tempDir.resolve("out-empty.lca");
            assertTrue(stores.get("n0").fetchRegionIfPresent("minecraft:overworld", "region", 8, -9, emptyOut));
            assertEquals(0, Files.readAllBytes(emptyOut).length);
        } finally {
            stores.values().forEach(ErasureCodedPeerBlobStore::close);
            pool.shutdownNow();
        }
    }

    private static byte[] randomBytes(final int length, final long seed) {
        final byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }
}
