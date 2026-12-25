package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardEngine;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.ShardingBootstrapRegistrar;
import io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 verification suite for {@code goldleaf-ADR-034} (Disaggregated Sharded World Storage &amp;
 * Authoritative Player-State Handoff): lease-gated {@code .lca} write fencing, async cold origin
 * upload, fail-closed LRU local NVMe eviction, read-through cold hydration, inline {@code LSHD}
 * {@code 0x15} player-state snapshots, and shared {@code playerdata} lifecycle.
 */
class GoldLeafShardedStorageTest {

    @BeforeAll
    static void initVersion() {
        SharedConstants.tryDetectVersion();
    }

    @AfterEach
    void tearDown() {
        ShardingBootstrapRegistrar.shutdown();
        ShardedColdStorageCoordinator.setActive(null);
        RegionShardFence.resetDefault();
        PlayerDataStorage.setSharedPlayerDirOverride(null);
        GoldLeafConfig.get().sharding = new GoldLeafConfig.Sharding();
    }

    @Test
    void leaseWriteFenceSkipsRemotelyLeasedChunksWithoutCreatingLocalRegionFile(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.sharding = new GoldLeafConfig.Sharding();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "shard-a";
        cfg.sharding.storage.enforceLeaseWriteFence = true;

        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
        // Section (2, 0) covers chunks x=[32..47], z=[0..15] -> region r.1.0.lca, owned by shard-b
        leaseTable.tryAcquireLease(LcaResidencyManager.DEFAULT_WORLD_ID, 2, 0, "shard-b", 0L, 60_000L);
        RegionShardFence.register(leaseTable);

        final Path regionDir = tempDir.resolve("world").resolve("region");
        Files.createDirectories(regionDir);

        try (LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(
            regionDir,
            cfg.storage,
            LcaResidencyManager.DEFAULT_WORLD_ID
        )) {
            final CompoundTag localChunk = minimalChunkTag(0, 0);
            provider.write(0, 0, localChunk);

            final CompoundTag remoteChunk = minimalChunkTag(32, 0);
            provider.write(32, 0, remoteChunk);
            final var fencedWriteData = provider.startWrite(33, 0, minimalChunkTag(33, 0));
            provider.finishWrite(33, 0, fencedWriteData);

            assertEquals(2L, provider.fencedRemoteWritesSkipped(), "Both remote writes must be fenced");
            assertTrue(Files.isRegularFile(regionDir.resolve("r.0.0.lca")), "Local owned region must persist");
            assertFalse(
                Files.exists(regionDir.resolve("r.1.0.lca")),
                "Remotely leased region must never be created on local NVMe"
            );
            assertNotNull(provider.read(0, 0), "Locally owned chunk must read back cleanly");
        }
    }

    @Test
    void coldUploadFailClosedEvictionAndReadThroughHydration(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.sharding = new GoldLeafConfig.Sharding();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "shard-a";

        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
        leaseTable.tryAcquireLease(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "shard-a", 0L, 60_000L);
        RegionShardFence.register(leaseTable);

        final Path coldDir = tempDir.resolve("cold-origin");
        final Path shardARegionDir = tempDir.resolve("shard-a").resolve("world").resolve("region");
        final Path shardBRegionDir = tempDir.resolve("shard-b").resolve("world").resolve("region");
        Files.createDirectories(shardARegionDir);
        Files.createDirectories(shardBRegionDir);

        final FileSystemColdRegionBlobStore coldStore = new FileSystemColdRegionBlobStore(coldDir);
        // Set 1-byte cap so eviction triggers immediately once all 3 safety guards pass
        try (ShardedColdStorageCoordinator coordinator = new ShardedColdStorageCoordinator(
            coldStore,
            leaseTable,
            1L,
            60,
            false
        )) {
            ShardedColdStorageCoordinator.setActive(coordinator);

            final LcaRegionStorageProvider shardAProvider = LcaRegionStorageProvider.open(
                shardARegionDir,
                cfg.storage,
                LcaResidencyManager.DEFAULT_WORLD_ID
            );
            final CompoundTag chunk = minimalChunkTag(0, 0);
            chunk.putString("GoldLeafMarker", "youtube-colossus-tier");
            shardAProvider.write(0, 0, chunk);
            shardAProvider.flush();

            // Upload dirty region to cold store
            assertEquals(1, coordinator.flushDirtyRegions(), "Dirty local .lca must upload to cold store");
            assertTrue(coldStore.hasRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 0, 0));

            // Guard 1 (open FD): provider still has r.0.0.lca open -> eviction MUST refuse
            assertEquals(0, coordinator.evictColdLocalRegionsIfNeeded(), "Open FD must block eviction");
            assertTrue(Files.isRegularFile(shardARegionDir.resolve("r.0.0.lca")));

            // Close provider FD, but local lease on (0,0) is still active -> Guard 2 MUST refuse
            shardAProvider.close();
            assertEquals(0, coordinator.evictColdLocalRegionsIfNeeded(), "Active local lease must block eviction");
            assertTrue(Files.isRegularFile(shardARegionDir.resolve("r.0.0.lca")));
            assertTrue(coordinator.evictionRefusals() >= 2L);

            // Release local lease -> all 3 fail-closed guards pass -> local NVMe copy evicted safely
            assertTrue(leaseTable.releaseLease(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "shard-a"));
            assertEquals(1, coordinator.evictColdLocalRegionsIfNeeded(), "Cold, closed, unowned region must evict");
            assertFalse(Files.exists(shardARegionDir.resolve("r.0.0.lca")), "Evicted local file must be removed");
            assertTrue(coldStore.hasRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 0, 0));

            // Failover / read-through hydration on Shard B with an empty local NVMe directory
            try (LcaRegionStorageProvider shardBProvider = LcaRegionStorageProvider.open(
                shardBRegionDir,
                cfg.storage,
                LcaResidencyManager.DEFAULT_WORLD_ID
            )) {
                assertFalse(Files.exists(shardBRegionDir.resolve("r.0.0.lca")));
                final CompoundTag hydrated = shardBProvider.read(0, 0);
                assertNotNull(hydrated, "Shard B must hydrate r.0.0.lca from cold store on local miss");
                assertEquals("youtube-colossus-tier", hydrated.getStringOr("GoldLeafMarker", ""));
                assertTrue(Files.isRegularFile(shardBRegionDir.resolve("r.0.0.lca")));
                assertEquals(1L, coordinator.coldHydrations());
            }
        }
    }

    @Test
    void inlineLshd0x15PlayerStateSnapshotTransfersAndRejectsOversizedFailClosed() throws Exception {
        final AtomicLong clock = new AtomicLong(10_000L);
        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";

        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();
        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (GoldLeafShardEngine engineA = new GoldLeafShardEngine(
                cfgA, new GoldLeafShardLeaseTable("shard-a", clock::get), transportA, new LcaResidencyManager(64), clock::get
            );
            GoldLeafShardEngine engineB = new GoldLeafShardEngine(
                cfgB, new GoldLeafShardLeaseTable("shard-b", clock::get), transportB, new LcaResidencyManager(64), clock::get
            )) {
            refA.set(engineA);
            refB.set(engineB);
            final UUID playerId = UUID.randomUUID();
            assertTrue(engineA.wantsInlinePlayerStateSnapshot(playerId));

            final CompoundTag playerTag = new CompoundTag();
            playerTag.putFloat("Health", 18.5f);
            playerTag.putInt("XpLevel", 42);
            playerTag.putString("Dimension", "minecraft:overworld");
            final ListTag inventory = new ListTag();
            for (int slot = 0; slot < 36; slot++) {
                final CompoundTag item = new CompoundTag();
                item.putByte("Slot", (byte) slot);
                item.putString("id", slot % 2 == 0 ? "minecraft:diamond_sword" : "minecraft:golden_apple");
                item.putInt("count", 16 + slot);
                item.putString("minecraft:custom_name", "Blade-" + slot + "-padding-payload-to-force-multi-fragment-udp");
                inventory.add(item);
            }
            playerTag.put("Inventory", inventory);

            final byte[] encoded = PlayerStateDictionaryCodec.encode(playerTag);
            assertEquals(PlayerStateDictionaryCodec.CODEC_SHARED_DICT_V1, encoded[0]);
            assertTrue(
                encoded.length > GoldLeafShardPeerTransport.PLAYER_STATE_FRAGMENT_MTU_BYTES,
                "Test payload should span multiple MTU-safe 0x15 fragments"
            );

            // Verify dictionary encoding shrinks payload compared to raw uncompressed NBT
            final ByteArrayOutputStream rawNbtOut = new ByteArrayOutputStream();
            try (DataOutputStream dos = new DataOutputStream(rawNbtOut)) {
                NbtIo.write(playerTag, dos);
            }
            assertTrue(
                encoded.length < rawNbtOut.size(),
                "Shared-dictionary encoding must be smaller than raw NBT (" + encoded.length + " vs " + rawNbtOut.size() + ")"
            );

            // Verify O(1) random-access top-level field reads without full decode
            assertEquals(18.5f, ((FloatTag) PlayerStateDictionaryCodec.readTopLevelField(encoded, "Health")).floatValue());
            assertEquals(
                "minecraft:overworld",
                ((StringTag) PlayerStateDictionaryCodec.readTopLevelField(encoded, "Dimension")).value()
            );

            engineA.onPlayerStateSnapshotReady(null, playerId, "shard-b", encoded);
            assertEquals(1L, engineA.playerStateSnapshotsEmitted());
            assertEquals(1L, engineB.playerStateSnapshotsReceived());
            assertEquals(1L, engineA.playerStateAcksReceived(), "0x16 ACK must confirm reassembly on source shard");
            assertEquals(0, engineA.retransmitUnackedPlayerStates(), "Acked transfer must be cleared from ARQ table");

            final byte[] received = engineB.consumePendingPlayerState(playerId);
            assertNotNull(received);
            assertArrayEquals(encoded, received);
            final CompoundTag decoded = PlayerStateDictionaryCodec.decode(received);
            assertEquals(18.5f, decoded.getFloatOr("Health", 0f));
            assertEquals(42, decoded.getIntOr("XpLevel", 0));
            assertEquals(36, decoded.getListOrEmpty("Inventory").size());
            assertNull(engineB.consumePendingPlayerState(playerId), "Player state snapshot must be single-use");

            // Fail-closed CRC-32C corruption rejection (S-004)
            final byte[] validFrag = GoldLeafShardPeerTransport.encodePlayerStateFragment(
                new GoldLeafShardPeerTransport.PlayerStateSnapshotFragment(
                    LcaResidencyManager.DEFAULT_WORLD_ID,
                    UUID.randomUUID(),
                    "shard-a",
                    "shard-b",
                    999L,
                    0,
                    1,
                    GoldLeafShardPeerTransport.computeCrc32c(new byte[] { 1, 2, 3, 4 }),
                    new byte[] { 1, 2, 3, 4 }
                )
            );
            validFrag[validFrag.length - 1] ^= 0x55; // corrupt payload byte
            final long rejectedBefore = engineB.malformedFramesRejected();
            engineB.onInboundFrame("shard-a", validFrag);
            assertEquals(rejectedBefore + 1L, engineB.malformedFramesRejected(), "Corrupt CRC-32C fragment must be rejected");

            // Fail-closed oversized guard (S-004)
            final byte[] oversized = new byte[GoldLeafShardPeerTransport.MAX_PLAYER_STATE_SNAPSHOT_BYTES + 1];
            engineA.onPlayerStateSnapshotReady(null, UUID.randomUUID(), "shard-b", oversized);
            assertEquals(1L, engineA.oversizedPlayerStateSnapshotsSkipped());
            assertEquals(1L, engineB.playerStateSnapshotsReceived());
        }
    }

    @Test
    void shardingBootstrapWiresColdStoreAndSharedPlayerdataAndConfigValidatesFailClosed(@TempDir final Path tempDir)
        throws Exception {
        final Path coldDir = tempDir.resolve("cold");
        final Path sharedPlayers = tempDir.resolve("shared-players");

        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "shard-bootstrap";
        cfg.sharding.bindPort = 0;
        cfg.sharding.storage.coldStoreDir = coldDir.toString();
        cfg.sharding.storage.sharedPlayerdataDir = sharedPlayers.toString();
        cfg.sharding.storage.localNvmeCacheMaxMb = 128L;
        cfg.sharding.storage.coldSyncIntervalSec = 10;

        ShardingBootstrapRegistrar.register(cfg);
        assertNotNull(ShardedColdStorageCoordinator.getActive());
        assertNotNull(PlayerDataStorage.getSharedPlayerDirOverride());
        assertEquals(sharedPlayers.toAbsolutePath().normalize().toFile(), PlayerDataStorage.getSharedPlayerDirOverride());

        ShardingBootstrapRegistrar.shutdown();
        assertNull(ShardedColdStorageCoordinator.getActive());
        assertNull(PlayerDataStorage.getSharedPlayerDirOverride());

        // Fail-closed config validation
        final Path badYaml = tempDir.resolve("bad-goldleaf.yml");
        Files.writeString(
            badYaml,
            """
            config-version: 1
            sharding:
              storage:
                local-nvme-cache-max-mb: -5
            """
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badYaml));

        final Path badMbpsYaml = tempDir.resolve("bad-mbps-goldleaf.yml");
        Files.writeString(
            badMbpsYaml,
            """
            config-version: 1
            sharding:
              storage:
                cold-upload-max-mbps: -10
            """
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badMbpsYaml));

        final Path badRingYaml = tempDir.resolve("bad-ring-goldleaf.yml");
        Files.writeString(
            badRingYaml,
            """
            config-version: 1
            sharding:
              storage:
                overlap-ring-regions: 9
            """
        );
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badRingYaml));
    }

    @Test
    void overlapRingPinningPeerFirstHydrationAndTokenBucketUploadPacing(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.sharding = new GoldLeafConfig.Sharding();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "shard-a";

        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable("shard-a");
        // shard-a owns local region (0, 0) (section 0, 0);
        // shard-b owns adjacent remote region (1, 0) (section 2, 0) -> distance 1 from shard-a -> pinned!
        // shard-c owns far remote region (5, 0) (section 10, 0) -> distance 5 from shard-a -> NOT pinned (ADR-036 §3.4.1)!
        leaseTable.tryAcquireLease(LcaResidencyManager.DEFAULT_WORLD_ID, 0, 0, "shard-a", 0L, 60_000L);
        leaseTable.tryAcquireLease(LcaResidencyManager.DEFAULT_WORLD_ID, 2, 0, "shard-b", 0L, 60_000L);
        leaseTable.tryAcquireLease(LcaResidencyManager.DEFAULT_WORLD_ID, 10, 0, "shard-c", 0L, 60_000L);
        RegionShardFence.register(leaseTable);

        final Path coldDir = tempDir.resolve("cold");
        final Path regionDir = tempDir.resolve("shard-a-world").resolve("region");
        Files.createDirectories(regionDir);

        final AtomicLong nanoClock = new AtomicLong(1_000_000_000L);
        try (
            FileSystemColdRegionBlobStore coldStore = new FileSystemColdRegionBlobStore(coldDir);
            ShardedColdStorageCoordinator coordinator = new ShardedColdStorageCoordinator(
                coldStore,
                leaseTable,
                1L, // 1 byte cap so eligible unpinned regions evict immediately
                60,
                false,
                1, // 1 Mbps = 125_000 bytes/sec burst
                1, // 1-region overlap ring
                true,
                null,
                nanoClock::get
            )
        ) {
            ShardedColdStorageCoordinator.setActive(coordinator);

            // Region (1, 0) is remotely leased by shard-b AND adjacent (distance 1) to shard-a's local (0, 0) -> pinned!
            // Region (5, 0) is remotely leased by shard-c but far from shard-a -> NOT pinned (neighbor-scoped §3.4.1)!
            // Region (-5, 0) is unleased and far -> eligible for eviction once closed & uploaded
            assertTrue(coordinator.isPinnedOverlapRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 1, 0));
            assertFalse(coordinator.isPinnedOverlapRegion(LcaResidencyManager.DEFAULT_WORLD_ID, 5, 0));
            assertFalse(coordinator.isPinnedOverlapRegion(LcaResidencyManager.DEFAULT_WORLD_ID, -5, 0));

            final Path pinnedPath = regionDir.resolve("r.1.0.lca");
            final Path coldEvictPath = regionDir.resolve("r.-5.0.lca");
            final LcaRegionStorageProvider closedProvider;
            try (LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(
                regionDir,
                cfg.storage,
                LcaResidencyManager.DEFAULT_WORLD_ID
            )) {
                closedProvider = provider;
                provider.write(-160, 0, minimalChunkTag(-160, 0)); // region (-5, 0)

                // Overlap delta apply writes locally without marking dirty for cold-store upload (S-004)
                provider.applyInboundOverlapChunkDelta(32, 0, minimalChunkTag(32, 0)); // region (1, 0)
                assertEquals(1L, provider.overlapDeltasApplied());
            }

            // First flush uploads unleased region (-5, 0); remotely leased (1, 0) must never upload to cold store
            assertEquals(1, coordinator.flushDirtyRegions());
            assertFalse(coldStore.hasRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 1, 0),
                "Overlap delta apply must never upload remotely leased region to cold store");

            // Track pinned overlap region (1, 0) as closed & clean to verify LRU skips it while evicting (-5, 0)
            coordinator.markDirtyRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 1, 0, pinnedPath, closedProvider);
            assertEquals(1, coordinator.flushDirtyRegions());
            assertEquals(1, coordinator.evictColdLocalRegionsIfNeeded());
            assertTrue(Files.isRegularFile(pinnedPath), "Neighbor-scoped 1-region overlap .lca must be pinned against LRU eviction");
            assertFalse(Files.exists(coldEvictPath), "Non-adjacent cold region must be evicted");
            assertTrue(coordinator.overlapPinEvictionsSkipped() >= 1L);

            // Peer-first hydration satisfies missing region (10, 0) without touching ColdRegionBlobStore
            final Path peerHydratedPath = regionDir.resolve("r.10.0.lca");
            coordinator.setPeerRegionHydrator((worldId, cat, rx, rz, localPath) -> {
                Files.write(localPath, new byte[]{1, 2, 3, 4});
                return true;
            });
            assertTrue(coordinator.hydrateIfMissingLocally(
                LcaResidencyManager.DEFAULT_WORLD_ID, "region", 10, 0, peerHydratedPath, null
            ));
            assertEquals(1L, coordinator.peerHydrations());
            assertEquals(0L, coordinator.coldHydrations());

            // Token-bucket bandwidth cap throttles burst > 125 KB/s until clock advances
            final Path big1 = regionDir.resolve("r.20.0.lca");
            final Path big2 = regionDir.resolve("r.21.0.lca");
            Files.write(big1, new byte[200_000]);
            Files.write(big2, new byte[200_000]);
            coordinator.markDirtyRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 20, 0, big1, null);
            coordinator.markDirtyRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 21, 0, big2, null);

            final int firstBatch = coordinator.flushDirtyRegions();
            assertEquals(1, firstBatch, "Second 200KB upload must be throttled after burst exhaustion");
            assertTrue(coordinator.coldUploadsThrottled() >= 1L);

            // Advance nanoClock by 2 seconds -> refills 250KB -> remaining region uploads cleanly
            nanoClock.addAndGet(2_000_000_000L);
            assertEquals(1, coordinator.flushDirtyRegions());
        }
    }

    @Test
    void chunkHashLcaManifestSyncSkipsIdenticalChunksAndRejectsCorruptDeltas() throws Exception {
        final AtomicLong clock = new AtomicLong(50_000L);
        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();

        final GoldLeafConfig.Sharding cfgA = new GoldLeafConfig.Sharding();
        cfgA.enabled = true;
        cfgA.nodeId = "shard-a";
        final GoldLeafConfig.Sharding cfgB = new GoldLeafConfig.Sharding();
        cfgB.enabled = true;
        cfgB.nodeId = "shard-b";

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine engineA = new GoldLeafShardEngine(
                cfgA, new GoldLeafShardLeaseTable("shard-a", clock::get), transportA, new LcaResidencyManager(64), clock::get
            );
            GoldLeafShardEngine engineB = new GoldLeafShardEngine(
                cfgB, new GoldLeafShardLeaseTable("shard-b", clock::get), transportB, new LcaResidencyManager(64), clock::get
            )
        ) {
            refA.set(engineA);
            refB.set(engineB);

            final byte[] chunk0 = new byte[]{10, 20, 30, 40};
            final byte[] chunk1 = new byte[]{50, 60, 70, 80};
            final byte[] chunk2Updated = new byte[]{99, 98, 97, 96};

            // Owner shard-a holds 3 chunks in region (0, 0)
            engineA.setLcaRegionChunkSource((worldId, cat, rx, rz) -> Map.of(
                0, chunk0,
                1, chunk1,
                2, chunk2Updated
            ));

            final List<GoldLeafShardPeerTransport.LcaChunkDelta> receivedOnB = new ArrayList<>();
            engineB.setLcaChunkDeltaListener(receivedOnB::add);

            // Requester shard-b already has identical chunk 0 & chunk 1, but stale chunk 2
            final Map<Integer, Long> localHashesOnB = Map.of(
                0, GoldLeafShardPeerTransport.computeContentHash64(chunk0),
                1, GoldLeafShardPeerTransport.computeContentHash64(chunk1),
                2, GoldLeafShardPeerTransport.computeContentHash64(new byte[]{1, 1, 1, 1})
            );
            assertTrue(engineB.requestRegionManifestDeltaSync(
                "shard-a", LcaResidencyManager.DEFAULT_WORLD_ID, "region", 0, 0, localHashesOnB
            ));

            // Identical chunks 0 & 1 transfer 0 B; only changed chunk 2 transfers via 0x1A
            assertEquals(2L, engineA.lcaChunksSkippedIdentical());
            assertEquals(1L, engineA.lcaChunkDeltasSent());
            assertEquals(1L, engineB.lcaChunkDeltasReceived());
            assertEquals(1, receivedOnB.size());
            assertEquals(2, receivedOnB.get(0).chunkIndex());
            assertArrayEquals(chunk2Updated, receivedOnB.get(0).chunkPayload());

            // Corrupt CRC-32C on 0x1A delta must be rejected fail-closed (S-004)
            final byte[] validDeltaFrame = GoldLeafShardPeerTransport.encodeLcaChunkDelta(
                new GoldLeafShardPeerTransport.LcaChunkDelta(
                    LcaResidencyManager.DEFAULT_WORLD_ID,
                    "region",
                    0,
                    0,
                    5,
                    GoldLeafShardPeerTransport.computeContentHash64(chunk0),
                    GoldLeafShardPeerTransport.computeCrc32c(chunk0),
                    chunk0
                )
            );
            validDeltaFrame[validDeltaFrame.length - 1] ^= 0x33;
            final long rejectedBefore = engineB.malformedFramesRejected();
            engineB.onInboundFrame("shard-a", validDeltaFrame);
            assertEquals(rejectedBefore + 1L, engineB.malformedFramesRejected(), "Corrupt 0x1A delta must fail closed");
            assertEquals(1, receivedOnB.size(), "Corrupt 0x1A delta must never reach listener");
        }
    }

    @Test
    void crashFailoverRecoversWorldDataFromColdStoreAfterLeaseExpiryAndLocalNvmeLoss(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.sharding = new GoldLeafConfig.Sharding();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "shard-a";

        final AtomicLong clock = new AtomicLong(100_000L);
        final GoldLeafShardLeaseTable leaseA = new GoldLeafShardLeaseTable("shard-a", clock::get);
        final GoldLeafShardLeaseTable leaseB = new GoldLeafShardLeaseTable("shard-b", clock::get);

        // Section (4, 0) covers chunks x=[64..79], z=[0..15] -> region r.2.0.lca
        final RegionShardFence.RegionLeaseRecord initialLease = leaseA.tryAcquireLease(
            LcaResidencyManager.DEFAULT_WORLD_ID,
            4,
            0,
            "shard-a",
            0L,
            5_000L
        );
        assertNotNull(initialLease);
        assertEquals(1L, initialLease.leaseEpoch());
        assertTrue(leaseB.applyRemoteLease(initialLease));
        RegionShardFence.register(leaseA);

        final Path coldDir = tempDir.resolve("cold-origin");
        final Path shardARegionDir = tempDir.resolve("shard-a").resolve("world").resolve("region");
        final Path shardBRegionDir = tempDir.resolve("shard-b").resolve("world").resolve("region");
        Files.createDirectories(shardARegionDir);
        Files.createDirectories(shardBRegionDir);

        final FileSystemColdRegionBlobStore coldStoreA = new FileSystemColdRegionBlobStore(coldDir);
        try (ShardedColdStorageCoordinator coordA = new ShardedColdStorageCoordinator(
            coldStoreA,
            leaseA,
            0L,
            60,
            false
        )) {
            ShardedColdStorageCoordinator.setActive(coordA);
            try (LcaRegionStorageProvider providerA = LcaRegionStorageProvider.open(
                shardARegionDir,
                cfg.storage,
                LcaResidencyManager.DEFAULT_WORLD_ID
            )) {
                final CompoundTag chunk = minimalChunkTag(65, 1);
                chunk.putString("GoldLeafFailoverMarker", "survived-sigkill-and-nvme-loss");
                providerA.write(65, 1, chunk);
                providerA.flush();
                assertEquals(1, coordA.flushDirtyRegions(), "Checkpointed region must upload to cold origin");
                assertTrue(coldStoreA.hasRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 2, 0));
            }
        }

        // Simulate abrupt SIGKILL + complete local NVMe loss on shard-a (lease never released gracefully)
        Files.deleteIfExists(shardARegionDir.resolve("r.2.0.lca"));
        assertFalse(Files.exists(shardARegionDir.resolve("r.2.0.lca")));

        // Advance clock past lease-ttl-ms -> shard-b takes over expired lease at strictly higher epoch
        clock.addAndGet(6_000L);
        final RegionShardFence.RegionLeaseRecord failoverLease = leaseB.tryAcquireLease(
            LcaResidencyManager.DEFAULT_WORLD_ID,
            4,
            0,
            "shard-b",
            0L,
            60_000L
        );
        assertNotNull(failoverLease, "Surviving shard-b must acquire expired lease after crash");
        assertEquals("shard-b", failoverLease.ownerShardId());
        assertEquals(2L, failoverLease.leaseEpoch(), "Failover lease epoch must strictly dominate crashed epoch");

        // Stale epoch=1 announcement from a rebooted shard-a must be rejected fail-closed (S-004)
        assertFalse(
            leaseB.applyRemoteLease(initialLease),
            "Stale crashed-shard lease epoch must be rejected after takeover"
        );
        assertEquals("shard-b", leaseB.getActiveLease(LcaResidencyManager.DEFAULT_WORLD_ID, 4, 0).ownerShardId());

        // Switch active node context to shard-b with empty local NVMe and dead peer hydrator
        cfg.sharding.nodeId = "shard-b";
        RegionShardFence.register(leaseB);
        final FileSystemColdRegionBlobStore coldStoreB = new FileSystemColdRegionBlobStore(coldDir);
        try (ShardedColdStorageCoordinator coordB = new ShardedColdStorageCoordinator(
            coldStoreB,
            leaseB,
            0L,
            60,
            false
        )) {
            // Peer-first hydration fails because shard-a is dead -> must fall back to ColdRegionBlobStore
            coordB.setPeerRegionHydrator((worldId, cat, rx, rz, localPath) -> false);
            ShardedColdStorageCoordinator.setActive(coordB);
            try (LcaRegionStorageProvider providerB = LcaRegionStorageProvider.open(
                shardBRegionDir,
                cfg.storage,
                LcaResidencyManager.DEFAULT_WORLD_ID
            )) {
                assertFalse(Files.exists(shardBRegionDir.resolve("r.2.0.lca")));
                final CompoundTag recovered = providerB.read(65, 1);
                assertNotNull(recovered, "Surviving shard-b must hydrate r.2.0.lca from cold store after shard-a crash");
                assertEquals(
                    "survived-sigkill-and-nvme-loss",
                    recovered.getStringOr("GoldLeafFailoverMarker", "")
                );
                assertEquals(0L, coordB.peerHydrations(), "Dead peer must not count as peer hydration");
                assertEquals(1L, coordB.coldHydrations(), "Cold origin fallback must hydrate the crashed region");
            }
        }
    }

    @Test
    void gracefulShutdownFlushesDirtyRegionForRollingUpgradeTakeover(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        cfg.sharding = new GoldLeafConfig.Sharding();
        cfg.sharding.enabled = true;
        cfg.sharding.nodeId = "shard-v1";

        final AtomicLong clock = new AtomicLong(200_000L);
        final GoldLeafShardLeaseTable leaseV1 = new GoldLeafShardLeaseTable("shard-v1", clock::get);
        final GoldLeafShardLeaseTable leaseV2 = new GoldLeafShardLeaseTable("shard-v2", clock::get);
        // Section (6, 0) covers chunks x=[96..111], z=[0..15] -> region r.3.0.lca
        final RegionShardFence.RegionLeaseRecord lease1 = leaseV1.tryAcquireLease(
            LcaResidencyManager.DEFAULT_WORLD_ID,
            6,
            0,
            "shard-v1",
            0L,
            60_000L
        );
        assertNotNull(lease1);
        assertTrue(leaseV2.applyRemoteLease(lease1));
        RegionShardFence.register(leaseV1);

        final Path coldDir = tempDir.resolve("cold-origin");
        final Path v1RegionDir = tempDir.resolve("shard-v1").resolve("world").resolve("region");
        final Path v2RegionDir = tempDir.resolve("shard-v2").resolve("world").resolve("region");
        Files.createDirectories(v1RegionDir);
        Files.createDirectories(v2RegionDir);

        // Write on shard-v1 WITHOUT manual flushDirtyRegions(); close() must flush synchronously (RPO = 0)
        final FileSystemColdRegionBlobStore coldStoreV1 = new FileSystemColdRegionBlobStore(coldDir);
        final ShardedColdStorageCoordinator coordV1 = new ShardedColdStorageCoordinator(
            coldStoreV1,
            leaseV1,
            0L,
            60,
            false
        );
        ShardedColdStorageCoordinator.setActive(coordV1);
        try (LcaRegionStorageProvider providerV1 = LcaRegionStorageProvider.open(
            v1RegionDir,
            cfg.storage,
            LcaResidencyManager.DEFAULT_WORLD_ID
        )) {
            final CompoundTag chunk = minimalChunkTag(97, 2);
            chunk.putString("UpgradeGeneration", "v1-before-drain");
            providerV1.write(97, 2, chunk);
            providerV1.flush();
        }
        assertFalse(
            coldStoreV1.hasRegion(LcaResidencyManager.DEFAULT_WORLD_ID, "region", 3, 0),
            "Region should still be pending upload prior to graceful shutdown"
        );
        coordV1.close();
        assertEquals(1L, coordV1.coldUploads(), "Graceful close() must synchronously flush dirty region to cold store");

        // Rolling upgrade takeover on shard-v2 at epoch=2 with empty local NVMe
        final RegionShardFence.RegionLeaseRecord lease2 = leaseV2.tryAcquireLease(
            LcaResidencyManager.DEFAULT_WORLD_ID,
            6,
            0,
            "shard-v2",
            lease1.leaseEpoch(),
            60_000L
        );
        assertNotNull(lease2);
        assertEquals(2L, lease2.leaseEpoch());
        cfg.sharding.nodeId = "shard-v2";
        RegionShardFence.register(leaseV2);

        final FileSystemColdRegionBlobStore coldStoreV2 = new FileSystemColdRegionBlobStore(coldDir);
        try (ShardedColdStorageCoordinator coordV2 = new ShardedColdStorageCoordinator(
            coldStoreV2,
            leaseV2,
            0L,
            60,
            false
        )) {
            ShardedColdStorageCoordinator.setActive(coordV2);
            try (LcaRegionStorageProvider providerV2 = LcaRegionStorageProvider.open(
                v2RegionDir,
                cfg.storage,
                LcaResidencyManager.DEFAULT_WORLD_ID
            )) {
                final CompoundTag hydrated = providerV2.read(97, 2);
                assertNotNull(hydrated, "shard-v2 must hydrate r.3.0.lca flushed by shard-v1 graceful shutdown");
                assertEquals("v1-before-drain", hydrated.getStringOr("UpgradeGeneration", ""));

                // Post-upgrade write on shard-v2 must succeed and upload back to cold origin
                hydrated.putString("UpgradeGeneration", "v2-after-takeover");
                providerV2.write(97, 2, hydrated);
                providerV2.flush();
                assertEquals(1, coordV2.flushDirtyRegions());
                assertEquals(1L, coordV2.coldHydrations());
                assertEquals(1L, coordV2.coldUploads());
            }
        }
    }

    private static CompoundTag minimalChunkTag(final int chunkX, final int chunkZ) {
        final CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", 4189);
        tag.putInt("xPos", chunkX);
        tag.putInt("zPos", chunkZ);
        tag.putString("Status", "minecraft:full");
        return tag;
    }
}
