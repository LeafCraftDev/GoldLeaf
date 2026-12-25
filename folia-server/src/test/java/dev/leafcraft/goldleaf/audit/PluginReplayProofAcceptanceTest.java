package dev.leafcraft.goldleaf.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.replayproof.MinimalExternalReplayProofPlugin;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.telemetry.GoldLeafKinematicTelemetryService;
import io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code LCTK-07} external plugin proof-of-viability acceptance test and {@code Gate 10}
 * random-access latency / footprint verification ({@code goldleaf-ADR-056},
 * {@code goldleaf-ADR-057}, {@code REQ-GL-OPS-010}, {@code REQ-GL-STOR-012}).
 */
final class PluginReplayProofAcceptanceTest {

    @TempDir Path tempDir;

    @Test
    void minimalExternalReplayPluginHasZeroNmsGoldLeafOrReflectionImports() throws Exception {
        final String rel = "src/test/java/com/example/replayproof/MinimalExternalReplayProofPlugin.java";
        Path proofSource = Path.of(rel);
        if (!Files.isRegularFile(proofSource)) {
            proofSource = Path.of("folia-server", rel);
        }
        if (!Files.isRegularFile(proofSource)) {
            Path dir = Path.of("").toAbsolutePath();
            while (dir != null) {
                final Path candidate = dir.resolve("folia-server").resolve(rel);
                if (Files.isRegularFile(candidate)) {
                    proofSource = candidate;
                    break;
                }
                dir = dir.getParent();
            }
        }
        assertTrue(Files.isRegularFile(proofSource), "Proof plugin source must exist at " + proofSource);
        final String raw = Files.readString(proofSource);
        final String codeOnly = raw.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
        assertFalse(codeOnly.contains("net.minecraft."), "Proof plugin must not reference NMS (LCTK-07)");
        assertFalse(codeOnly.contains("dev.leafcraft.goldleaf."), "Proof plugin must not reference GoldLeaf internals (LCTK-07)");
        assertFalse(codeOnly.contains("org.bukkit.craftbukkit."), "Proof plugin must not reference CraftBukkit (LCTK-07)");
        assertFalse(codeOnly.contains("java.lang.reflect."), "Proof plugin must not use reflection (LCTK-07)");
    }

    @Test
    void endToEndServerTriggerFlushAndExternalPluginPlaybackWithDisjointVirtualEntityIdsAndTeardown()
        throws Exception {
        final GoldLeafConfig.Telemetry.Kinematics kCfg = new GoldLeafConfig.Telemetry.Kinematics();
        kCfg.enabled = true;
        kCfg.ringSlots = 128;
        kCfg.slabPoolMaxMb = 4;

        final GoldLeafConfig.History.Clips cCfg = new GoldLeafConfig.History.Clips();
        cCfg.enabled = true;
        cCfg.gopTicks = 32;

        try (GoldLeafClipArchiveService archive = new GoldLeafClipArchiveService(cCfg, tempDir.resolve("clips"));
             GoldLeafKinematicTelemetryService telemetry = new GoldLeafKinematicTelemetryService(kCfg)) {
            telemetry.setClipArchiveService(archive);
            telemetry.setClipTriggerPolicyActive(true);

            final UUID fighterUuid = UUID.randomUUID();
            final UUID bedrockViewerUuid = UUID.randomUUID();
            final int fighterSlot = telemetry.enrollPlayer(fighterUuid, 770, 0);
            telemetry.enrollPlayer(
                bedrockViewerUuid, 770, KinematicTelemetryService.CLIENT_FLAG_BEDROCK_GEYSER);

            // Capture 32 ticks of pre-physics movement directly into Tier 0 off-heap slabs (zero Bukkit events).
            for (int t = 0; t < 32; t++) {
                telemetry.recordKinematicFrame(
                    fighterSlot,
                    1_000_000_000L + t * 50_000_000L,
                    100L + t,
                    0,
                    10.0 + t * 0.25,
                    64.0,
                    -5.0 + t * 0.125,
                    45.0f + t * 0.15f,
                    5.0f,
                    t,
                    15_000,
                    500,
                    1L,
                    (byte) 0,
                    0L,
                    0,
                    0,
                    0,
                    t
                );
            }

            // Trigger server-native off-tick archival via public KinematicTelemetryService#requestClip (LCTK-03).
            final KinematicTelemetryService.ClipTriggerResult trigger =
                telemetry
                    .requestClip(
                        new KinematicTelemetryService.ClipTriggerRequest(
                            "pvp-duel",
                            "example-replay-plugin",
                            fighterUuid,
                            List.of(),
                            32,
                            15,
                            0,
                            "lossless-forensic",
                            "duel-1"))
                    .join();
            assertEquals(KinematicTelemetryService.ClipTriggerStatus.STARTED, trigger.status());
            assertNotNull(trigger.clipId());

            // External plugin discovers clips strictly via public :folia-api listClipsAsync / openClipDataAsync.
            final List<KinematicTelemetryService.ClipDataSummary> listed = telemetry.listClipsAsync().join();
            assertEquals(1, listed.size());
            assertEquals(trigger.clipId(), listed.get(0).clipId());

            final List<Integer> spawnedIds = new ArrayList<>();
            final List<Integer> despawnedIds = new ArrayList<>();
            final MinimalExternalReplayProofPlugin.SpectatorPacketSink sink =
                new MinimalExternalReplayProofPlugin.SpectatorPacketSink() {
                    @Override
                    public void onSpawnVirtualActor(
                        final int virtualEntityId, final UUID originalActorUuid, final String displayName
                    ) {
                        spawnedIds.add(virtualEntityId);
                    }

                    @Override
                    public void onMoveVirtualActor(
                        final MinimalExternalReplayProofPlugin.VirtualActorRenderEvent event
                    ) {
                    }

                    @Override
                    public void onBlockDelta(
                        final MinimalExternalReplayProofPlugin.VirtualBlockDeltaEvent event
                    ) {
                    }

                    @Override
                    public void onDespawnVirtualActor(final int virtualEntityId) {
                        despawnedIds.add(virtualEntityId);
                    }
                };

            final MinimalExternalReplayProofPlugin plugin = new MinimalExternalReplayProofPlugin(telemetry);
            try (MinimalExternalReplayProofPlugin.ReplaySession session =
                plugin.openReplaySession(trigger.clipId(), bedrockViewerUuid, sink)) {
                assertEquals(1, spawnedIds.size());
                final int vid = spawnedIds.get(0);
                assertTrue(
                    GoldLeafClipArchiveService.isReservedVirtualReplayEntityId(vid),
                    "Virtual entity ID must stay inside reserved [0x7000_0000, 0x7FFF_FFFE]");

                // Forward, random seek, and backward scrubbing in O(1) directly off-heap.
                assertTrue(session.renderTick(100L));
                assertTrue(session.renderTick(120L));
                assertTrue(session.renderTick(105L));
                assertEquals(3, session.renderedFrames().size());
                assertEquals(10.0, session.renderedFrames().get(0).x(), 1e-9);
                assertEquals(15.0, session.renderedFrames().get(1).x(), 1e-9);
                assertEquals(11.25, session.renderedFrames().get(2).x(), 1e-9);
                assertTrue(session.renderedFrames().get(0).bedrockDegradedOverlay());
            }
            // Deterministic S-002 virtual actor despawn on session close.
            assertEquals(spawnedIds, despawnedIds);

            // Gate 10 direct off-heap random tick read latency smoke check (< 10 us/read even un-warmed).
            final KinematicTelemetryService.ClipDataHandle handle =
                telemetry.openClipDataAsync(trigger.clipId()).join();
            assertNotNull(handle);
            try (LctkClipReader reader = LctkClipReader.open(handle.filePath())) {
                final LctkOffHeapGopView gop = reader.openGop(0);
                final KinematicFrameCursor scratch = new KinematicFrameCursor();
                // Warmup C2
                for (int i = 0; i < 5_000; i++) {
                    gop.readActorFrameAt(0, i & 31, scratch);
                }
                final int iters = 10_000;
                final long startNs = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    gop.readActorFrameAt(0, (i * 7) & 31, scratch);
                }
                final long elapsedNs = System.nanoTime() - startNs;
                final double avgNs = (double) elapsedNs / iters;
                assertTrue(
                    avgNs < 10_000.0,
                    "Expected < 10,000 ns direct off-heap random read, observed " + avgNs + " ns");
                assertEquals(LctkFormat.FidelityMode.LOSSLESS_FORENSIC, reader.header().fidelityMode());
            }
        }
    }
}
