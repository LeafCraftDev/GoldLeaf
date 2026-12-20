package dev.leafcraft.goldleaf.storagedaemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.CaptureMode;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link StorageDaemonConfig}, {@link StorageDaemonLock}, and
 * {@link SingleSegmentChunkWal} ({@code goldleaf-ADR-043} {@code STORAGE-03}, {@code STORAGE-04},
 * {@code STORAGE-05}, {@code STORAGE-07}, {@code S-002}, {@code S-004}).
 */
class SingleSegmentChunkWalTest {

    @Test
    void tomlConfigParsesAndEnforcesFailClosedBounds(@TempDir final Path tempDir) throws IOException {
        final String toml = """
            [daemon]
            node-id = "shard-2"
            locale-group = "us-east"
            cluster-secret-env = "TEST_SECRET_ENV"
            bind-host = "127.0.0.1"
            storage-port = 25586
            local-ipc-socket = ".goldleaf-storage.sock"
            storage-root = "%s"
            offline-region-policy = "storage-daemon-offline-patch"

            [wal]
            segment-max-mb = 64
            preallocate-segments = false
            flush-batch-kb = 1024
            replica-sync-interval-sec = 30
            compact-region-mb = 4.0
            deduplicate-on-compact = true
            max-retained-segments = 4

            [raid]
            mode = "hybrid"
            replication-factor = 2
            ec-data-shards = 2
            ec-parity-shards = 1
            replica-write-max-mbps = 16
            storage-heartbeat-interval-ms = 5000
            storage-suspect-timeout-ms = 30000
            storage-heal-grace-sec = 600

            [peers]
            shard-1 = "192.168.2.2:25586"
            quicksilver-seeds = ["192.168.2.2:25585"]

            [history.snapshots]
            enabled = true
            archive-root = "history/snapshots"
            hot-epoch-interval-seconds = 300
            flush-batch-kb = 1024

            [history.actions]
            enabled = true
            archive-root = "history/actions"
            capture-mode = "strict"
            link-snapshots = true
            sidecar-mode = "bloom-full"
            """.formatted(tempDir.toString().replace("\\", "\\\\"));

        final StorageDaemonConfig cfg = StorageDaemonConfig.parse(
            toml,
            k -> "TEST_SECRET_ENV".equals(k) ? "super-secret-key" : null
        );
        assertEquals("shard-2", cfg.daemon().nodeId());
        assertEquals("super-secret-key", cfg.daemon().clusterSecret());
        assertEquals("storage-daemon-offline-patch", cfg.daemon().offlineRegionPolicy());
        assertFalse(cfg.wal().preallocateSegments());
        assertEquals(1024, cfg.wal().flushBatchKb());
        assertEquals(Map.of("shard-1", "192.168.2.2:25586"), cfg.peers().staticPeers());
        assertEquals(List.of("192.168.2.2:25585"), cfg.peers().quicksilverSeeds());
        assertTrue(cfg.snapshots().enabled());
        assertTrue(cfg.actions().enabled());
        assertEquals(CaptureMode.STRICT, cfg.actions().captureMode());
        assertEquals(SidecarMode.BLOOM_4B, cfg.actions().sidecarMode());

        // Fail-closed: missing secret
        assertThrows(IllegalArgumentException.class, () -> StorageDaemonConfig.parse(toml, k -> null));
        // Fail-closed: flush-batch-kb < 256 (ADR-043 E3-A WAF guard)
        assertThrows(
            IllegalArgumentException.class,
            () -> StorageDaemonConfig.parse(toml.replace("flush-batch-kb = 1024", "flush-batch-kb = 64"), k -> "s")
        );
        // Fail-closed: storage-suspect-timeout-ms < 2 * heartbeat
        assertThrows(
            IllegalArgumentException.class,
            () -> StorageDaemonConfig.parse(
                toml.replace("storage-suspect-timeout-ms = 30000", "storage-suspect-timeout-ms = 8000"),
                k -> "s"
            )
        );
        // Fail-closed: invalid offline-region-policy
        assertThrows(
            IllegalArgumentException.class,
            () -> StorageDaemonConfig.parse(
                toml.replace("storage-daemon-offline-patch", "unsafe-overwrite"),
                k -> "s"
            )
        );
    }

    @Test
    void storageDaemonLockPreventsDualWriterAndReleasesCleanly(@TempDir final Path tempDir) throws IOException {
        assertFalse(StorageDaemonLock.isLocked(tempDir));
        try (StorageDaemonLock lock = StorageDaemonLock.acquire(tempDir)) {
            assertTrue(lock.isHeld());
            assertTrue(StorageDaemonLock.isLocked(tempDir));
            assertThrows(IllegalStateException.class, () -> StorageDaemonLock.acquire(tempDir));
        }
        assertFalse(StorageDaemonLock.isLocked(tempDir));
        try (StorageDaemonLock reacquired = StorageDaemonLock.acquire(tempDir)) {
            assertTrue(reacquired.isHeld());
        }
    }

    @Test
    void coalescedFdatasyncRotationAndTornTailRecovery(@TempDir final Path tempDir) throws IOException {
        final StorageDaemonConfig.WalSection walCfg =
            new StorageDaemonConfig.WalSection(1, false, 256, 30, 4.0D, true, 4);
        final long baseMs = 1_700_000_000_000L;

        try (SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(tempDir, walCfg)) {
            // Small records well under 256 KiB flush floor and within 30 s window: 0 per-chunk fsyncs!
            final byte[] small = "chunk-delta-payload".getBytes(StandardCharsets.UTF_8);
            final long s1 = wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 5, 111L, small, baseMs);
            final long s2 = wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 5, 222L, small, baseMs + 1_000L);
            assertEquals(1L, s1);
            assertEquals(2L, s2);
            assertEquals(0L, wal.fdatasyncCount(), "Per-chunk fsync prohibited by STORAGE-04");
            // Deduplicated latest pointer keeps highest walSeq
            final var ptr = wal.latestChunkPointer("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 5);
            assertNotNull(ptr);
            assertEquals(2L, ptr.walSeq());
            assertEquals(222L, ptr.contentHash64());

            // Exceed 256 KiB flush threshold -> triggers coalesced fdatasync
            final byte[] big = new byte[300 * 1024];
            for (int i = 0; i < big.length; i++) {
                big[i] = (byte) (i * 31);
            }
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 6, 333L, big, baseMs + 2_000L);
            assertEquals(1L, wal.fdatasyncCount());

            // Segment file is NOT preallocated to 1 MiB (actual size < 400 KiB)
            final Path seg1 = tempDir.resolve("wal/seg-00000001.wal");
            assertTrue(Files.size(seg1) < 400 * 1024, "Segment must not be preallocated (STORAGE-04)");

            // Push past 1 MiB segmentMaxMb -> rotates to seg-00000002.wal
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 7, 444L, big, baseMs + 3_000L);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 8, 555L, big, baseMs + 4_000L);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 9, 666L, big, baseMs + 5_000L);
            assertTrue(wal.activeSegmentId() >= 2L);
            assertTrue(wal.segmentCount() >= 2);
        }

        // Inject torn trailing garbage into active segment (simulating power loss mid-append, STORAGE-07)
        final Path seg2 = tempDir.resolve("wal/seg-00000002.wal");
        final long cleanLen = Files.size(seg2);
        try (FileChannel ch = FileChannel.open(seg2, StandardOpenOption.WRITE)) {
            ch.position(cleanLen);
            ch.write(ByteBuffer.wrap(new byte[] {0x47, 0x57, 0x41, 0x4C, 0, 0, 0, 99, 1, 2, 3, 4, 5}));
        }

        try (SingleSegmentChunkWal recovered = SingleSegmentChunkWal.open(tempDir, walCfg)) {
            assertEquals(1, recovered.recoveryReport().truncatedTails());
            assertEquals(6L, recovered.recoveryReport().recordsRecovered());
            assertEquals(cleanLen, Files.size(seg2), "Torn tail must be truncated cleanly (STORAGE-07)");

            final List<SingleSegmentChunkWal.WalRecord> all = recovered.readRecordsAfter(0L, 100);
            assertEquals(6, all.size());
            assertArrayEquals("chunk-delta-payload".getBytes(StandardCharsets.UTF_8), all.get(0).payload());

            // Cursor-safe reclamation: reclaiming up to seq 1 does not unlink seg1 (maxSeq > 1),
            // reclaiming up to seq 6 unlinks rotated seg1 while keeping active seg2.
            assertEquals(0, recovered.reclaimSegmentsUpTo(1L));
            assertEquals(1, recovered.reclaimSegmentsUpTo(6L));
            assertEquals(1, recovered.segmentCount());
        }
    }
}
