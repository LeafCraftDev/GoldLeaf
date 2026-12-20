package dev.leafcraft.goldleaf.storagedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link DaemonClipArchiver} and {@code [history.clips]} TOML parsing
 * ({@code goldleaf-ADR-057} {@code LCTK-05}, {@code goldleaf-ADR-058} {@code SUB-05},
 * {@code REQ-GL-STOR-012}).
 */
final class DaemonClipArchiverTest {

    @TempDir Path tempDir;

    @Test
    void parsesHistoryClipsTomlAndRejectsInvalidWafBoundsFailClosed() {
        final String toml = """
            [daemon]
            node-id = "shard-1"
            cluster-secret = "secret-123"
            storage-root = "%s"
            [history.clips]
            enabled = true
            archive-root = "history/clips"
            max-archive-gb = 32
            max-write-mbps = 12
            flush-batch-kb = 1024
            retention-days = 14
            pinned-retention-days = 180
            """.formatted(tempDir.toString().replace("\\", "/"));

        final StorageDaemonConfig cfg = StorageDaemonConfig.parse(toml, k -> null);
        assertTrue(cfg.clips().enabled());
        assertEquals(32, cfg.clips().maxArchiveGb());
        assertEquals(12, cfg.clips().maxWriteMbps());
        assertEquals(14, cfg.clips().retentionDays());
        assertEquals(180, cfg.clips().pinnedRetentionDays());

        final String badBatch = toml.replace("flush-batch-kb = 1024", "flush-batch-kb = 128");
        assertThrows(IllegalArgumentException.class, () -> StorageDaemonConfig.parse(badBatch, k -> null));
    }

    @Test
    void stitchesMultiShardGwalClipFragmentsIntoVerifiedLctkArchive() throws Exception {
        final String toml = """
            [daemon]
            node-id = "shard-1"
            cluster-secret = "secret-123"
            storage-root = "%s"
            [history.clips]
            enabled = true
            """.formatted(tempDir.toString().replace("\\", "/"));
        final StorageDaemonConfig cfg = StorageDaemonConfig.parse(toml, k -> null);

        final UUID clipId = UUID.randomUUID();
        final byte[] gop0Bytes = encodeSampleGop(0, 0L);
        final byte[] gop1Bytes = encodeSampleGop(1, 32L);

        // 1. Ingest GOP 0 (shard-1, leaseEpoch=10) and GOP 1 (shard-2, leaseEpoch=11) via unified GWAL 0x04.
        try (GoldLeafStorageDaemonMain daemon = GoldLeafStorageDaemonMain.start(cfg, false, false)) {
            final SingleSegmentChunkWal wal = daemon.wal();
            final byte[] env0 =
                DaemonClipGopStagingSink.encodeWalClipGopPayload(
                    clipId, 0, "shard-1", 10L, 0L, 31L, gop0Bytes);
            final byte[] env1 =
                DaemonClipGopStagingSink.encodeWalClipGopPayload(
                    clipId, 1, "shard-2", 11L, 32L, 63L, gop1Bytes);
            wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCTK_GOP,
                "minecraft:overworld",
                SingleSegmentChunkWal.CAT_CLIP_GOP,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                10L,
                env0,
                1_700_000_000_000L);
            wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCTK_GOP,
                "minecraft:overworld",
                SingleSegmentChunkWal.CAT_CLIP_GOP,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                11L,
                env1,
                1_700_000_001_600L);
            daemon.runArchiveAndReclaimCycleNow(1_700_000_002_000L);
        }

        // 2. Stitch multi-shard staged fragments into one verified .lctk archive under StorageDaemonLock.
        try (StorageDaemonLock lock = StorageDaemonLock.acquire(cfg.resolvedStorageRoot());
            DaemonClipArchiver archiver = new DaemonClipArchiver(cfg, lock)) {
            final var stitched =
                archiver.stitchStagedClip(
                    clipId,
                    1,
                    1_700_000_000_000L,
                    1_700_000_003_200L,
                    LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
                    32,
                    LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D),
                    List.of(
                        new LctkClipWriter.ActorManifestEntry(
                            1, UUID.randomUUID(), 0, "CrossShardPlayer", 770, 0, 0.15f)),
                    new LctkClipWriter.WorldLinkDescriptor(
                        "minecraft:overworld", 0, 0, 1, 1, 5L, 0L, 63L, 0L, 0L),
                    List.of(),
                    false);

            assertEquals(2, stitched.gopsStitched());
            assertEquals(11L, stitched.highestLeaseEpoch());
            assertEquals(List.of(clipId), archiver.listArchivedClips());

            try (LctkClipReader reader = LctkClipReader.open(stitched.clipPath())) {
                assertTrue(reader.verifyAll().valid());
                assertEquals(2, reader.gopCount());
                final LctkOffHeapGopView g1 = reader.openGop(1);
                final KinematicFrameCursor c = new KinematicFrameCursor();
                g1.readActorFrameAt(0, 10, c);
                assertEquals(42L, c.serverTick);
                assertEquals(42.0, c.x);
            }
        }
    }

    private static byte[] encodeSampleGop(final int gopIndex, final long startTick) {
        final List<LctkOffHeapGopView.ActorTickInput> ticks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            final long t = startTick + i;
            ticks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    t * 50_000_000L, 0, 0, t, 64.0, -t, 0f, 0f, (int) t, 0, 0, 0L, (byte) 0, 0L));
        }
        final ByteBuffer direct =
            LctkOffHeapGopView.encodeGopDirect(
                gopIndex,
                startTick,
                32,
                LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
                0.0,
                64.0,
                0.0,
                List.of(new LctkOffHeapGopView.ActorGopInput(1, 0.15f, ticks)),
                List.of(),
                List.of(),
                List.of(),
                List.of());
        final byte[] bytes = new byte[direct.remaining()];
        direct.get(bytes);
        return bytes;
    }
}
