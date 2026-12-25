package dev.leafcraft.goldleaf.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.kinematics.CombatExchange80B;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link ReplaySessionController} covering both combat/killaura {@code .lctk}
 * look-based replay and X-ray/bot {@link WorldHistoryService} tunnel replay
 * ({@code goldleaf-ADR-057} {@code LCTK-07}, {@code REQ-GL-STOR-012}).
 */
final class ReplaySessionControllerTest {

    @TempDir Path tempDir;

    @Test
    void goldLeafReplayPluginHasZeroNmsCraftBukkitReflectionOrPacketEventsReferences() throws Exception {
        final Path srcRoot = Path.of("src/main/java/dev/leafcraft/goldleaf/replay");
        assertTrue(Files.isDirectory(srcRoot), "Expected replay plugin sources at " + srcRoot);
        try (var walk = Files.walk(srcRoot)) {
            final List<Path> javaFiles = walk.filter(p -> p.toString().endsWith(".java")).toList();
            assertFalse(javaFiles.isEmpty());
            for (final Path f : javaFiles) {
                final String raw = Files.readString(f);
                final String code = raw.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
                assertFalse(code.contains("net.minecraft."), "Forbidden NMS in " + f);
                assertFalse(code.contains("org.bukkit.craftbukkit."), "Forbidden CraftBukkit in " + f);
                assertFalse(code.contains("java.lang.reflect."), "Forbidden reflection in " + f);
                assertFalse(code.contains("packetevents"), "Forbidden PacketEvents in " + f);
            }
        }
    }

    @Test
    void combatClipReplayRendersVirtualActorsLookRaysHitboxOverlaysPovAndDegradesOnBedrock() throws Exception {
        final UUID clipId = UUID.randomUUID();
        final Path clipPath = tempDir.resolve(clipId + ".lctk");
        final UUID attackerUuid = UUID.randomUUID();
        final UUID victimUuid = UUID.randomUUID();
        writeSampleCombatClip(clipPath, clipId, attackerUuid, victimUuid);

        final RecordingVirtualActors virtualActors = new RecordingVirtualActors();
        final RecordingViewerAdapter viewerAdapter = new RecordingViewerAdapter();

        final UUID javaMod = UUID.randomUUID();
        final UUID bedrockMod = UUID.randomUUID();
        final KinematicTelemetryService fakeTelemetry =
            fakeTelemetryService(clipId, clipPath, bedrockMod);

        try (ReplaySessionController controller =
            new ReplaySessionController(
                () -> fakeTelemetry, () -> virtualActors, () -> null, viewerAdapter, Runnable::run)) {
            final var status = controller.startClipReplayAsync(javaMod, clipId, true).join();
            assertEquals(ReplaySessionController.SessionKind.KINEMATIC_CLIP, status.kind());
            assertEquals(2, status.actorCount());
            assertEquals(2, virtualActors.spawnedIds.size());
            for (final int vid : virtualActors.spawnedIds) {
                assertTrue(VirtualActorPacketService.isReservedVirtualEntityId(vid));
            }

            // Seek to combat tick 105: verifies moveAndLook, pose, swing/crit/hurt animations, gear, skin, look ray, AABB.
            assertTrue(controller.seekTick(javaMod, 105L));
            assertTrue(virtualActors.moveCount >= 2);
            assertTrue(virtualActors.poseCount >= 2);
            assertTrue(virtualActors.animations.contains(VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND));
            assertTrue(virtualActors.animations.contains(VirtualActorPacketService.AnimationAction.CRITICAL_HIT));
            assertTrue(virtualActors.hurtCount >= 1, "Expected hurt red-flash animation on combat victim");
            assertTrue(
                virtualActors.equippedMaterials.contains(Material.IRON_SWORD),
                "Expected combat visual gear equipment");
            assertTrue(
                virtualActors.spawnedProfiles.stream().anyMatch(p -> "skinVal".equals(p.textureValue())),
                "Expected cached Mojang skin texture propagation");
            assertTrue(viewerAdapter.lookRaysRendered >= 2);
            assertTrue(viewerAdapter.targetAabbsRendered >= 1);
            assertEquals(1, viewerAdapter.blockPreviews.size());

            // POV camera lock works for Java moderator.
            assertTrue(controller.setPovActor(javaMod, 0));
            assertEquals(VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN, virtualActors.activeCameraTarget);

            // Stop deterministically despawns actors and restores modified preview blocks (S-002).
            assertTrue(controller.stopSession(javaMod));
            assertEquals(1, virtualActors.despawnAllCount);
            assertEquals(1, viewerAdapter.restoredBlocks.size());

            // Bedrock/Geyser moderator degrades POV lock cleanly without crashing (KTELEM-09, LCTK-07).
            controller.startClipReplayAsync(bedrockMod, clipId, false).join();
            assertFalse(controller.setPovActor(bedrockMod, 0));
            assertTrue(
                viewerAdapter.messages.stream().anyMatch(m -> m.contains("Bedrock/Geyser")),
                "Expected Bedrock POV degradation notice");
            controller.stopSession(bedrockMod);
        }
    }

    @Test
    void xrayTunnelReplayRewindsPreBreakBlocksPlaysChronologicallyAndRestoresLiveBlocksOnStop() {
        final UUID modUuid = UUID.randomUUID();
        final RecordingVirtualActors virtualActors = new RecordingVirtualActors();
        final RecordingViewerAdapter viewerAdapter = new RecordingViewerAdapter();

        final List<WorldHistoryService.ActionRecord> tunnelOps = List.of(
            new WorldHistoryService.ActionRecord(
                "minecraft:overworld", 500L, 10, -54, 20, 1, "XrayBot",
                WorldHistoryService.ActionType.BLOCK_BREAK, "minecraft:deepslate", "minecraft:air", 0, 0L, ""),
            new WorldHistoryService.ActionRecord(
                "minecraft:overworld", 502L, 11, -54, 20, 1, "XrayBot",
                WorldHistoryService.ActionType.BLOCK_BREAK, "minecraft:deepslate_diamond_ore", "minecraft:air", 0, 0L, "")
        );
        final WorldHistoryService fakeHistory = fakeHistoryService(tunnelOps);

        try (ReplaySessionController controller =
            new ReplaySessionController(
                () -> null, () -> virtualActors, () -> fakeHistory, viewerAdapter, Runnable::run)) {
            final var status =
                controller
                    .startBlockHistoryReplayAsync(
                        modUuid, "minecraft:overworld", 10, -54, 20, 16, "XrayBot", 400L, 600L)
                    .join();
            assertEquals(ReplaySessionController.SessionKind.BLOCK_TUNNEL_HISTORY, status.kind());
            assertEquals(500L, status.startTick());
            assertEquals(502L, status.endTick());
            // Initialized pre-break solid blocks (deepslate + deepslate_diamond_ore) for viewer only.
            assertEquals(2, viewerAdapter.blockPreviews.size());
            assertEquals(1, virtualActors.spawnedIds.size());

            // Step through ticks 500..502 and watch the blocks break in order.
            assertTrue(controller.seekTick(modUuid, 500L));
            assertEquals(3, viewerAdapter.blockPreviews.size());
            assertTrue(controller.seekTick(modUuid, 502L));
            assertEquals(4, viewerAdapter.blockPreviews.size());
            assertEquals(2, virtualActors.animations.size());

            // Stop restores live blocks and despawns virtual miner (S-002).
            assertTrue(controller.stopSession(modUuid));
            assertEquals(2, viewerAdapter.restoredBlocks.size());
            assertEquals(1, virtualActors.despawnAllCount);
            assertNotNull(viewerAdapter.lastActionBar);
        }
    }

    @Test
    void tunnelReplayAutomaticallyStitchesOverlappingLctkMinerKinematicsAndHotbarUiSnapshotRestoresCleanly()
        throws Exception {
        final UUID clipId = UUID.randomUUID();
        final Path clipPath = tempDir.resolve(clipId + ".lctk");
        final UUID minerUuid = UUID.randomUUID();
        writeMinerClip(clipPath, clipId, minerUuid, "XrayBot", 495L);

        final UUID modUuid = UUID.randomUUID();
        final RecordingVirtualActors virtualActors = new RecordingVirtualActors();
        final RecordingViewerAdapter viewerAdapter = new RecordingViewerAdapter();

        final List<WorldHistoryService.ActionRecord> tunnelOps = List.of(
            new WorldHistoryService.ActionRecord(
                "minecraft:overworld", 500L, 10, -54, 20, 1, "XrayBot",
                WorldHistoryService.ActionType.BLOCK_BREAK, "minecraft:deepslate", "minecraft:air", 0, 0L, ""),
            new WorldHistoryService.ActionRecord(
                "minecraft:overworld", 502L, 11, -54, 20, 1, "XrayBot",
                WorldHistoryService.ActionType.BLOCK_BREAK, "minecraft:deepslate_diamond_ore", "minecraft:air", 0, 0L, "")
        );
        final WorldHistoryService fakeHistory = fakeHistoryService(tunnelOps);
        final KinematicTelemetryService fakeTelemetry = fakeTelemetryService(clipId, clipPath, UUID.randomUUID());

        try (ReplaySessionController controller =
            new ReplaySessionController(
                () -> fakeTelemetry, () -> virtualActors, () -> fakeHistory, viewerAdapter, Runnable::run)) {
            controller
                .startBlockHistoryReplayAsync(
                    modUuid, "minecraft:overworld", 10, -54, 20, 16, "XrayBot", 490L, 520L)
                .join();
            assertTrue(virtualActors.equippedMaterials.contains(Material.DIAMOND_PICKAXE));
            assertTrue(controller.seekTick(modUuid, 502L));
            assertTrue(
                viewerAdapter.lastActionBar != null && viewerAdapter.lastActionBar.contains("[TUNNEL+LCTK]"),
                "Expected stitched [TUNNEL+LCTK] actionbar, got: " + viewerAdapter.lastActionBar);
            assertEquals(12.75, virtualActors.lastMoveX, 1e-3, "Expected exact stitched .lctk miner X coordinate");
            assertTrue(viewerAdapter.lookRaysRendered >= 1);

            // Cycle speed & POV helpers used by ReplayHotbarController.
            assertEquals(2.0, controller.cycleSpeed(modUuid), 1e-6);
            assertEquals(0, controller.cyclePovActor(modUuid));
            assertEquals(-1, controller.cyclePovActor(modUuid));
            assertTrue(controller.stopSession(modUuid));
        }

        // Verify hotbar SnapshotStore deterministic snapshot, idempotent guard, and S-002 restore.
        final var store = new ReplayHotbarController.SnapshotStore<String>();
        final String[] original = {"pick", "torch", null, null, null, null, null, null, "food"};
        assertTrue(store.installIfAbsent(modUuid, original));
        assertFalse(store.installIfAbsent(modUuid, new String[9]));
        assertEquals(1, store.activeCount());
        final String[] restored = store.removeSnapshot(modUuid);
        assertNotNull(restored);
        assertEquals("pick", restored[0]);
        assertEquals("food", restored[8]);
        assertEquals(0, store.activeCount());

        // Verify clickable Adventure /glreplay list row includes runCommand click actions.
        final var summary = new KinematicTelemetryService.ClipDataSummary(
            clipId, true, 4096L, 1_700_000_000_000L, 1_700_000_005_000L, "LOSSLESS_FORENSIC", "LINKED", 1, 2);
        final Component row = ModeratorReplayCommand.formatClipSummaryRow(summary);
        final boolean hasPlayClick = row.children().stream().anyMatch(
            c -> c.clickEvent() != null
                && c.clickEvent().action() == ClickEvent.Action.RUN_COMMAND
                && c.clickEvent().payload() instanceof ClickEvent.Payload.Text payload
                && payload.value().contains("/glreplay clip " + clipId));
        assertTrue(hasPlayClick, "Expected clickable /glreplay clip runCommand button in list row");
    }

    private static void writeMinerClip(
        final Path clipPath, final UUID clipId, final UUID minerUuid, final String minerName, final long startTick
    ) throws Exception {
        final List<LctkOffHeapGopView.ActorTickInput> ticks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            final long ns = 2_000_000_000L + i * 50_000_000L;
            final double x = (startTick + i == 502L) ? 12.75 : (9.5 + i * 0.25);
            ticks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    ns, 0, 0, x, -54.0, 20.5, -88.0f, 14.0f, i, 10_000, 100, 1L, (byte) 0, 0L));
        }
        final ByteBuffer gop0 = LctkOffHeapGopView.encodeGopDirect(
            0, startTick, 32, LctkFormat.FidelityMode.LOSSLESS_FORENSIC, 10.0, -54.0, 20.0,
            List.of(new LctkOffHeapGopView.ActorGopInput(1, 0.15f, ticks)),
            List.of(), List.of(), List.of(), List.of());
        final List<LctkClipWriter.ActorManifestEntry> actors = List.of(
            new LctkClipWriter.ActorManifestEntry(1, minerUuid, 0, minerName, 770, 0, 0.15f));
        final LctkClipWriter.WorldLinkDescriptor link =
            new LctkClipWriter.WorldLinkDescriptor("minecraft:overworld", 0, 1, 1, 2, 1L, startTick, startTick + 31, 0L, 0L);
        try (LctkClipWriter writer = LctkClipWriter.create(
            clipPath, clipId, 1, 1L, 1_700_000_000_000L, LctkFormat.FidelityMode.LOSSLESS_FORENSIC, 32,
            LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D), actors, link, null)) {
            writer.appendGop(gop0);
            writer.finish(1_700_000_001_600L, false);
        }
    }

    private static void writeSampleCombatClip(
        final Path clipPath, final UUID clipId, final UUID attackerUuid, final UUID victimUuid
    ) throws Exception {
        final List<LctkOffHeapGopView.ActorTickInput> aTicks = new ArrayList<>();
        final List<LctkOffHeapGopView.ActorTickInput> vTicks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            final long ns = 1_000_000_000L + i * 50_000_000L;
            aTicks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    ns, 0, 0, 10.0 + i * 0.1, 64.0, 0.0, 90.0f, 5.0f, i, 12_000, 200, 5L, (byte) 0, 0L));
            vTicks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    ns, 0, 0, 13.0, 64.0, 0.0, -90.0f, 0.0f, i, 15_000, 300, 1L, (byte) 0, 0L));
        }
        final ByteBuffer combatBuf = ByteBuffer.allocate(CombatExchange80B.BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        CombatExchange80B.writeTo(
            combatBuf, 0, 1_250_000_000L, 105L, 1, 2,
            (int) (10.5 * 4096), (int) (65.62 * 4096), 0, 0L, 90.0f, 5.0f,
            (int) (2.5 * 4096), 0, 0, (int) (0.3 * 4096), (int) (1.8 * 4096),
            255, (int) (2.2 * 4096), 500, 20_000, CombatExchange80B.FLAG_CRIT,
            10, (short) 200, (short) 400, (short) 0, 0);
        final byte[] combatRaw = new byte[CombatExchange80B.BYTES];
        combatBuf.get(0, combatRaw);

        final ByteBuffer gop0 =
            LctkOffHeapGopView.encodeGopDirect(
                0,
                100L,
                32,
                LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
                10.0,
                64.0,
                0.0,
                List.of(
                    new LctkOffHeapGopView.ActorGopInput(1, 0.15f, aTicks),
                    new LctkOffHeapGopView.ActorGopInput(2, 0.15f, vTicks)),
                List.of(new LctkOffHeapGopView.CombatEventInput(5, combatRaw)),
                List.of(new LctkOffHeapGopView.WorldDeltaRecord(5, 11, 64, 0, 1, 0, 0)),
                List.of(),
                List.of());

        final List<LctkClipWriter.ActorManifestEntry> actors = List.of(
            new LctkClipWriter.ActorManifestEntry(1, attackerUuid, 0, "Attacker", 770, 0, 0.15f),
            new LctkClipWriter.ActorManifestEntry(2, victimUuid, 0, "Victim", 770, 0, 0.15f)
        );
        final LctkClipWriter.WorldLinkDescriptor link =
            new LctkClipWriter.WorldLinkDescriptor("minecraft:overworld", 0, 0, 1, 1, 1L, 100L, 131L, 0L, 0L);

        try (LctkClipWriter writer =
            LctkClipWriter.create(
                clipPath,
                clipId,
                1,
                1L,
                1_700_000_000_000L,
                LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
                32,
                LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D)
                    | LctkFormat.trackBit(LctkFormat.TRACK_COMBAT_EXCHANGE)
                    | LctkFormat.trackBit(LctkFormat.TRACK_WORLD_DELTA_INLINE),
                actors,
                link,
                null)) {
            writer.appendGop(gop0);
            writer.finish(1_700_000_001_600L, false);
        }
    }

    private static KinematicTelemetryService fakeTelemetryService(
        final UUID clipId, final Path clipPath, final UUID bedrockModUuid
    ) {
        final var summary =
            new KinematicTelemetryService.ClipDataSummary(
                clipId, false, 4096L, 1_700_000_000_000L, 1_700_000_001_600L,
                "LOSSLESS_FORENSIC", "LINKED", 1, 2);
        final var handle = new KinematicTelemetryService.ClipDataHandle(clipId, clipPath, summary);
        return (KinematicTelemetryService) Proxy.newProxyInstance(
            KinematicTelemetryService.class.getClassLoader(),
            new Class<?>[]{KinematicTelemetryService.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "openClipDataAsync" -> CompletableFuture.completedFuture(handle);
                case "listClipsAsync" -> CompletableFuture.completedFuture(List.of(summary));
                case "actorSlotFor" -> bedrockModUuid.equals(args[0]) ? 99 : 1;
                case "actorMetadata" -> ((Integer) args[0]) == 99
                    ? new KinematicTelemetryService.ActorMetadata(
                        99, bedrockModUuid, KinematicTelemetryService.ActorKind.PLAYER, 770,
                        KinematicTelemetryService.CLIENT_FLAG_BEDROCK_GEYSER, Map.of())
                    : new KinematicTelemetryService.ActorMetadata(
                        1, UUID.randomUUID(), KinematicTelemetryService.ActorKind.PLAYER, 770, 0, Map.of());
                default -> null;
            }
        );
    }

    private static WorldHistoryService fakeHistoryService(
        final List<WorldHistoryService.ActionRecord> ops
    ) {
        return (WorldHistoryService) Proxy.newProxyInstance(
            WorldHistoryService.class.getClassLoader(),
            new Class<?>[]{WorldHistoryService.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "lookupRadiusAsync" -> CompletableFuture.completedFuture(ops);
                default -> null;
            }
        );
    }

    private static final class RecordingVirtualActors implements VirtualActorPacketService {
        final List<Integer> spawnedIds = new ArrayList<>();
        final List<VirtualPlayerProfile> spawnedProfiles = new ArrayList<>();
        final List<EntityType> spawnedNonPlayerTypes = new ArrayList<>();
        final List<AnimationAction> animations = new ArrayList<>();
        final List<Material> equippedMaterials = new ArrayList<>();
        int hurtCount;
        int moveCount;
        double lastMoveX;
        int poseCount;
        int activeCameraTarget = -1;
        int despawnAllCount;

        @Override
        public boolean spawnVirtualPlayer(
            final UUID viewerUuid, final int virtualEntityId, final VirtualPlayerProfile profile,
            final double x, final double y, final double z, final float yaw, final float pitch, final float headYaw
        ) {
            this.spawnedIds.add(virtualEntityId);
            this.spawnedProfiles.add(profile);
            return true;
        }

        @Override
        public boolean spawnVirtualEntity(
            final UUID viewerUuid, final int virtualEntityId, final UUID entityUuid, final EntityType entityType,
            final double x, final double y, final double z, final float yaw, final float pitch, final float headYaw
        ) {
            this.spawnedIds.add(virtualEntityId);
            this.spawnedNonPlayerTypes.add(entityType);
            return true;
        }

        @Override
        public boolean hurtAnimation(final UUID viewerUuid, final int virtualEntityId, final float hurtYaw) {
            this.hurtCount++;
            return true;
        }

        @Override
        public boolean setEquipmentMaterials(
            final UUID viewerUuid, final int virtualEntityId, final Map<EquipmentSlot, Material> equipment
        ) {
            this.equippedMaterials.addAll(equipment.values());
            return true;
        }

        @Override
        public boolean moveAndLook(
            final UUID viewerUuid, final int virtualEntityId,
            final double x, final double y, final double z, final float yaw, final float pitch, final float headYaw,
            final boolean onGround
        ) {
            this.moveCount++;
            this.lastMoveX = x;
            return true;
        }

        @Override
        public boolean setPoseFlags(final UUID viewerUuid, final int virtualEntityId, final int poseFlags) {
            this.poseCount++;
            return true;
        }

        @Override
        public boolean animate(final UUID viewerUuid, final int virtualEntityId, final AnimationAction action) {
            this.animations.add(action);
            return true;
        }

        @Override
        public boolean setCameraTarget(final UUID viewerUuid, final int virtualEntityId) {
            this.activeCameraTarget = virtualEntityId;
            return true;
        }

        @Override
        public boolean resetCamera(final UUID viewerUuid) {
            this.activeCameraTarget = -1;
            return true;
        }

        @Override
        public int despawnVirtualActors(final UUID viewerUuid, final int... virtualEntityIds) {
            return virtualEntityIds.length;
        }

        @Override
        public int despawnAllForViewer(final UUID viewerUuid) {
            this.despawnAllCount++;
            this.activeCameraTarget = -1;
            return this.spawnedIds.size();
        }
    }

    private static final class RecordingViewerAdapter implements ReplayViewerAdapter {
        final List<String> blockPreviews = new ArrayList<>();
        final List<String> restoredBlocks = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        int lookRaysRendered;
        int targetAabbsRendered;
        String lastActionBar;

        @Override
        public void sendBlockPreview(final UUID viewerUuid, final int x, final int y, final int z, final String spec) {
            this.blockPreviews.add(x + "," + y + "," + z + "=" + spec);
        }

        @Override
        public void restoreLiveBlock(final UUID viewerUuid, final int x, final int y, final int z) {
            this.restoredBlocks.add(x + "," + y + "," + z);
        }

        @Override
        public void renderLookRay(
            final UUID viewerUuid, final double eyeX, final double eyeY, final double eyeZ,
            final float yawDeg, final float pitchDeg, final double lengthBlocks
        ) {
            this.lookRaysRendered++;
        }

        @Override
        public void renderTargetAabb(
            final UUID viewerUuid, final double cx, final double cy, final double cz,
            final double halfWidth, final double height
        ) {
            this.targetAabbsRendered++;
        }

        @Override
        public void sendActionBar(final UUID viewerUuid, final String text) {
            this.lastActionBar = text;
        }

        @Override
        public void sendMessage(final UUID viewerUuid, final String text) {
            this.messages.add(text);
        }

        @Override
        public CachedSkin resolveCachedSkin(final UUID playerUuid, final String fallbackName) {
            return new CachedSkin("skinVal", "skinSig");
        }
    }
}
