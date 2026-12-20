package dev.leafcraft.goldleaf.storagedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.CaptureMode;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link DaemonAuditArchiver} ({@code goldleaf-ADR-055} {@code AUDIT-01..07},
 * {@code REQ-GL-STOR-011}, {@code S-002}, {@code S-004}).
 */
class DaemonAuditArchiverTest {

    @Test
    void stateLinkedElisionConflictCheckBridgeMaterializationAndPurge(@TempDir final Path tempDir)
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
            new StorageDaemonConfig.ActionsSection(
                true, "history/actions", CaptureMode.STRICT, true, 300, 30, 64, 16, 1024, SidecarMode.BLOOM_4B, 24
            )
        );

        final long t1 = 1_700_000_000_000L;
        final long t2 = 1_700_000_300_000L;

        try (StorageDaemonLock lock = StorageDaemonLock.acquire(tempDir);
             SingleSegmentChunkWal wal = SingleSegmentChunkWal.open(tempDir, cfg.wal());
             DaemonPitrArchiver pitr = new DaemonPitrArchiver(cfg, lock, wal);
             DaemonAuditArchiver audit = new DaemonAuditArchiver(cfg, lock, wal, pitr)) {

            // Snapshot boundary ep1 -> ep2 with distinct state transitions so minimax StateLinked beats Solo on bytes
            final int[][] s1 = new int[24][4096];
            final int[][] s2 = new int[24][4096];
            for (int i = 0; i < 24; i++) {
                Arrays.fill(s1[i], 1);
                Arrays.fill(s2[i], 1);
            }
            s1[4][0] = 3;
            s2[4][0] = 4;
            for (int k = 1; k <= 12; k++) {
                s1[4][k] = 5_000 + k * 13;
                s2[4][k] = 9_000 + k * 17;
            }

            final byte[] p1 = DaemonPitrArchiver.encodeWalVoxelPayload("shard-1", 2L, 10L, s1);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                LcpArchiveFormat.contentHash64(p1, 0, p1.length), p1, t1);
            final long ep1 = pitr.archivePendingFromWal(t1, EpochTier.HOT, 64).committedEpoch().epochId();

            final byte[] p2 = DaemonPitrArchiver.encodeWalVoxelPayload("shard-1", 2L, 20L, s2);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                LcpArchiveFormat.contentHash64(p2, 0, p2.length), p2, t2);
            final long ep2 = pitr.archivePendingFromWal(t2, EpochTier.HOT, 64).committedEpoch().epochId();

            // Append audit batch matching boundary transitions plus a later edit by actor 8 at (0,0,0) tick 250
            final List<AuditEvent> events = new java.util.ArrayList<>();
            events.add(new AuditEvent(100L, "minecraft:overworld", 0, 0, 0, 7, LcauArchiveFormat.ACTION_BLOCK_PLACE, 3, 4, 0, null, 55L));
            for (int k = 1; k <= 12; k++) {
                events.add(new AuditEvent(
                    100L + k, "minecraft:overworld", k, 0, 0, 7,
                    LcauArchiveFormat.ACTION_BLOCK_CHANGE, 5_000 + k * 13, 9_000 + k * 17, 0, null, 60L + k
                ));
            }
            events.add(new AuditEvent(250L, "minecraft:overworld", 0, 0, 0, 8, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 4, 9, 0, null, 56L));
            final byte[] auditPayload = DaemonAuditArchiver.encodeWalAuditBatch("shard-1", 2L, ep1, ep2, events);
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_AUDIT_BATCH, 0, 0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                LcpArchiveFormat.contentHash64(auditPayload, 0, auditPayload.length), auditPayload, t2);

            // Also append a stale leaseEpoch=1 batch that must be rejected fail-closed
            final byte[] staleAudit = DaemonAuditArchiver.encodeWalAuditBatch(
                "shard-old", 1L, ep1, ep2,
                List.of(new AuditEvent(110L, "minecraft:overworld", 1, 0, 1, 9, LcauArchiveFormat.ACTION_BLOCK_BREAK, 1, 0, 0, null, 0L))
            );
            wal.append("minecraft:overworld", SingleSegmentChunkWal.CAT_AUDIT_BATCH, 0, 0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                LcpArchiveFormat.contentHash64(staleAudit, 0, staleAudit.length), staleAudit, t2);
            wal.flushIfDirty(t2);

            final var cycle = audit.archivePendingFromWal(64);
            assertEquals(1, cycle.staleLeaseRecordsRejected());
            assertEquals(1, cycle.segmentsAppended());
            assertEquals(14, cycle.eventsArchived());
            assertTrue(cycle.oldStatesElided() > 0, "Expected ADR-054 state-linked old-state elision");
            assertTrue(audit.pinnedPitrEpochIds().contains(ep1));
            assertTrue(audit.pinnedPitrEpochIds().contains(ep2));

            // Point inspect returns both valid events (stale actor 9 excluded)
            final var inspected = audit.inspectBlock("minecraft:overworld", 0, 0, 0, 0L, 1000L, false);
            assertEquals(2, inspected.events().size());
            assertEquals(3, inspected.events().get(0).oldState());
            assertEquals(4, inspected.events().get(0).newState());

            // HQ_OP_CONFLICT_CHECK detects actor 8's later mutation at tick 250 > 100
            final var ccResp = audit.evaluateConflictCheck(new DaemonHistoryWireCodec.ConflictCheckRequest(
                "minecraft:overworld", 0, 0, 100L, 1000L,
                List.of(new DaemonHistoryWireCodec.ConflictCheckCoord(0, 0, 0, 100L, 2L, 1))
            ));
            assertEquals(DaemonHistoryWireCodec.COVERAGE_COMPLETE, ccResp.coverageFlags());
            assertEquals(1, ccResp.conflicts().size());
            assertEquals(250L, ccResp.conflicts().get(0).laterTimeMs());

            // Retention bridge materialization unpins ep1 while keeping exact replay intact
            assertEquals(1, audit.materializeBridgesForPitrEpoch(ep1));
            assertFalse(audit.pinnedPitrEpochIds().contains(ep1));
            assertEquals(2, audit.inspectBlock("minecraft:overworld", 0, 0, 0, 0L, 1000L, false).events().size());

            // Sidecar rebuild + verify + O(1) purge
            assertEquals(1, audit.rebuildSidecars(SidecarMode.EXACT_HASH));
            assertEquals(SidecarMode.EXACT_HASH, audit.activeSidecarMode());
            assertTrue(audit.verify().healthy());
            assertEquals(0, audit.verify().forbiddenMagicDetections());
            assertEquals(1, audit.purgeOlderThan(500L));
            assertTrue(audit.zoneEntries().isEmpty());
        }
    }
}
