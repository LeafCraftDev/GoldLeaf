package dev.leafcraft.goldleaf.storagedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.CaptureMode;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end Gate 1 tests for {@link GoldLeafStorageDaemonMain} and {@link DaemonHistoryRpcServer}
 * over loopback {@link UnixDomainSocketAddress} ({@code .goldleaf-storage.sock}) covering
 * {@code 0x27} zero-wake queries, {@code 0x28} idempotent WAL append & maintenance, anti-replay,
 * and HMAC authentication ({@code goldleaf-ADR-043}, {@code goldleaf-ADR-054}, {@code goldleaf-ADR-055}).
 */
class DaemonHistoryRpcServerTest {

    @Test
    void unixSocketEndToEndWalAppendQueryMaintenanceAndSecurityGuards(@TempDir final Path tempDir)
        throws IOException {
        final String secret = "cluster-hmac-secret-2026";
        final Path sockPath = tempDir.resolve(".goldleaf-storage.sock");
        final StorageDaemonConfig base = StorageDaemonConfig.defaults("daemon-1", secret, tempDir);
        final StorageDaemonConfig cfg = new StorageDaemonConfig(
            new StorageDaemonConfig.DaemonSection(
                "daemon-1", "us-east", "GOLDLEAF_CLUSTER_SECRET", secret,
                "127.0.0.1", 25586, sockPath.toString(), tempDir.toString(), "reject", 30_000L
            ),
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

        try (GoldLeafStorageDaemonMain daemon = GoldLeafStorageDaemonMain.start(cfg, true)) {
            final long now = System.currentTimeMillis();

            // 1. Stream 2 chunk epochs + 1 audit batch over real Unix domain socket (HA_OP_WAL_APPEND)
            final int[][] s1 = uniformSections(1);
            s1[4][0] = 3;
            final int[][] s2 = uniformSections(1);
            s2[4][0] = 7;

            final byte[] p1 = DaemonPitrArchiver.encodeWalVoxelPayload("compute-1", 1L, 10L, s1);
            final UUID tx1 = UUID.randomUUID();
            final var r1 = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC,
                DaemonHistoryWireCodec.HA_OP_WAL_APPEND, 1L, now,
                DaemonHistoryWireCodec.encodeWalAppendRequest(new DaemonHistoryWireCodec.WalAppendRequest(
                    tx1, "minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                    LcpArchiveFormat.contentHash64(p1, 0, p1.length), p1
                )));
            assertEquals(DaemonHistoryWireCodec.STATUS_OK, r1.status());

            // Retry with identical tx1 -> STATUS_DUPLICATE_TX_ALREADY_APPLIED (idempotency guard!)
            final var r1Dup = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC,
                DaemonHistoryWireCodec.HA_OP_WAL_APPEND, 2L, now,
                DaemonHistoryWireCodec.encodeWalAppendRequest(new DaemonHistoryWireCodec.WalAppendRequest(
                    tx1, "minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                    LcpArchiveFormat.contentHash64(p1, 0, p1.length), p1
                )));
            assertEquals(DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, r1Dup.status());

            daemon.runArchiveAndReclaimCycleNow(now);

            final byte[] p2 = DaemonPitrArchiver.encodeWalVoxelPayload("compute-1", 1L, 20L, s2);
            sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC,
                DaemonHistoryWireCodec.HA_OP_WAL_APPEND, 3L, now + 100L,
                DaemonHistoryWireCodec.encodeWalAppendRequest(new DaemonHistoryWireCodec.WalAppendRequest(
                    UUID.randomUUID(), "minecraft:overworld", SingleSegmentChunkWal.CAT_REGION_VOXEL, 0, 0, 0,
                    LcpArchiveFormat.contentHash64(p2, 0, p2.length), p2
                )));

            final byte[] auditBatch = DaemonAuditArchiver.encodeWalAuditBatch(
                "compute-1", 1L, 1L, 2L,
                List.of(new AuditEvent(500L, "minecraft:overworld", 0, 0, 0, 42,
                    LcauArchiveFormat.ACTION_BLOCK_PLACE, 3, 7, 0, null, 777L))
            );
            sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC,
                DaemonHistoryWireCodec.HA_OP_WAL_APPEND, 4L, now + 200L,
                DaemonHistoryWireCodec.encodeWalAppendRequest(new DaemonHistoryWireCodec.WalAppendRequest(
                    UUID.randomUUID(), "minecraft:overworld", SingleSegmentChunkWal.CAT_AUDIT_BATCH, 0, 0,
                    SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                    LcpArchiveFormat.contentHash64(auditBatch, 0, auditBatch.length), auditBatch
                )));
            daemon.runArchiveAndReclaimCycleNow(now + 300L);

            // 2. HQ_OP_STATUS over Unix socket
            final var statusResp = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC,
                DaemonHistoryWireCodec.HQ_OP_STATUS, 1L, now + 400L, new byte[0]);
            assertEquals(DaemonHistoryWireCodec.STATUS_OK, statusResp.status());
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(statusResp.payload()))) {
                assertEquals("daemon-1", in.readUTF());
                assertEquals(1, in.readUnsignedByte()); // STORAGE_ONLINE
                assertEquals(0x07, in.readUnsignedByte()); // snapshots + actions + linkSnapshots
            }

            // 3. HQ_OP_SNAPSHOT_DIFF over Unix socket
            final ByteArrayOutputStream diffReq = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(diffReq)) {
                out.writeUTF("minecraft:overworld");
                out.writeLong(1L);
                out.writeLong(2L);
                out.writeInt(0);
                out.writeInt(0);
                out.writeInt(0);
                out.writeInt(15);
                out.writeInt(15);
                out.writeInt(15);
            }
            final var diffResp = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC,
                DaemonHistoryWireCodec.HQ_OP_SNAPSHOT_DIFF, 2L, now + 500L, diffReq.toByteArray());
            assertEquals(DaemonHistoryWireCodec.STATUS_OK, diffResp.status());
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(diffResp.payload()))) {
                assertEquals(DaemonHistoryWireCodec.COVERAGE_COMPLETE, in.readUnsignedByte());
                assertEquals(1, in.readInt()); // 1 changed voxel
            }

            // 4. HQ_OP_ACTION_QUERY over Unix socket
            final ByteArrayOutputStream actReq = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(actReq)) {
                out.writeByte(0); // POINT_INSPECT
                out.writeUTF("minecraft:overworld");
                out.writeInt(0);
                out.writeInt(0);
                out.writeInt(0);
                out.writeInt(0);
                out.writeLong(0L);
                out.writeLong(1000L);
                out.writeBoolean(false);
            }
            final var actResp = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC,
                DaemonHistoryWireCodec.HQ_OP_ACTION_QUERY, 3L, now + 600L, actReq.toByteArray());
            assertEquals(DaemonHistoryWireCodec.STATUS_OK, actResp.status());
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(actResp.payload()))) {
                in.readUnsignedByte(); // covFlags
                in.readInt(); // skipped sidecar
                in.readInt(); // skipped merkle
                assertEquals(1, in.readInt()); // 1 event
                assertEquals(500L, in.readLong());
                assertEquals(777L, in.readLong());
            }

            // 5. HA_OP_STORAGE_MAINT: reject purge with confirmTokenHash64 == 0, succeed with non-zero
            final var deniedPurge = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC,
                DaemonHistoryWireCodec.HA_OP_STORAGE_MAINT, 5L, now + 700L,
                DaemonHistoryWireCodec.encodeStorageMaintRequest(new DaemonHistoryWireCodec.StorageMaintRequest(
                    UUID.randomUUID(), UUID.randomUUID(), "Admin",
                    DaemonHistoryWireCodec.MAINT_PURGE_EXECUTE, 0x02, 1000L, 0, 0L
                )));
            assertEquals(DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, deniedPurge.status());

            final var rebuilt = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_APPLY_RPC,
                DaemonHistoryWireCodec.HA_OP_STORAGE_MAINT, 6L, now + 800L,
                DaemonHistoryWireCodec.encodeStorageMaintRequest(new DaemonHistoryWireCodec.StorageMaintRequest(
                    UUID.randomUUID(), UUID.randomUUID(), "Admin",
                    DaemonHistoryWireCodec.MAINT_INDEX_REBUILD, 0x02, 0L, SidecarMode.EXACT_HASH.ordinal(), 0L
                )));
            assertEquals(DaemonHistoryWireCodec.STATUS_OK, rebuilt.status());
            final var maintOut = DaemonHistoryWireCodec.decodeStorageMaintResponse(rebuilt.payload());
            assertEquals(1, maintOut.rebuiltSidecars());
            assertEquals(SidecarMode.EXACT_HASH.ordinal(), maintOut.activeSidecarModeOrdinal());

            // 6. Replay guard rejects reused frameSeq=3 on 0x27 with STATUS_REPLAY_OR_SKEW
            final var replayed = sendSingle(sockPath, secret, DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC,
                DaemonHistoryWireCodec.HQ_OP_STATUS, 3L, now + 900L, new byte[0]);
            assertEquals(DaemonHistoryWireCodec.STATUS_REPLAY_OR_SKEW, replayed.status());

            // 7. Bad HMAC secret fails closed with IOException on server handler
            final byte[] badHmacFrame = DaemonHistoryWireCodec.encodeFragmented(
                DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC, DaemonHistoryWireCodec.HQ_OP_STATUS,
                UUID.randomUUID(), "compute-1", "daemon-1", 99L, now + 950L, 0, new byte[0], 48_000, "wrong-secret"
            ).get(0);
            assertThrows(IOException.class, () -> daemon.rpcServer().handleAuthenticatedFrame(badHmacFrame, now + 950L));
            assertTrue(daemon.pitrArchiver().verify().healthy());
            assertTrue(daemon.auditArchiver().verify().healthy());
        }
    }

    private static DaemonHistoryWireCodec.RpcFragment sendSingle(
        final Path sockPath,
        final String secret,
        final byte frameType,
        final int op,
        final long seq,
        final long nowMs,
        final byte[] payload
    ) throws IOException {
        final byte[] frame = DaemonHistoryWireCodec.encodeFragmented(
            frameType, op, UUID.randomUUID(), "compute-1", "daemon-1", seq, nowMs, 0, payload, 48_000, secret
        ).get(0);
        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            ch.connect(UnixDomainSocketAddress.of(sockPath));
            DaemonHistoryWireCodec.writeLengthPrefixedFrame(ch, frame);
            final byte[] resp = DaemonHistoryWireCodec.readLengthPrefixedFrame(ch);
            return DaemonHistoryWireCodec.decodeFragment(resp, frameType, "compute-1", secret);
        }
    }

    private static int[][] uniformSections(final int fill) {
        final int[][] secs = new int[24][4096];
        for (int i = 0; i < 24; i++) {
            Arrays.fill(secs[i], fill);
        }
        return secs;
    }
}
