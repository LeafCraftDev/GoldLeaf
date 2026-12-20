package dev.leafcraft.goldleaf.audit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 tests for {@link GoldLeafClipArchiveService} and {@code history.clips.*} config
 * ({@code goldleaf-ADR-057} {@code LCTK-03}, {@code LCTK-04}, {@code LCTK-07},
 * {@code REQ-GL-STOR-012}).
 */
final class GoldLeafClipArchiveServiceTest {

    @TempDir Path tempDir;

    @Test
    void historyClipsConfigValidatesBoundsFailClosedAndVirtualEntityIdsAreDisjoint() {
        assertTrue(GoldLeafClipArchiveService.isReservedVirtualReplayEntityId(0x7000_0000));
        assertTrue(GoldLeafClipArchiveService.isReservedVirtualReplayEntityId(0x7FFF_FFFE));
        assertFalse(GoldLeafClipArchiveService.isReservedVirtualReplayEntityId(0x6FFF_FFFF));
        assertFalse(GoldLeafClipArchiveService.isReservedVirtualReplayEntityId(0x7FFF_FFFF));

        final GoldLeafConfig badGop = GoldLeafConfig.defaults();
        badGop.history.clips.gopTicks = 16;
        assertThrows(ConfigurateException.class, badGop::validate);

        final GoldLeafConfig badBatch = GoldLeafConfig.defaults();
        badBatch.history.clips.flushBatchKb = 128;
        assertThrows(ConfigurateException.class, badBatch::validate);

        final GoldLeafConfig badRadius = GoldLeafConfig.defaults();
        badRadius.history.clips.maxBakeChunkRadius = 9;
        assertThrows(ConfigurateException.class, badRadius::validate);
    }

    @Test
    void archiveBakeOnPinAndRetentionSweepPreservePinnedClips() throws Exception {
        final GoldLeafConfig.History.Clips cfg = new GoldLeafConfig.History.Clips();
        cfg.enabled = true;
        cfg.retentionDays = 7;
        cfg.pinnedRetentionDays = 90;

        final List<LctkOffHeapGopView.ActorTickInput> ticks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            ticks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    i * 50_000_000L, 0, 0, i * 0.5, 64.0, 0.0, 0f, 0f, i, 0, 0, 0L, (byte) 0, 0L));
        }
        final ByteBuffer gop0 =
            LctkOffHeapGopView.encodeGopDirect(
                0,
                0L,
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

        final List<LctkClipWriter.ActorManifestEntry> actors =
            List.of(
                new LctkClipWriter.ActorManifestEntry(
                    1, UUID.randomUUID(), 0, "Alice", 770, 0, 0.15f));
        final LctkClipWriter.WorldLinkDescriptor link =
            new LctkClipWriter.WorldLinkDescriptor(
                "minecraft:overworld", 0, 0, 0, 0, 1L, 0L, 31L, 0L, 0L);

        try (GoldLeafClipArchiveService service = new GoldLeafClipArchiveService(cfg, tempDir.resolve("clips"))) {
            final UUID oldAuto = UUID.randomUUID();
            final UUID oldPinned = UUID.randomUUID();
            final long dayMs = 86_400_000L;
            final long nowMs = 1_700_000_000_000L;

            service.archiveClipOffTick(
                oldAuto,
                1,
                1L,
                nowMs - 10 * dayMs,
                nowMs - 10 * dayMs + 1600L,
                LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
                32,
                LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D),
                actors,
                link,
                List.of(gop0),
                List.of(),
                false);
            service.archiveClipOffTick(
                oldPinned,
                1,
                1L,
                nowMs - 10 * dayMs,
                nowMs - 10 * dayMs + 1600L,
                LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
                32,
                LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D),
                actors,
                link,
                List.of(gop0),
                List.of(),
                false);

            // Bake-on-pin oldPinned with verbatim LCPB slab.
            final byte[] lcpSlab = new byte[16];
            LctkFormat.wrapLe(lcpSlab).putInt(0, LeafSubstrateFormat.MAGIC_LCP_SLAB);
            lcpSlab[8] = 0x42;
            service.pinClip(oldPinned, lcpSlab, null, false);
            assertTrue(service.isPinned(oldPinned));

            // Retention sweep: oldAuto (> 7d) deleted; oldPinned (10d < 90d) preserved!
            final var report = service.enforceRetentionAndCap(nowMs);
            assertEquals(1, report.expiredDeleted());
            assertEquals(0, report.capEvicted());
            final var remaining = service.listClips();
            assertEquals(1, remaining.size());
            assertEquals(oldPinned, remaining.get(0).clipId());
            assertEquals(LctkFormat.WorldMode.BAKED_SELF_CONTAINED, remaining.get(0).worldMode());

            try (LctkClipReader reader = LctkClipReader.open(remaining.get(0).path())) {
                assertTrue(reader.verifyAll().valid());
                assertArrayEquals(lcpSlab, reader.bakedLcpSlabBytes());
            }
        }
    }
}
