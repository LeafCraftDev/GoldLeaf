package dev.leafcraft.goldleaf.storagedaemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link DaemonPitrArchiver} ({@code goldleaf-ADR-054} {@code PITR-01..06},
 * {@code REQ-GL-STOR-010}, {@code S-002}, {@code S-004}).
 */
class DaemonPitrArchiverTest {

    @Test
    void ingestsWalChunksAndPlayerdataRejectsStaleLeasesAndResumesCursor(@TempDir final Path tempDir)
        throws IOException {
        final StorageDaemonConfig base = StorageDaemonConfig.defaults("storage-1", "test-secret", tempDir);
        final StorageDaemonConfig cfg = new StorageDaemonConfig(
            base.daemon(),
            base.wal(),
            base.raid(),
            base.peers(),
            new StorageDaemonConfig.SnapshotsSection(
                true, "history/snapshots", 300, 24, 60, 14, 30, 64, 16, 1024, 128, 0.40D, true, false
            ),
            base.actions()
        );

        final int[][] secEpoch1 = makeSections(1, 0, 5);
        final int[][] secEpoch2 = makeSections(1, 0, 9);
        final int[][] secStale = makeSections(1, 0, 99);
        final long t1 = 1_700_000_000_000L;
        final long t2 = 1_700_000_300_000L;

        final long ep1Id;
        final long ep2Id;
        try (StorageDaemonLock lock = StorageDaemonLock.acquire(tempDir);
             SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(tempDir, cfg.wal());
             DaemonPitrArchiver archiver = new DaemonPitrArchiver(cfg, lock, wal)) {

            // Append chunk (0,0) from shard-a at leaseEpoch=2 + playerdata Layer 3
            final byte[] p1 = DaemonPitrArchiver.encodeWalVoxelPayload("shard-a", 2L, 100L, secEpoch1);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                LcpArchiveFormat.contentHash64(p1, 0, p1.length), p1, t1);

            final byte[] pd1 = DaemonPitrArchiver.encodeWalLayerNbtPayload(
                "shard-a", 2L, 100L, LcpArchiveFormat.LAYER_PLAYERDATA, 7,
                Map.of("inventory", "diamond_sword:1".getBytes(StandardCharsets.UTF_8))
            );
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_PLAYERDATA, 0, 0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                LcpArchiveFormat.contentHash64(pd1, 0, pd1.length), pd1, t1);
            wal.flushIfDirty(t1);

            final var r1 = archiver.archivePendingFromWal(t1, EpochTier.HOT, 128);
            assertEquals(2, r1.walRecordsConsumed());
            assertEquals(0, r1.staleLeaseRecordsRejected());
            assertNotNull(r1.committedEpoch());
            ep1Id = r1.committedEpoch().epochId();

            // Cutover to shard-b at leaseEpoch=3, then stale late frame from shard-a at leaseEpoch=2
            final byte[] p2 = DaemonPitrArchiver.encodeWalVoxelPayload("shard-b", 3L, 200L, secEpoch2);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                LcpArchiveFormat.contentHash64(p2, 0, p2.length), p2, t2);
            final byte[] pStale = DaemonPitrArchiver.encodeWalVoxelPayload("shard-a", 2L, 150L, secStale);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                LcpArchiveFormat.contentHash64(pStale, 0, pStale.length), pStale, t2);
            wal.flushIfDirty(t2);

            final var r2 = archiver.archivePendingFromWal(t2, EpochTier.HOT, 128);
            assertEquals(2, r2.walRecordsConsumed());
            assertEquals(1, r2.staleLeaseRecordsRejected(), "Stale pre-cutover leaseEpoch must fail closed (PITR-05)");
            assertNotNull(r2.committedEpoch());
            ep2Id = r2.committedEpoch().epochId();

            // Verify L_inf = 0 exact checkout parity & zero-Zstd verify report
            final int[][] out1 = archiver.checkoutChunkVoxels("minecraft:overworld", 0, 0, ep1Id);
            final int[][] out2 = archiver.checkoutChunkVoxels("minecraft:overworld", 0, 0, ep2Id);
            assertNotNull(out1);
            assertNotNull(out2);
            assertEquals(5, out1[4][0]);
            assertEquals(9, out2[4][0]); // stale 99 rejected!

            final Map<String, byte[]> checkedPd = archiver.checkoutLayerNbt(
                LcpArchiveFormat.LAYER_PLAYERDATA, "minecraft:overworld", 0, 0, 7, ep1Id
            );
            assertNotNull(checkedPd);
            assertArrayEquals("diamond_sword:1".getBytes(StandardCharsets.UTF_8), checkedPd.get("inventory"));

            final var diff = archiver.diffBox("minecraft:overworld", ep1Id, ep2Id, 0, 0, 0, 15, 15, 15);
            assertEquals(1, diff.diffs().size());
            assertEquals(5, diff.diffs().get(0).oldState());
            assertEquals(9, diff.diffs().get(0).newState());

            final var verify = archiver.verify();
            assertTrue(verify.healthy());
            assertEquals(0, verify.forbiddenMagicDetections());

            // Default offline-region-policy="reject" refuses offline patch fail-closed
            final var denied = archiver.applyOfflinePatch(
                UUID.randomUUID(), "minecraft:overworld", 0, 0, 3L, Map.of(0, secEpoch1), t2 + 1000L
            );
            assertEquals(DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, denied.statusCode());
        }

        // Reopen: pitr-wal-cursor.meta persists lastArchivedWalSeq=4 and region leaseEpoch=3
        final StorageDaemonConfig patchEnabledCfg = new StorageDaemonConfig(
            new StorageDaemonConfig.DaemonSection(
                "storage-1", "default", "GOLDLEAF_CLUSTER_SECRET", "test-secret",
                "127.0.0.1", 25586, tempDir.resolve(".goldleaf-storage.sock").toString(),
                tempDir.toString(), "storage-daemon-offline-patch", 30_000L
            ),
            cfg.wal(), cfg.raid(), cfg.peers(), cfg.snapshots(), cfg.actions()
        );
        try (StorageDaemonLock lock = StorageDaemonLock.acquire(tempDir);
             SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(tempDir, patchEnabledCfg.wal());
             DaemonPitrArchiver reopened = new DaemonPitrArchiver(patchEnabledCfg, lock, wal)) {

            assertEquals(4L, reopened.lastArchivedWalSeq());
            final var emptyCycle = reopened.archivePendingFromWal(t2 + 2_000L, EpochTier.HOT, 128);
            assertEquals(0, emptyCycle.walRecordsConsumed());
            assertNull(emptyCycle.committedEpoch());

            // Offline patch with stale lastKnownLeaseEpoch=2 (< observed 3) fails closed with STATUS_LEASE_FENCED
            final var fenced = reopened.applyOfflinePatch(
                UUID.randomUUID(), "minecraft:overworld", 0, 0, 2L, Map.of(0, secEpoch1), t2 + 3_000L
            );
            assertEquals(DaemonHistoryWireCodec.STATUS_LEASE_FENCED, fenced.statusCode());

            // Offline patch with current leaseEpoch=3 succeeds and records pre-op undoId
            final UUID undoId = UUID.randomUUID();
            final var applied = reopened.applyOfflinePatch(
                undoId, "minecraft:overworld", 0, 0, 3L, Map.of(0, secEpoch1), t2 + 4_000L
            );
            assertEquals(DaemonHistoryWireCodec.STATUS_OK, applied.statusCode());
            assertTrue(applied.undoEpochId() > 0L);
            assertEquals(applied.undoEpochId(), reopened.resolveUndoEpochId(undoId));
            final int[][] latest = reopened.checkoutChunkVoxels("minecraft:overworld", 0, 0, reopened.latestEpochId());
            assertNotNull(latest);
            assertEquals(5, latest[4][0]);
        }
    }

    private static int[][] makeSections(final int fill, final int yzx, final int specialState) {
        final int[][] secs = new int[24][4096];
        for (int s = 0; s < 24; s++) {
            Arrays.fill(secs[s], fill);
        }
        secs[4][yzx] = specialState;
        return secs;
    }
}
