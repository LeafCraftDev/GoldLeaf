package dev.leafcraft.goldleaf.storagedaemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 proofs for {@code goldleaf-ADR-058} {@code SUB-05} unified typed {@code GWAL} multiplexing
 * ({@code 0x01 LCA_DELTA}, {@code 0x02 LCP_EPOCH}, {@code 0x03 LCAU_BATCH}, {@code 0x04 LCTK_GOP}).
 */
class DaemonMultiplexedGwalTest {

    private static final String WORLD = "minecraft:overworld";

    @Test
    void allFourRecordKindsMultiplexOverOneSequentialGwalWithoutCrossPlanePollution(@TempDir final Path tempDir)
        throws IOException {
        final String toml = """
            [daemon]
            node-id = "shard-1"
            locale-group = "us-east"
            cluster-secret-env = "TEST_SECRET_ENV"
            bind-host = "127.0.0.1"
            storage-port = 25586
            local-ipc-socket = ".goldleaf-storage.sock"
            storage-root = "%s"
            offline-region-policy = "storage-daemon-offline-patch"

            [wal]
            segment-max-mb = 16
            preallocate-segments = false
            flush-batch-kb = 1024
            replica-sync-interval-sec = 30
            compact-region-mb = 4.0
            deduplicate-on-compact = true
            max-retained-segments = 4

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
            k -> "TEST_SECRET_ENV".equals(k) ? "secret-key-sub05" : null
        );
        final long nowMs = 1_700_000_000_000L;

        final int[][] pitrSections = new int[2][4096];
        Arrays.fill(pitrSections[0], 1);
        Arrays.fill(pitrSections[1], 7);
        pitrSections[0][42] = 99;

        final UUID clipId = UUID.randomUUID();
        final byte[] rawGopBytes = "LCTK-GOP-PAYLOAD-0001".getBytes(StandardCharsets.UTF_8);

        try (GoldLeafStorageDaemonMain daemon = GoldLeafStorageDaemonMain.start(cfg, false, false)) {
            final SingleSegmentChunkWal wal = daemon.wal();

            // 0x01 LCA_DELTA (raw Mojang TAG_Compound root byte 0x0A, chunkIdx = 3)
            final byte[] lcaDelta = new byte[] {0x0A, 0x00, 0x00, 0x00};
            final long seq1 = wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCA_DELTA,
                WORLD,
                SingleSegmentChunkWal.CAT_REGION_VOXEL,
                0,
                0,
                3,
                LcpArchiveFormat.contentHash64(lcaDelta, 0, lcaDelta.length),
                lcaDelta,
                nowMs
            );

            // 0x02 LCP_EPOCH (chunkIdx = 5 — MUST NOT pollute RegionWalCompactor's latestChunkIndex!)
            final byte[] lcpPayload = DaemonPitrArchiver.encodeWalVoxelPayload("shard-1", 1L, 100L, pitrSections);
            final long seq2 = wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCP_EPOCH,
                WORLD,
                SingleSegmentChunkWal.CAT_REGION_VOXEL,
                0,
                0,
                5,
                LcpArchiveFormat.contentHash64(lcpPayload, 0, lcpPayload.length),
                lcpPayload,
                nowMs + 10L
            );

            // 0x03 LCAU_BATCH
            final byte[] auditPayload = DaemonAuditArchiver.encodeWalAuditBatch(
                "shard-1",
                1L,
                0L,
                0L,
                List.of(new AuditEvent(
                    105L, WORLD, 5, 10, 5, 4, LcauArchiveFormat.ACTION_BLOCK_PLACE, 1, 99, 1, null, 77L
                ))
            );
            final long seq3 = wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCAU_BATCH,
                WORLD,
                SingleSegmentChunkWal.CAT_AUDIT_BATCH,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                LcpArchiveFormat.contentHash64(auditPayload, 0, auditPayload.length),
                auditPayload,
                nowMs + 20L
            );

            // 0x04 LCTK_GOP (fresh lease=2, followed by stale lease=1 that must be fenced fail-closed)
            final byte[] gopEnvelope = DaemonClipGopStagingSink.encodeWalClipGopPayload(
                clipId, 0, "shard-1", 2L, 100L, 163L, rawGopBytes
            );
            final long seq4 = wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCTK_GOP,
                WORLD,
                SingleSegmentChunkWal.CAT_CLIP_GOP,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                LcpArchiveFormat.contentHash64(gopEnvelope, 0, gopEnvelope.length),
                gopEnvelope,
                nowMs + 30L
            );
            final byte[] staleGopEnvelope = DaemonClipGopStagingSink.encodeWalClipGopPayload(
                clipId, 1, "stale-shard", 1L, 164L, 227L, rawGopBytes
            );
            final long seq5 = wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCTK_GOP,
                WORLD,
                SingleSegmentChunkWal.CAT_CLIP_GOP,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                LcpArchiveFormat.contentHash64(staleGopEnvelope, 0, staleGopEnvelope.length),
                staleGopEnvelope,
                nowMs + 40L
            );

            assertEquals(1L, seq1);
            assertEquals(5L, seq5);
            assertEquals(0L, wal.fdatasyncCount(), "All 4 planes share one coalesced GWAL barrier (0 per-record fsyncs)");

            // Only KIND_LCA_DELTA (chunkIdx=3) enters latestChunkIndex; KIND_LCP_EPOCH (chunkIdx=5) must not!
            assertNotNull(wal.latestChunkPointer(WORLD, SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 3));
            assertNull(wal.latestChunkPointer(WORLD, SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 5));

            assertEquals(1, wal.readRecordsAfterByKind(0L, SingleSegmentChunkWal.KIND_LCA_DELTA, 10).size());
            assertEquals(1, wal.readRecordsAfterByKind(0L, SingleSegmentChunkWal.KIND_LCP_EPOCH, 10).size());
            assertEquals(1, wal.readRecordsAfterByKind(0L, SingleSegmentChunkWal.KIND_LCAU_BATCH, 10).size());
            assertEquals(2, wal.readRecordsAfterByKind(0L, SingleSegmentChunkWal.KIND_LCTK_GOP, 10).size());

            // Invalid recordKind and forbidden Zstd solid-stream magic fail closed (S-004).
            assertThrows(
                IllegalArgumentException.class,
                () -> wal.appendTyped((byte) 0x05, WORLD, "region", 0, 0, 0, 1L, lcaDelta, nowMs)
            );
            assertThrows(
                IllegalArgumentException.class,
                () -> DaemonClipGopStagingSink.encodeWalClipGopPayload(
                    clipId, 2, "shard-1", 2L, 0L, 63L, new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0, 1}
                )
            );

            // Run one daemon cycle: PITR, Audit, and Clip GOP ingest all execute cleanly over the unified GWAL.
            daemon.runArchiveAndReclaimCycleNow(nowMs + 50L);

            assertNotNull(daemon.pitrArchiver());
            assertEquals(seq5, daemon.pitrArchiver().lastArchivedWalSeq());
            final long epId = daemon.pitrArchiver().latestEpochId();
            assertTrue(epId >= 1L);
            final int[][] checkedOut = daemon.pitrArchiver().checkoutChunkVoxels(WORLD, 5, 0, epId);
            assertNotNull(checkedOut);
            assertEquals(99, checkedOut[0][42]);

            assertNotNull(daemon.auditArchiver());
            assertEquals(seq5, daemon.auditArchiver().lastArchivedWalSeq());
            final var auditRes = daemon.auditArchiver().inspectBlock(WORLD, 5, 10, 5, 0L, 1_000L, false);
            assertEquals(1, auditRes.events().size());

            assertEquals(seq5, daemon.clipGopSink().lastArchivedWalSeq());
            assertEquals(1L, daemon.clipGopSink().totalGopsStaged());
            assertEquals(1L, daemon.clipGopSink().staleLeaseRejectedTotal());
            final var staged = daemon.clipGopSink().readStagedGop(clipId, 0);
            assertNotNull(staged);
            assertArrayEquals(rawGopBytes, staged.gopPayload());
            assertNull(daemon.clipGopSink().readStagedGop(clipId, 1), "Stale lease GOP must be rejected");
        }
    }

    @Test
    void walAppendWireCodecRoundTripsExplicitRecordKindAndLegacyOmittedKind() throws IOException {
        final UUID tx = UUID.randomUUID();
        final byte[] payload = "clip-bytes".getBytes(StandardCharsets.UTF_8);
        final var explicit = new DaemonHistoryWireCodec.WalAppendRequest(
            tx, WORLD, SingleSegmentChunkWal.CAT_CLIP_GOP, 1, -2,
            SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL, 999L, payload, SingleSegmentChunkWal.KIND_LCTK_GOP
        );
        final byte[] encoded = DaemonHistoryWireCodec.encodeWalAppendRequest(explicit);
        final var decoded = DaemonHistoryWireCodec.decodeWalAppendRequest(encoded);
        assertEquals(SingleSegmentChunkWal.KIND_LCTK_GOP, decoded.recordKind());
        assertArrayEquals(payload, decoded.payload());

        // Legacy frame without trailing recordKind byte infers KIND_LCTK_GOP from category cleanly.
        final byte[] legacy = Arrays.copyOf(encoded, encoded.length - 1);
        final var decodedLegacy = DaemonHistoryWireCodec.decodeWalAppendRequest(legacy);
        assertEquals(SingleSegmentChunkWal.KIND_LCTK_GOP, decodedLegacy.recordKind());
        assertArrayEquals(payload, decodedLegacy.payload());
    }
}
