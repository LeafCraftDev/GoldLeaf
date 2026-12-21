package dev.leafcraft.goldleaf.replay;

import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * Interactive Paper hotbar scrubber UI for active moderator replay sessions ({@code goldleaf-ADR-057}
 * {@code LCTK-07}, {@code S-001}, {@code S-002}, {@code F-001}).
 *
 * <p>Snapshots the moderator's hotbar slots {@code 0..8} before installing PDC-tagged scrubber
 * controls, cancels item drop/move/swap attempts while active, restores the original hotbar
 * deterministically on stop, quit, or disable ({@code S-002}), and strips any crash-leftover
 * PDC-marked control items on {@link PlayerJoinEvent}.</p>
 *
 * @governedBy goldleaf-ADR-057
 * @trace REQ-GL-STOR-012
 * @trace S-001
 * @trace S-002
 * @trace F-001
 */
public final class ReplayHotbarController implements Listener {

    static final int HOTBAR_SLOTS = 9;
    static final int SLOT_STEP_BACK = 0;
    static final int SLOT_PAUSE_RESUME = 1;
    static final int SLOT_STEP_FORWARD = 2;
    static final int SLOT_CYCLE_SPEED = 3;
    static final int SLOT_TOGGLE_OVERLAY = 4;
    static final int SLOT_CYCLE_POV = 5;
    static final int SLOT_STOP = 8;

    static final String ACTION_STEP_BACK = "step_back";
    static final String ACTION_PAUSE_RESUME = "pause_resume";
    static final String ACTION_STEP_FORWARD = "step_forward";
    static final String ACTION_CYCLE_SPEED = "cycle_speed";
    static final String ACTION_TOGGLE_OVERLAY = "toggle_overlay";
    static final String ACTION_CYCLE_POV = "cycle_pov";
    static final String ACTION_STOP = "stop";

    /** Pure-Java snapshot store separated for headless Gate 1 unit testing without a live Bukkit server. */
    static final class SnapshotStore<T> {
        private final ConcurrentHashMap<UUID, T[]> snapshots = new ConcurrentHashMap<>();

        boolean isInstalled(final UUID viewerUuid) {
            return this.snapshots.containsKey(viewerUuid);
        }

        boolean installIfAbsent(final UUID viewerUuid, final T[] currentHotbar) {
            Objects.requireNonNull(viewerUuid, "viewerUuid");
            Objects.requireNonNull(currentHotbar, "currentHotbar");
            if (currentHotbar.length != HOTBAR_SLOTS) {
                throw new IllegalArgumentException("Expected " + HOTBAR_SLOTS + " hotbar slots");
            }
            return this.snapshots.putIfAbsent(viewerUuid, Arrays.copyOf(currentHotbar, HOTBAR_SLOTS)) == null;
        }

        @Nullable T[] removeSnapshot(final UUID viewerUuid) {
            return this.snapshots.remove(viewerUuid);
        }

        int activeCount() {
            return this.snapshots.size();
        }

        void clear() {
            this.snapshots.clear();
        }
    }

    private final ReplaySessionController controller;
    private final NamespacedKey controlKey;
    private final SnapshotStore<@Nullable ItemStack> store = new SnapshotStore<>();

    public ReplayHotbarController(final Plugin plugin, final ReplaySessionController controller) {
        Objects.requireNonNull(plugin, "plugin");
        this.controller = Objects.requireNonNull(controller, "controller");
        this.controlKey = new NamespacedKey(plugin, "replay_control");
    }

    /** Installs the replay scrubber hotbar on {@code player}'s owning entity thread ({@code F-001}). */
    public boolean installForViewer(final Player player) {
        Objects.requireNonNull(player, "player");
        final UUID viewerId = player.getUniqueId();
        final PlayerInventory inv = player.getInventory();
        final @Nullable ItemStack[] saved = new ItemStack[HOTBAR_SLOTS];
        for (int i = 0; i < HOTBAR_SLOTS; i++) {
            final ItemStack item = inv.getItem(i);
            saved[i] = item == null ? null : item.clone();
        }
        if (!this.store.installIfAbsent(viewerId, saved)) {
            return false;
        }
        for (int i = 0; i < HOTBAR_SLOTS; i++) {
            inv.setItem(i, null);
        }
        inv.setItem(SLOT_STEP_BACK, createControlItem(Material.ARROW, "Step -5t", NamedTextColor.AQUA, ACTION_STEP_BACK));
        inv.setItem(
            SLOT_PAUSE_RESUME, createControlItem(Material.CLOCK, "Pause / Resume", NamedTextColor.YELLOW, ACTION_PAUSE_RESUME));
        inv.setItem(
            SLOT_STEP_FORWARD, createControlItem(Material.SPECTRAL_ARROW, "Step +5t", NamedTextColor.AQUA, ACTION_STEP_FORWARD));
        inv.setItem(
            SLOT_CYCLE_SPEED, createControlItem(Material.SUGAR, "Cycle Speed", NamedTextColor.GOLD, ACTION_CYCLE_SPEED));
        inv.setItem(
            SLOT_TOGGLE_OVERLAY,
            createControlItem(Material.ENDER_EYE, "Toggle Look/AABB Overlay", NamedTextColor.LIGHT_PURPLE, ACTION_TOGGLE_OVERLAY));
        inv.setItem(
            SLOT_CYCLE_POV, createControlItem(Material.SPYGLASS, "Cycle POV Camera", NamedTextColor.GREEN, ACTION_CYCLE_POV));
        inv.setItem(SLOT_STOP, createControlItem(Material.BARRIER, "Stop Replay", NamedTextColor.RED, ACTION_STOP));
        return true;
    }

    /** Restores {@code player}'s original snapshotted hotbar slots ({@code S-002}). */
    public boolean restoreForViewer(final Player player) {
        Objects.requireNonNull(player, "player");
        final @Nullable ItemStack[] saved = this.store.removeSnapshot(player.getUniqueId());
        if (saved == null) {
            return false;
        }
        final PlayerInventory inv = player.getInventory();
        for (int i = 0; i < HOTBAR_SLOTS; i++) {
            inv.setItem(i, saved[i]);
        }
        return true;
    }

    /** Toggles the hotbar scrubber UI on or off for {@code player}. */
    public boolean toggleForViewer(final Player player) {
        if (this.store.isInstalled(player.getUniqueId())) {
            restoreForViewer(player);
            return false;
        }
        return installForViewer(player);
    }

    /** Restores hotbars for all online moderators on plugin disable ({@code S-002}). */
    public void restoreAllOnline() {
        for (final Player player : Bukkit.getOnlinePlayers()) {
            restoreForViewer(player);
        }
        this.store.clear();
    }

    /** Strips any PDC-tagged replay control items left behind by an unclean crash on join. */
    public int stripStaleControlItems(final Player player) {
        final PlayerInventory inv = player.getInventory();
        int removed = 0;
        for (int i = 0; i < inv.getSize(); i++) {
            if (readControlAction(inv.getItem(i)) != null) {
                inv.setItem(i, null);
                removed++;
            }
        }
        return removed;
    }

    @EventHandler
    public void onPlayerJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        if (!this.store.isInstalled(player.getUniqueId())) {
            stripStaleControlItems(player);
        }
    }

    @EventHandler
    public void onPlayerInteract(final PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        final Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK
            && action != Action.LEFT_CLICK_AIR && action != Action.LEFT_CLICK_BLOCK) {
            return;
        }
        final String controlAction = readControlAction(event.getItem());
        if (controlAction == null) {
            return;
        }
        event.setCancelled(true);
        final Player player = event.getPlayer();
        final UUID viewerId = player.getUniqueId();
        switch (controlAction) {
            case ACTION_STEP_BACK -> {
                if (this.controller.stepTicks(viewerId, -5L)) {
                    player.sendMessage(Component.text("Stepped replay -5 ticks.", NamedTextColor.AQUA));
                }
            }
            case ACTION_PAUSE_RESUME -> {
                final boolean paused = this.controller.togglePaused(viewerId);
                player.sendMessage(
                    Component.text(paused ? "Replay paused." : "Replay resumed.", NamedTextColor.YELLOW));
            }
            case ACTION_STEP_FORWARD -> {
                if (this.controller.stepTicks(viewerId, 5L)) {
                    player.sendMessage(Component.text("Stepped replay +5 ticks.", NamedTextColor.AQUA));
                }
            }
            case ACTION_CYCLE_SPEED -> {
                final double speed = this.controller.cycleSpeed(viewerId);
                player.sendMessage(Component.text("Replay speed: " + speed + "x", NamedTextColor.GOLD));
            }
            case ACTION_TOGGLE_OVERLAY -> {
                final boolean enabled = this.controller.toggleOverlays(viewerId);
                player.sendMessage(
                    Component.text(
                        "Forensic look-ray/AABB overlays " + (enabled ? "enabled." : "disabled."),
                        NamedTextColor.LIGHT_PURPLE
                    ));
            }
            case ACTION_CYCLE_POV -> {
                if (!player.hasPermission(ModeratorReplayCommand.PERM_POV)) {
                    player.sendMessage(
                        Component.text("Missing permission: " + ModeratorReplayCommand.PERM_POV, NamedTextColor.RED));
                    return;
                }
                final int actorIdx = this.controller.cyclePovActor(viewerId);
                player.sendMessage(
                    Component.text(
                        actorIdx < 0 ? "POV camera reset to free-fly." : "POV camera locked to actor #" + actorIdx + ".",
                        NamedTextColor.GREEN
                    ));
            }
            case ACTION_STOP -> {
                this.controller.stopSession(viewerId);
                restoreForViewer(player);
                player.sendMessage(Component.text("Replay stopped and cleaned up.", NamedTextColor.RED));
            }
            default -> {
                // Unknown control key ignored safely.
            }
        }
    }

    @EventHandler
    public void onPlayerDropItem(final PlayerDropItemEvent event) {
        if (this.store.isInstalled(event.getPlayer().getUniqueId())
            || readControlAction(event.getItemDrop().getItemStack()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerSwapHands(final PlayerSwapHandItemsEvent event) {
        if (this.store.isInstalled(event.getPlayer().getUniqueId())
            || readControlAction(event.getMainHandItem()) != null
            || readControlAction(event.getOffHandItem()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryClick(final InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player
            && (this.store.isInstalled(player.getUniqueId())
                || readControlAction(event.getCurrentItem()) != null
                || readControlAction(event.getCursor()) != null)) {
            event.setCancelled(true);
        }
    }

    private ItemStack createControlItem(
        final Material material, final String label, final NamedTextColor color, final String actionTag
    ) {
        final ItemStack stack = new ItemStack(material);
        final ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text(label, color));
            meta.getPersistentDataContainer().set(this.controlKey, PersistentDataType.STRING, actionTag);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private @Nullable String readControlAction(final @Nullable ItemStack item) {
        if (item == null || item.getType() == Material.AIR || !item.hasItemMeta()) {
            return null;
        }
        final ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return null;
        }
        return meta.getPersistentDataContainer().get(this.controlKey, PersistentDataType.STRING);
    }
}
