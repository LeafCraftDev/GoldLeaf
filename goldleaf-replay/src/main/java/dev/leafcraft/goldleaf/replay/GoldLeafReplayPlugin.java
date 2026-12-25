package dev.leafcraft.goldleaf.replay;

import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Standalone GoldLeaf companion replay plugin ({@code folia-supported: true}, zero NMS, zero
 * {@code PacketEvents}, zero reflection; {@code goldleaf-ADR-057} {@code LCTK-07}).
 *
 * <p>Drives moderator X-ray/bot tunnel replays and fine look-based combat/killaura {@code .lctk}
 * replays strictly through public {@code :GoldLeaf:folia-api} services
 * ({@link KinematicTelemetryService}, {@link VirtualActorPacketService},
 * {@link WorldHistoryService}) and pure-Java 17 {@code :anvil-api} codecs, executing per-viewer
 * playback ticks and hotbar scrubber updates on each viewer's owning Folia entity scheduler
 * ({@code F-001..F-003}) with deterministic {@code S-002} cleanup on stop, quit, and disable.</p>
 *
 * @governedBy goldleaf-ADR-057
 * @governedBy goldleaf-ADR-056
 * @trace REQ-GL-STOR-012
 * @trace S-001
 * @trace S-002
 * @trace S-005
 * @trace F-001
 */
public final class GoldLeafReplayPlugin extends JavaPlugin implements Listener {

    private ReplaySessionController controller;
    private ReplayHotbarController hotbarController;
    private final ConcurrentHashMap<UUID, Boolean> scheduledViewers = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.controller =
            new ReplaySessionController(
                KinematicTelemetryService::get,
                VirtualActorPacketService::get,
                WorldHistoryService::get,
                new ReplayViewerAdapter.BukkitAdapter()
            );
        this.hotbarController = new ReplayHotbarController(this, this.controller);
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(this.hotbarController, this);
        getLifecycleManager().registerEventHandler(
            LifecycleEvents.COMMANDS,
            event -> event.registrar().register(
                "glreplay",
                "GoldLeaf moderator spatial & combat clip replay",
                new ModeratorReplayCommand(
                    this.controller,
                    this::onReplayStarted,
                    this::onReplayStopped,
                    player -> this.hotbarController.toggleForViewer(player),
                    (key, fallback) -> getConfig().getString(key, fallback)
                )
            )
        );
    }

    @Override
    public void onDisable() {
        if (this.hotbarController != null) {
            this.hotbarController.restoreAllOnline();
        }
        if (this.controller != null) {
            this.controller.close();
        }
        this.scheduledViewers.clear();
    }

    @EventHandler
    public void onPlayerQuit(final PlayerQuitEvent event) {
        final Player player = event.getPlayer();
        final UUID playerId = player.getUniqueId();
        this.scheduledViewers.remove(playerId);
        if (this.hotbarController != null) {
            this.hotbarController.restoreForViewer(player);
        }
        if (this.controller != null) {
            this.controller.onViewerQuit(playerId);
        }
    }

    private void onReplayStarted(final Player player) {
        // Dispatch hotbar installation and tick loop strictly onto the player's owning Folia entity thread (F-001).
        player.getScheduler().run(
            this,
            task -> {
                if (!player.isOnline() || !this.controller.hasActiveSession(player.getUniqueId())) {
                    return;
                }
                this.hotbarController.installForViewer(player);
                ensureViewerTickLoop(player);
            },
            null
        );
    }

    private void onReplayStopped(final Player player) {
        player.getScheduler().run(
            this,
            task -> {
                if (player.isOnline()) {
                    this.hotbarController.restoreForViewer(player);
                }
            },
            null
        );
    }

    private void ensureViewerTickLoop(final Player player) {
        final UUID id = player.getUniqueId();
        if (!this.controller.hasActiveSession(id)) {
            return;
        }
        if (this.scheduledViewers.putIfAbsent(id, Boolean.TRUE) == null) {
            player.getScheduler().runAtFixedRate(
                this,
                task -> {
                    if (!this.controller.hasActiveSession(id) || !player.isOnline()) {
                        this.scheduledViewers.remove(id);
                        task.cancel();
                        return;
                    }
                    this.controller.tickSession(id);
                },
                () -> {
                    this.scheduledViewers.remove(id);
                    this.controller.onViewerQuit(id);
                },
                1L,
                1L
            );
        }
    }
}
