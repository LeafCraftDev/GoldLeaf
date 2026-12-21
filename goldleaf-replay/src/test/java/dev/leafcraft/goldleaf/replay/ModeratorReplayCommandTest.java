package dev.leafcraft.goldleaf.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.kinematics.CombatExchange80B;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Headless Gate 1 unit tests for {@link ModeratorReplayCommand}, {@link ReplayHotbarController.SnapshotStore},
 * and {@link ReplaySessionController} playback/edge-case controls ({@code goldleaf-ADR-057} {@code LCTK-07}).
 */
final class ModeratorReplayCommandTest {

    @TempDir Path tempDir;

    @Test
    void moderatorReplayCommandHandlesAllSubcommandsPermissionsErrorsAndSuggestions() throws Exception {
        final UUID clipId = UUID.randomUUID();
        final Path clipPath = tempDir.resolve(clipId + ".lctk");
        writeTwoActorClip(clipPath, clipId);

        final UUID modId = UUID.randomUUID();
        final List<String> sentMessages = new ArrayList<>();
        final AtomicBoolean hasPovPerm = new AtomicBoolean(true);
        final AtomicInteger startedCount = new AtomicInteger();
        final AtomicInteger stoppedCount = new AtomicInteger();
        final AtomicBoolean uiState = new AtomicBoolean(false);

        final World fakeWorld = fakeWorld("minecraft:overworld", 1200L);
        final Player fakePlayer = fakePlayer(modId, fakeWorld, new Location(fakeWorld, 10, 64, 20), sentMessages, hasPovPerm);
        final CommandSourceStack playerStack = fakeStack(fakePlayer);

        final List<String> consoleMessages = new ArrayList<>();
        final CommandSender fakeConsole = fakeConsole(consoleMessages);
        final CommandSourceStack consoleStack = fakeStack(fakeConsole);

        final List<WorldHistoryService.ActionRecord> tunnelOps = List.of(
            new WorldHistoryService.ActionRecord(
                "minecraft:overworld", 1000L, 10, 64, 20, 1, "Miner",
                WorldHistoryService.ActionType.BLOCK_BREAK, "minecraft:stone", "minecraft:air", 0, 0L, ""),
            new WorldHistoryService.ActionRecord(
                "minecraft:overworld", 1005L, 11, 64, 20, 1, "Miner",
                WorldHistoryService.ActionType.BLOCK_BREAK, "minecraft:iron_ore", "minecraft:air", 0, 0L, "")
        );
        final AtomicBoolean failClipOpen = new AtomicBoolean(false);
        final AtomicBoolean failTunnelLookup = new AtomicBoolean(false);
        final KinematicTelemetryService telemetry = fakeTelemetry(clipId, clipPath, failClipOpen);
        final WorldHistoryService history = fakeHistory(tunnelOps, failTunnelLookup);
        final StubVirtualActors virtualActors = new StubVirtualActors();
        final StubViewerAdapter viewerAdapter = new StubViewerAdapter();

        try (ReplaySessionController controller = new ReplaySessionController(
            () -> telemetry, () -> virtualActors, () -> history, viewerAdapter, Runnable::run)) {
            final ModeratorReplayCommand cmd = new ModeratorReplayCommand(
                controller,
                p -> startedCount.incrementAndGet(),
                p -> stoppedCount.incrementAndGet(),
                p -> uiState.getAndSet(!uiState.get()) ? false : true,
                (key, fallback) -> fallback
            );

            assertEquals(ModeratorReplayCommand.PERM_USE, cmd.permission());
            final Collection<String> allSuggest = cmd.suggest(playerStack, new String[0]);
            assertTrue(allSuggest.contains("clip"));
            assertTrue(allSuggest.contains("tunnel"));
            final Collection<String> filteredSuggest = cmd.suggest(playerStack, new String[]{"st"});
            assertEquals(List.of("step", "stop"), List.copyOf(filteredSuggest));
            assertTrue(cmd.suggest(playerStack, new String[]{"clip", "abc"}).isEmpty());

            // Console sender rejected.
            cmd.execute(consoleStack, new String[]{"list"});
            assertTrue(consoleMessages.stream().anyMatch(m -> m.contains("in-game moderators")));

            // Empty args prints usage; unknown subcommand prints message.
            cmd.execute(playerStack, new String[0]);
            assertTrue(sentMessages.removeLast().contains("Usage:"));
            cmd.execute(playerStack, new String[]{"bogus"});
            assertTrue(sentMessages.removeLast().contains("Unknown replay subcommand: bogus"));

            // No-active-session branches for all controls.
            cmd.execute(playerStack, new String[]{"pause"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"resume"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"speed"});
            assertTrue(sentMessages.removeLast().contains("Usage: /glreplay speed"));
            cmd.execute(playerStack, new String[]{"speed", "2.0"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"speed", "notanumber"});
            assertTrue(sentMessages.removeLast().contains("between 0.25 and 4.0"));
            cmd.execute(playerStack, new String[]{"step"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"seek"});
            assertTrue(sentMessages.removeLast().contains("Usage: /glreplay seek"));
            cmd.execute(playerStack, new String[]{"seek", "105"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"overlay"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"ui"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));
            cmd.execute(playerStack, new String[]{"stop"});
            assertTrue(sentMessages.removeLast().contains("No active replay"));

            // List when global KinematicTelemetryService is not registered.
            cmd.execute(playerStack, new String[]{"list"});
            assertTrue(sentMessages.removeLast().contains("unavailable"));

            // Clip usage, invalid UUID, and async failure path.
            cmd.execute(playerStack, new String[]{"clip"});
            assertTrue(sentMessages.removeLast().contains("Usage: /glreplay clip"));
            cmd.execute(playerStack, new String[]{"clip", "not-a-uuid"});
            assertTrue(sentMessages.removeLast().contains("Invalid clip UUID"));

            failClipOpen.set(true);
            cmd.execute(playerStack, new String[]{"clip", clipId.toString()});
            assertTrue(sentMessages.removeLast().contains("Unable to start clip replay"));
            failClipOpen.set(false);

            // Successful clip start + full playback control suite.
            cmd.execute(playerStack, new String[]{"clip", clipId.toString(), "overlay"});
            assertEquals(1, startedCount.get());
            assertTrue(sentMessages.removeLast().contains("Started clip replay"));
            assertTrue(controller.hasActiveSession(modId));
            assertEquals(1, controller.activeSessionCount());
            assertNotNull(controller.statusFor(modId));

            cmd.execute(playerStack, new String[]{"pause"});
            assertTrue(sentMessages.removeLast().contains("paused"));
            cmd.execute(playerStack, new String[]{"resume"});
            assertTrue(sentMessages.removeLast().contains("resumed"));
            cmd.execute(playerStack, new String[]{"speed", "2.0"});
            assertTrue(sentMessages.removeLast().contains("2.0x"));
            cmd.execute(playerStack, new String[]{"speed", "99.0"});
            assertTrue(sentMessages.removeLast().contains("between 0.25 and 4.0"));
            cmd.execute(playerStack, new String[]{"step", "3"});
            assertTrue(sentMessages.removeLast().contains("Stepped replay by 3"));
            cmd.execute(playerStack, new String[]{"step", "badlong"});
            assertTrue(sentMessages.removeLast().contains("Stepped replay by 1"));
            cmd.execute(playerStack, new String[]{"seek", "105"});
            assertTrue(sentMessages.removeLast().contains("Seeked replay to tick 105"));
            cmd.execute(playerStack, new String[]{"overlay"});
            assertTrue(sentMessages.removeLast().contains("disabled"));
            cmd.execute(playerStack, new String[]{"overlay"});
            assertTrue(sentMessages.removeLast().contains("enabled"));
            cmd.execute(playerStack, new String[]{"ui"});
            assertTrue(sentMessages.removeLast().contains("enabled"));
            cmd.execute(playerStack, new String[]{"ui"});
            assertTrue(sentMessages.removeLast().contains("restored"));

            // POV permission check, lock, out-of-range fail, and reset.
            hasPovPerm.set(false);
            cmd.execute(playerStack, new String[]{"pov", "0"});
            assertTrue(sentMessages.removeLast().contains("Missing permission"));
            hasPovPerm.set(true);
            cmd.execute(playerStack, new String[]{"pov", "0"});
            assertTrue(sentMessages.removeLast().contains("actor #0"));
            cmd.execute(playerStack, new String[]{"pov", "badint"});
            assertTrue(sentMessages.removeLast().contains("actor #0"));
            cmd.execute(playerStack, new String[]{"pov", "99"});
            assertTrue(sentMessages.removeLast().contains("Unable to change POV"));
            cmd.execute(playerStack, new String[]{"pov", "off"});
            assertTrue(sentMessages.removeLast().contains("reset"));

            // Seek pauses the session; unpause via togglePaused, advance a tick, then pause again.
            assertFalse(controller.togglePaused(modId));
            assertTrue(controller.tickSession(modId));
            assertTrue(controller.togglePaused(modId));
            assertEquals(4.0, controller.cycleSpeed(modId), 1e-6);
            assertEquals(0.25, controller.cycleSpeed(modId), 1e-6);
            assertEquals(0, controller.cyclePovActor(modId));
            assertEquals(1, controller.cyclePovActor(modId));
            assertEquals(-1, controller.cyclePovActor(modId));

            // Stop active clip session.
            cmd.execute(playerStack, new String[]{"stop"});
            assertTrue(sentMessages.removeLast().contains("stopped"));
            assertFalse(controller.hasActiveSession(modId));

            // Tunnel failure & success paths.
            failTunnelLookup.set(true);
            cmd.execute(playerStack, new String[]{"tunnel", "*", "16", "60"});
            assertTrue(sentMessages.removeLast().contains("Unable to start tunnel replay"));
            failTunnelLookup.set(false);

            cmd.execute(playerStack, new String[]{"tunnel", "Miner", "16", "120"});
            assertTrue(sentMessages.removeLast().contains("Started tunnel replay"));
            assertTrue(controller.stepTicks(modId, 2L));
            assertTrue(controller.stepTicks(modId, -1L));
            assertFalse(controller.toggleOverlays(modId));
            assertTrue(controller.toggleOverlays(modId));
            assertFalse(controller.togglePaused(modId));
            assertTrue(controller.tickSession(modId));
            controller.onViewerQuit(modId);
            assertFalse(controller.hasActiveSession(modId));
        }

        // SnapshotStore edge cases (invalid length, isInstalled, clear).
        final var store = new ReplayHotbarController.SnapshotStore<String>();
        assertFalse(store.isInstalled(modId));
        assertThrows(IllegalArgumentException.class, () -> store.installIfAbsent(modId, new String[3]));
        assertTrue(store.installIfAbsent(modId, new String[ReplayHotbarController.HOTBAR_SLOTS]));
        assertTrue(store.isInstalled(modId));
        store.clear();
        assertEquals(0, store.activeCount());
        assertNull(store.removeSnapshot(modId));
    }

    @Test
    void sessionControllerRejectsUnavailableServicesAndEmptyHistoryGracefully() {
        final UUID viewerId = UUID.randomUUID();
        final UUID clipId = UUID.randomUUID();
        final StubViewerAdapter viewer = new StubViewerAdapter();
        try (ReplaySessionController controller = new ReplaySessionController(
            () -> null, () -> null, () -> null, viewer, Runnable::run)) {
            assertTrue(controller.startClipReplayAsync(viewerId, clipId, false).isCompletedExceptionally());
            assertTrue(controller.startBlockHistoryReplayAsync(
                viewerId, "minecraft:overworld", 0, 64, 0, 8, null, 0L, 100L).isCompletedExceptionally());
            assertEquals(1.0, controller.cycleSpeed(viewerId), 1e-6);
            assertEquals(-1, controller.cyclePovActor(viewerId));
            assertFalse(controller.toggleOverlays(viewerId));
            assertFalse(controller.togglePaused(viewerId));
            assertFalse(controller.tickSession(viewerId));
            assertNull(controller.statusFor(viewerId));
            assertFalse(controller.setPovActor(viewerId, 0));
            assertFalse(controller.setSpeed(viewerId, 1.0));
            assertThrows(IllegalArgumentException.class, () -> controller.setSpeed(viewerId, 0.05));
            assertThrows(IllegalArgumentException.class, () -> controller.setSpeed(viewerId, 10.0));
        }

        // Empty block history returns failed future.
        final WorldHistoryService emptyHistory = fakeHistory(List.of(), new AtomicBoolean(false));
        try (ReplaySessionController controller = new ReplaySessionController(
            () -> null, () -> null, () -> emptyHistory, viewer, Runnable::run)) {
            assertTrue(controller.startBlockHistoryReplayAsync(
                viewerId, "minecraft:overworld", 0, 64, 0, 8, null, 0L, 100L).isCompletedExceptionally());
        }
    }

    private static void writeTwoActorClip(final Path clipPath, final UUID clipId) throws Exception {
        final List<LctkOffHeapGopView.ActorTickInput> aTicks = new ArrayList<>();
        final List<LctkOffHeapGopView.ActorTickInput> bTicks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            final long ns = 1_000_000_000L + i * 50_000_000L;
            aTicks.add(new LctkOffHeapGopView.ActorTickInput(
                ns, 0, 0, 10.0 + i * 0.1, 64.0, 0.0, 90.0f, 5.0f, i, 12_000, 200, 12L, (byte) 0, 4L));
            bTicks.add(new LctkOffHeapGopView.ActorTickInput(
                ns, 0, 0, 13.0, 64.0, 0.0, -90.0f, 0.0f, i, 15_000, 300, 1L, (byte) 0, 0L));
        }
        final ByteBuffer combatBuf = ByteBuffer.allocate(CombatExchange80B.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        CombatExchange80B.writeTo(
            combatBuf, 0, 1_250_000_000L, 105L, 1, 2,
            (int) (10.5 * 4096), (int) (65.62 * 4096), 0, 0L, 90.0f, 5.0f,
            (int) (2.5 * 4096), 0, 0, (int) (0.3 * 4096), (int) (1.8 * 4096),
            255, (int) (2.2 * 4096), 500, 20_000, 0,
            10, (short) 200, (short) 400, (short) 0, 0);
        final byte[] combatRaw = new byte[CombatExchange80B.BYTES];
        combatBuf.get(0, combatRaw);

        final ByteBuffer gop0 = LctkOffHeapGopView.encodeGopDirect(
            0, 100L, 32, LctkFormat.FidelityMode.LOSSLESS_FORENSIC, 10.0, 64.0, 0.0,
            List.of(
                new LctkOffHeapGopView.ActorGopInput(1, 0.15f, aTicks),
                new LctkOffHeapGopView.ActorGopInput(2, 0.15f, bTicks)),
            List.of(new LctkOffHeapGopView.CombatEventInput(5, combatRaw)),
            List.of(new LctkOffHeapGopView.WorldDeltaRecord(5, 11, 64, 0, 0, 1, 0)),
            List.of(),
            List.of());
        final List<LctkClipWriter.ActorManifestEntry> actors = List.of(
            new LctkClipWriter.ActorManifestEntry(1, UUID.randomUUID(), 0, "Alpha", 770, 0, 0.15f),
            new LctkClipWriter.ActorManifestEntry(2, UUID.randomUUID(), 1, "Zombie", 770, 0, 0.15f));
        final LctkClipWriter.WorldLinkDescriptor link =
            new LctkClipWriter.WorldLinkDescriptor("minecraft:overworld", 0, 0, 1, 1, 1L, 100L, 131L, 0L, 0L);
        try (LctkClipWriter writer = LctkClipWriter.create(
            clipPath, clipId, 1, 1L, 1_700_000_000_000L, LctkFormat.FidelityMode.LOSSLESS_FORENSIC, 32,
            LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D)
                | LctkFormat.trackBit(LctkFormat.TRACK_COMBAT_EXCHANGE)
                | LctkFormat.trackBit(LctkFormat.TRACK_WORLD_DELTA_INLINE),
            actors, link, null)) {
            writer.appendGop(gop0);
            writer.finish(1_700_000_001_600L, false);
        }
    }

    private static World fakeWorld(final String name, final long gameTime) {
        return (World) Proxy.newProxyInstance(
            World.class.getClassLoader(),
            new Class<?>[]{World.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getGameTime" -> gameTime;
                default -> null;
            });
    }

    private static Player fakePlayer(
        final UUID id,
        final World world,
        final Location loc,
        final List<String> messages,
        final AtomicBoolean hasPovPerm
    ) {
        return (Player) Proxy.newProxyInstance(
            Player.class.getClassLoader(),
            new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getWorld" -> world;
                case "getLocation" -> loc;
                case "hasPermission" -> {
                    final String perm = args != null && args.length > 0 ? String.valueOf(args[0]) : "";
                    yield ModeratorReplayCommand.PERM_POV.equals(perm) ? hasPovPerm.get() : true;
                }
                case "sendMessage" -> {
                    if (args != null && args.length > 0) {
                        messages.add(args[0] instanceof Component c ? c.toString() : String.valueOf(args[0]));
                    }
                    yield null;
                }
                default -> null;
            });
    }

    private static CommandSender fakeConsole(final List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(
            CommandSender.class.getClassLoader(),
            new Class<?>[]{CommandSender.class},
            (proxy, method, args) -> {
                if ("sendMessage".equals(method.getName()) && args != null && args.length > 0) {
                    messages.add(String.valueOf(args[0]));
                }
                return null;
            });
    }

    private static CommandSourceStack fakeStack(final CommandSender sender) {
        return (CommandSourceStack) Proxy.newProxyInstance(
            CommandSourceStack.class.getClassLoader(),
            new Class<?>[]{CommandSourceStack.class},
            (proxy, method, args) -> "getSender".equals(method.getName()) ? sender : null);
    }

    private static KinematicTelemetryService fakeTelemetry(
        final UUID clipId, final Path clipPath, final AtomicBoolean failOpen
    ) {
        final var summary = new KinematicTelemetryService.ClipDataSummary(
            clipId, false, 2048L, 1_700_000_000_000L, 1_700_000_002_000L,
            "LOSSLESS_FORENSIC", "LINKED", 1, 2);
        final var handle = new KinematicTelemetryService.ClipDataHandle(clipId, clipPath, summary);
        return (KinematicTelemetryService) Proxy.newProxyInstance(
            KinematicTelemetryService.class.getClassLoader(),
            new Class<?>[]{KinematicTelemetryService.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "openClipDataAsync" -> failOpen.get()
                    ? CompletableFuture.failedFuture(new IllegalStateException("clip missing"))
                    : CompletableFuture.completedFuture(handle);
                case "listClipsAsync" -> CompletableFuture.completedFuture(List.of(summary));
                case "actorSlotFor" -> 1;
                case "actorMetadata" -> new KinematicTelemetryService.ActorMetadata(
                    1, UUID.randomUUID(), KinematicTelemetryService.ActorKind.PLAYER, 770, 0, Map.of());
                default -> null;
            });
    }

    private static WorldHistoryService fakeHistory(
        final List<WorldHistoryService.ActionRecord> ops, final AtomicBoolean failLookup
    ) {
        return (WorldHistoryService) Proxy.newProxyInstance(
            WorldHistoryService.class.getClassLoader(),
            new Class<?>[]{WorldHistoryService.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "lookupRadiusAsync" -> failLookup.get()
                    ? CompletableFuture.failedFuture(new IllegalStateException("history offline"))
                    : CompletableFuture.completedFuture(ops);
                default -> null;
            });
    }

    private static final class StubVirtualActors implements VirtualActorPacketService {
        @Override
        public boolean spawnVirtualPlayer(
            final UUID viewerUuid, final int virtualEntityId, final VirtualPlayerProfile profile,
            final double x, final double y, final double z, final float yaw, final float pitch, final float headYaw
        ) {
            return true;
        }

        @Override
        public boolean spawnVirtualEntity(
            final UUID viewerUuid, final int virtualEntityId, final UUID entityUuid, final EntityType entityType,
            final double x, final double y, final double z, final float yaw, final float pitch, final float headYaw
        ) {
            return true;
        }

        @Override
        public boolean hurtAnimation(final UUID viewerUuid, final int virtualEntityId, final float hurtYaw) {
            return true;
        }

        @Override
        public boolean setEquipmentMaterials(
            final UUID viewerUuid, final int virtualEntityId, final Map<EquipmentSlot, Material> equipment
        ) {
            return true;
        }

        @Override
        public boolean moveAndLook(
            final UUID viewerUuid, final int virtualEntityId, final double x, final double y, final double z,
            final float yaw, final float pitch, final float headYaw, final boolean onGround
        ) {
            return true;
        }

        @Override
        public boolean setPoseFlags(final UUID viewerUuid, final int virtualEntityId, final int poseFlags) {
            return true;
        }

        @Override
        public boolean animate(final UUID viewerUuid, final int virtualEntityId, final AnimationAction action) {
            return true;
        }

        @Override
        public boolean setCameraTarget(final UUID viewerUuid, final int virtualEntityId) {
            return true;
        }

        @Override
        public boolean resetCamera(final UUID viewerUuid) {
            return true;
        }

        @Override
        public int despawnVirtualActors(final UUID viewerUuid, final int... virtualEntityIds) {
            return virtualEntityIds.length;
        }

        @Override
        public int despawnAllForViewer(final UUID viewerUuid) {
            return 1;
        }
    }

    private static final class StubViewerAdapter implements ReplayViewerAdapter {
        @Override
        public void sendBlockPreview(final UUID viewerUuid, final int x, final int y, final int z, final String spec) {
        }

        @Override
        public void restoreLiveBlock(final UUID viewerUuid, final int x, final int y, final int z) {
        }

        @Override
        public void renderLookRay(
            final UUID viewerUuid, final double eyeX, final double eyeY, final double eyeZ,
            final float yawDeg, final float pitchDeg, final double lengthBlocks
        ) {
        }

        @Override
        public void renderTargetAabb(
            final UUID viewerUuid, final double cx, final double cy, final double cz,
            final double halfWidth, final double height
        ) {
        }

        @Override
        public void sendActionBar(final UUID viewerUuid, final String text) {
        }

        @Override
        public void sendMessage(final UUID viewerUuid, final String text) {
        }

        @Override
        public CachedSkin resolveCachedSkin(final UUID playerUuid, final String fallbackName) {
            return new CachedSkin("tex", "sig");
        }
    }
}
