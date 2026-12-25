package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 deterministic verification suite for {@link RegionWalCompactor} covering
 * {@code STORAGE-03}, {@code STORAGE-05}, {@code STORAGE-06}, {@code S-002}, and {@code S-004}.
 *
 * @governedBy goldleaf-ADR-043
 * @trace REQ-GL-SHARD-008, S-002, S-004
 */
final class RegionWalCompactorTest {

    @Test
    void deduplicatesHotChunksByLatestWalSeqAndRoundTripsViaAnvilApi(final @TempDir Path tempDir) throws Exception {
        final StorageDaemonConfig cfg = buildConfig(tempDir, 1.0D, 16, 4);
        final byte[] v1Nbt = buildMinimalChunkNbt(0, 0, "minecraft:stone", 10L);
        final byte[] v2Nbt = buildMinimalChunkNbt(0, 0, "minecraft:diamond_block", 20L);
        final byte[] otherChunkNbt = buildMinimalChunkNbt(1, 0, "minecraft:oak_planks", 30L);
        final byte[] deflatedV2 = deflate(v2Nbt);

        try (StorageDaemonLock lock = StorageDaemonLock.acquire(cfg.resolvedStorageRoot());
             SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(cfg.resolvedStorageRoot(), cfg.wal());
             RegionWalCompactor compactor = new RegionWalCompactor(cfg, lock, wal)) {
            final long now = 1_700_000_000_000L;
            // Write two versions of chunk (0,0) and one of (1,0): latest walSeq (deflated v2) must win.
            wal.append("world", "region", 0, 0, 0, DaemonStorageWireCodec.computeContentHash64(v1Nbt), v1Nbt, now);
            wal.append(
                "world", "region", 0, 0, 0,
                DaemonStorageWireCodec.computeContentHash64(deflatedV2), deflatedV2, now + 10L
            );
            wal.append(
                "world", "region", 0, 0, 1,
                DaemonStorageWireCodec.computeContentHash64(otherChunkNbt), otherChunkNbt, now + 20L
            );

            // Below compact-region-mb (1.0 MiB): size-triggered compaction must NOT fire (STORAGE-05).
            assertTrue(compactor.compactEligibleRegions().isEmpty());

            // Explicit wake-triggered compaction deduplicates 3 WAL records into 2 unique chunks.
            final RegionWalCompactor.CompactionResult result =
                compactor.compactRegion("world", "region", 0, 0, true);
            assertFalse(result.throttled());
            assertEquals(2, result.uniqueChunksApplied());
            assertEquals(3L, result.compactedUpToWalSeq());
            assertEquals(1, compactor.warmRegionCount());
            assertTrue(
                DaemonStorageWireCodec.mayContainWarmRegion(
                    compactor.buildWarmRegionBloom(), "world", "region", 0, 0
                )
            );

            // Verify byte-valid .lca archive readable via anvil-api LcaRegionFileStorage.
            final Path replicaDir = compactor.resolveReplicaPath("world", "region", 0, 0).getParent();
            assertNotNull(replicaDir);
            try (LcaRegionFileStorage reader = new LcaRegionFileStorage(replicaDir)) {
                final byte[] read0 = reader.readChunkNbtBytes(0, 0);
                final byte[] read1 = reader.readChunkNbtBytes(1, 0);
                assertNotNull(read0);
                assertNotNull(read1);
                assertTrue(containsAscii(read0, "minecraft:diamond_block"));
                assertFalse(containsAscii(read0, "minecraft:stone"));
                assertTrue(containsAscii(read1, "minecraft:oak_planks"));
            }

            // RegionManifest must include both chunks and merge newer WAL entries seamlessly.
            final RegionWalCompactor.RegionManifest manifest = compactor.buildRegionManifest("world", "region", 0, 0);
            assertEquals(2, manifest.chunkIndices().length);
        }
    }

    @Test
    void enforcesSizeTriggeredCompactionAndTokenBucketWriteCeiling(final @TempDir Path tempDir) throws Exception {
        final StorageDaemonConfig cfg = buildConfig(tempDir, 1.0D, 1, 4);
        final AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        final byte[] paddedNbt = buildPaddedChunkNbt(0, 0, 600_000);

        try (StorageDaemonLock lock = StorageDaemonLock.acquire(cfg.resolvedStorageRoot());
             SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(cfg.resolvedStorageRoot(), cfg.wal());
             RegionWalCompactor compactor = new RegionWalCompactor(cfg, lock, wal, fakeNanos::get)) {
            final long now = 1_700_000_100_000L;
            // Region (0,0) crosses 1.0 MiB threshold (2 * 600 KiB > 1 MiB) -> eligible!
            wal.append("world", "region", 0, 0, 0, DaemonStorageWireCodec.computeContentHash64(paddedNbt), paddedNbt, now);
            wal.append("world", "region", 0, 0, 1, DaemonStorageWireCodec.computeContentHash64(paddedNbt), paddedNbt, now);
            // Region (1,0) also crosses 1.0 MiB threshold -> second region should throttle at 1 MiB/s ceiling.
            wal.append("world", "region", 1, 0, 0, DaemonStorageWireCodec.computeContentHash64(paddedNbt), paddedNbt, now);
            wal.append("world", "region", 1, 0, 1, DaemonStorageWireCodec.computeContentHash64(paddedNbt), paddedNbt, now);

            final List<RegionWalCompactor.CompactionResult> pass1 = compactor.compactEligibleRegions();
            assertEquals(2, pass1.size());
            assertFalse(pass1.get(0).throttled());
            assertTrue(pass1.get(1).throttled());
            assertEquals(1L, compactor.totalCompactionsThrottled());

            // Advance virtual clock by 2 seconds to refill 1 MiB/s token bucket -> second region compacts cleanly.
            fakeNanos.addAndGet(2_000_000_000L);
            final List<RegionWalCompactor.CompactionResult> pass2 = compactor.compactEligibleRegions();
            assertEquals(1, pass2.size());
            assertFalse(pass2.get(0).throttled());
            assertEquals(2, pass2.get(0).uniqueChunksApplied());
        }
    }

    @Test
    void enforcesLockFencedPromoteDemoteAndPathTraversalFailClosed(final @TempDir Path tempDir) throws Exception {
        final StorageDaemonConfig cfg = buildConfig(tempDir, 4.0D, 16, 4);
        final byte[] chunkNbt = buildMinimalChunkNbt(3, 4, "minecraft:emerald_block", 99L);
        final Path activeFile = tempDir.resolve("active-world/region/r.0.0.lca");

        final StorageDaemonLock lock = StorageDaemonLock.acquire(cfg.resolvedStorageRoot());
        try (SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(cfg.resolvedStorageRoot(), cfg.wal());
             RegionWalCompactor compactor = new RegionWalCompactor(cfg, lock, wal)) {
            final int idx = (4 << 5) | 3;
            wal.append(
                "world", "region", 0, 0, idx,
                DaemonStorageWireCodec.computeContentHash64(chunkNbt), chunkNbt, 1_700_000_200_000L
            );

            // Promote compacts WAL and atomically hands off to active-world path (STORAGE-03).
            final RegionWalCompactor.PromotionResult promoted =
                compactor.promoteRegion("world", "region", 0, 0, activeFile);
            assertTrue(promoted.promotedLocal());
            assertEquals(1, promoted.chunksCompacted());
            assertTrue(promoted.bytesCopied() > 0L);
            assertTrue(Files.isRegularFile(activeFile));
            assertArrayEquals(Files.readAllBytes(promoted.replicaPath()), Files.readAllBytes(activeFile));

            // Demote atomically absorbs quiescent active file into replicas/ (STORAGE-03).
            final RegionWalCompactor.DemotionResult demoted =
                compactor.demoteRegion("world", "region", 0, 0, activeFile);
            assertTrue(demoted.demoted());
            assertEquals(1, demoted.manifestChunkCount());

            // Fail-closed path traversal rejection (S-004).
            assertThrows(
                IllegalArgumentException.class,
                () -> compactor.resolveReplicaPath("../escape", "region", 0, 0)
            );

            // Releasing .goldleaf-storage.lock must fail-closed any subsequent compaction/handoff (STORAGE-03).
            lock.close();
            assertThrows(
                IllegalStateException.class,
                () -> compactor.promoteRegion("world", "region", 0, 0, activeFile)
            );
        } finally {
            lock.close();
        }
    }

    private static StorageDaemonConfig buildConfig(
        final Path root,
        final double compactRegionMb,
        final int maxMbps,
        final int maxRetainedSegs
    ) {
        final StorageDaemonConfig base = StorageDaemonConfig.defaults("shard-1", "test-secret", root.resolve("storage"));
        return new StorageDaemonConfig(
            new StorageDaemonConfig.DaemonSection(
                "shard-1", "us-east", "GOLDLEAF_CLUSTER_SECRET", "test-secret",
                "127.0.0.1", 25586, root.resolve("ipc.sock").toString(),
                root.resolve("storage").toString(), "reject", 30_000L
            ),
            new StorageDaemonConfig.WalSection(1, false, 256, 30, compactRegionMb, true, maxRetainedSegs),
            new StorageDaemonConfig.RaidSection("raid1", 2, 2, 1, maxMbps, 5_000, 30_000, 600),
            new StorageDaemonConfig.PeersSection(Map.of(), List.of()),
            base.snapshots(),
            base.actions()
        );
    }

    static byte[] buildMinimalChunkNbt(
        final int chunkX,
        final int chunkZ,
        final String blockName,
        final long lastUpdate
    ) throws IOException {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeByte(0x0A); // TAG_Compound root
            out.writeUTF("");
            writeIntTag(out, "DataVersion", 4671);
            writeIntTag(out, "xPos", chunkX);
            writeIntTag(out, "zPos", chunkZ);
            writeIntTag(out, "yPos", -4);
            writeLongTag(out, "LastUpdate", lastUpdate);
            writeLongTag(out, "InhabitedTime", 1L);
            writeStringTag(out, "Status", "minecraft:full");

            // sections: TAG_List of TAG_Compound (1 uniform section at Y=0)
            out.writeByte(0x09);
            out.writeUTF("sections");
            out.writeByte(0x0A);
            out.writeInt(1);
            out.writeByte(0x01); // TAG_Byte Y
            out.writeUTF("Y");
            out.writeByte(0);

            out.writeByte(0x0A); // block_states compound
            out.writeUTF("block_states");
            out.writeByte(0x09); // palette list
            out.writeUTF("palette");
            out.writeByte(0x0A);
            out.writeInt(1);
            writeStringTag(out, "Name", blockName);
            out.writeByte(0x00); // end palette entry
            out.writeByte(0x00); // end block_states

            out.writeByte(0x0A); // biomes compound
            out.writeUTF("biomes");
            out.writeByte(0x09); // palette list
            out.writeUTF("palette");
            out.writeByte(0x08); // TAG_String
            out.writeInt(1);
            out.writeUTF("minecraft:plains");
            out.writeByte(0x00); // end biomes

            out.writeByte(0x00); // end section compound
            out.writeByte(0x00); // end root compound
        }
        return baos.toByteArray();
    }

    private static byte[] buildPaddedChunkNbt(final int chunkX, final int chunkZ, final int padBytes) throws IOException {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(padBytes + 256);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeByte(0x0A);
            out.writeUTF("");
            writeIntTag(out, "DataVersion", 4671);
            writeIntTag(out, "xPos", chunkX);
            writeIntTag(out, "zPos", chunkZ);
            writeIntTag(out, "yPos", -4);
            writeLongTag(out, "LastUpdate", 1L);
            writeStringTag(out, "Status", "minecraft:full");
            out.writeByte(0x07); // TAG_Byte_Array padding payload preserved losslessly in residual NBT
            out.writeUTF("goldleaf_pad");
            out.writeInt(padBytes);
            final byte[] pad = new byte[padBytes];
            Arrays.fill(pad, (byte) 0x5A);
            out.write(pad);
            out.writeByte(0x00);
        }
        return baos.toByteArray();
    }

    private static void writeIntTag(final DataOutputStream out, final String name, final int val) throws IOException {
        out.writeByte(0x03);
        out.writeUTF(name);
        out.writeInt(val);
    }

    private static void writeLongTag(final DataOutputStream out, final String name, final long val) throws IOException {
        out.writeByte(0x04);
        out.writeUTF(name);
        out.writeLong(val);
    }

    private static void writeStringTag(
        final DataOutputStream out,
        final String name,
        final String val
    ) throws IOException {
        out.writeByte(0x08);
        out.writeUTF(name);
        out.writeUTF(val);
    }

    private static byte[] deflate(final byte[] raw) throws IOException {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length);
        try (DeflaterOutputStream def = new DeflaterOutputStream(baos)) {
            def.write(raw);
        }
        return baos.toByteArray();
    }

    private static boolean containsAscii(final byte[] haystack, final String needle) {
        final byte[] target = needle.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i <= haystack.length - target.length; i++) {
            for (int j = 0; j < target.length; j++) {
                if (haystack[i + j] != target[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
