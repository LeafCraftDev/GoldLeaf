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
