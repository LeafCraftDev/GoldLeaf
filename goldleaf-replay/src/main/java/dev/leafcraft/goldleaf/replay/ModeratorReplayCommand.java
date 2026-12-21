package dev.leafcraft.goldleaf.replay;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Moderator command handler ({@code /glreplay}) driving {@link ReplaySessionController} using
 * strictly public {@code :GoldLeaf:folia-api} commands, Adventure clickable components,
 * configurable {@code config.yml} messages ({@code S-007}), and Folia entity schedulers
 * ({@code F-001}, {@code S-005}, {@code LCTK-07}).
 *
 * @governedBy goldleaf-ADR-057
 * @trace REQ-GL-STOR-012
 * @trace S-004
 * @trace S-005
 * @trace S-007
 * @trace F-001
 */
public final class ModeratorReplayCommand implements BasicCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(ModeratorReplayCommand.class);

    public static final String PERM_USE = "goldleaf.replay.use";
    public static final String PERM_POV = "goldleaf.replay.pov";

    private static final List<String> SUBCOMMANDS =
        List.of("list", "clip", "tunnel", "pause", "resume", "speed", "step", "seek", "pov", "overlay", "ui", "stop");

    private final ReplaySessionController controller;
    private final Consumer<Player> onReplayStarted;
    private final Consumer<Player> onReplayStopped;
    private final Predicate<Player> onToggleHotbarUi;
    private final BiFunction<String, String, String> messageResolver;

    public ModeratorReplayCommand(
        final ReplaySessionController controller,
        final Consumer<Player> onReplayStarted,
        final Consumer<Player> onReplayStopped,
        final Predicate<Player> onToggleHotbarUi,
        final BiFunction<String, String, String> messageResolver
    ) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.onReplayStarted = Objects.requireNonNull(onReplayStarted, "onReplayStarted");
        this.onReplayStopped = Objects.requireNonNull(onReplayStopped, "onReplayStopped");
        this.onToggleHotbarUi = Objects.requireNonNull(onToggleHotbarUi, "onToggleHotbarUi");
        this.messageResolver = Objects.requireNonNull(messageResolver, "messageResolver");
    }

    @Override
    public String permission() {
        return PERM_USE;
    }

    @Override
    public void execute(final CommandSourceStack stack, final String[] args) {
        final CommandSender sender = stack.getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg("no-console", "Only in-game moderators can view spatial replays."));
            return;
        }
        if (args.length == 0) {
            player.sendMessage(
                msg(
                    "usage",
                    "Usage: /glreplay <list|clip <uuid> [overlay]|tunnel [actor] [radius] [seconds]"
                        + "|pause|resume|speed <0.25..4>|step <ticks>|seek <tick>|pov [idx|off]|overlay|ui|stop>"
                ));
            return;
        }
        final UUID viewerId = player.getUniqueId();
        final String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "list" -> handleList(player);
            case "clip" -> handleClip(player, viewerId, args);
            case "tunnel" -> handleTunnel(player, viewerId, args);
            case "pause" -> player.sendMessage(
                this.controller.setPaused(viewerId, true)
                    ? msg("paused", "Replay paused.")
                    : msg("no-active-replay", "No active replay."));
            case "resume" -> player.sendMessage(
                this.controller.setPaused(viewerId, false)
                    ? msg("resumed", "Replay resumed.")
                    : msg("no-active-replay", "No active replay."));
            case "speed" -> handleSpeed(player, viewerId, args);
            case "step" -> handleStep(player, viewerId, args);
            case "seek" -> handleSeek(player, viewerId, args);
            case "pov" -> handlePov(player, viewerId, args);
            case "overlay" -> handleOverlay(player, viewerId);
            case "ui" -> handleUiToggle(player, viewerId);
            case "stop" -> {
                final boolean stopped = this.controller.stopSession(viewerId);
                this.onReplayStopped.accept(player);
                player.sendMessage(
                    stopped
                        ? msg("stopped", "Replay stopped and cleaned up.")
                        : msg("no-active-replay", "No active replay."));
            }
            default -> player.sendMessage(
                msg("unknown-subcommand", "Unknown replay subcommand: {sub}").replace("{sub}", sub));
        }
    }

    private void handleList(final Player player) {
        final KinematicTelemetryService telemetry = KinematicTelemetryService.get();
        if (telemetry == null) {
            player.sendMessage(msg("telemetry-unavailable", "KinematicTelemetryService is unavailable."));
            return;
        }
        telemetry.listClipsAsync().whenComplete((clips, err) -> {
            if (err != null) {
                LOGGER.warn("[GoldLeaf-Replay S-004] Failed listing .lctk clips", err);
                player.sendMessage(
                    msg("list-failed", "Failed listing clips: {error}")
                        .replace("{error}", safeErrorReason(err)));
                return;
            }
            if (clips.isEmpty()) {
                player.sendMessage(msg("list-empty", "No archived .lctk clips available."));
                return;
            }
            player.sendMessage(
                Component.text("Archived .lctk clips (" + clips.size() + ") - click to replay:", NamedTextColor.GOLD));
            for (final KinematicTelemetryService.ClipDataSummary c : clips) {
                player.sendMessage(formatClipSummaryRow(c));
            }
        });
    }

    /** Formats a clickable Adventure row for {@code /glreplay list}. */
    static Component formatClipSummaryRow(final KinematicTelemetryService.ClipDataSummary c) {
        final String shortId = c.clipId().toString().substring(0, 8);
        final long durationSec = Math.max(0L, (c.endWallMs() - c.startWallMs()) / 1000L);
        final Component playBtn = Component.text("[PLAY]", NamedTextColor.GREEN, TextDecoration.BOLD)
            .clickEvent(ClickEvent.runCommand("/glreplay clip " + c.clipId()))
            .hoverEvent(HoverEvent.showText(Component.text("Click to play clip " + c.clipId(), NamedTextColor.GREEN)));
        final Component overlayBtn = Component.text("[+OVERLAY]", NamedTextColor.AQUA, TextDecoration.BOLD)
            .clickEvent(ClickEvent.runCommand("/glreplay clip " + c.clipId() + " overlay"))
            .hoverEvent(
                HoverEvent.showText(
                    Component.text(
                        "Click to play with look-ray & rewound hitbox AABB overlays",
                        NamedTextColor.AQUA
                    )));
        return Component.text("  " + shortId + " ", NamedTextColor.YELLOW)
            .append(playBtn)
            .append(Component.space())
            .append(overlayBtn)
            .append(
                Component.text(
                    " actors=" + c.actorCount()
                        + " gops=" + c.gopCount()
                        + " " + durationSec + "s"
                        + " " + c.fidelityMode()
                        + (c.pinned() ? " [PINNED]" : ""),
                    NamedTextColor.GRAY
                ));
    }

    private void handleClip(final Player player, final UUID viewerId, final String[] args) {
        if (args.length < 2) {
            player.sendMessage(msg("clip-usage", "Usage: /glreplay clip <clipUuid> [overlay]"));
            return;
        }
        final UUID clipId;
        try {
            clipId = UUID.fromString(args[1]);
        } catch (final IllegalArgumentException ex) {
            LOGGER.warn("[GoldLeaf-Replay S-004] Invalid clip UUID '{}'", args[1], ex);
            player.sendMessage(msg("invalid-uuid", "Invalid clip UUID: {arg}").replace("{arg}", args[1]));
            return;
        }
        final boolean overlay = args.length >= 3 && "overlay".equalsIgnoreCase(args[2]);
        this.controller.startClipReplayAsync(viewerId, clipId, overlay).whenComplete((status, err) -> {
            if (err != null) {
                LOGGER.warn("[GoldLeaf-Replay S-004] Failed starting clip replay {}", clipId, err);
                player.sendMessage(
                    msg("clip-start-failed", "Unable to start clip replay: {error}")
                        .replace("{error}", safeErrorReason(err)));
                return;
            }
            this.onReplayStarted.accept(player);
            player.sendMessage(
                "Started clip replay " + clipId + " (" + status.actorCount()
                    + " actors, ticks " + status.startTick() + ".." + status.endTick() + ")"
            );
        });
    }

    private void handleTunnel(final Player player, final UUID viewerId, final String[] args) {
        final String actor = args.length >= 2 && !"*".equals(args[1]) ? args[1] : null;
        final int radius = args.length >= 3 ? parseIntOr(args[2], 16) : 16;
        final int seconds = args.length >= 4 ? parseIntOr(args[3], 300) : 300;
        final Location loc = player.getLocation();
        final long maxTick = player.getWorld().getGameTime();
        final long minTick = Math.max(0L, maxTick - seconds * 20L);
        this.controller
            .startBlockHistoryReplayAsync(
                viewerId,
                player.getWorld().getName(),
                loc.getBlockX(),
                loc.getBlockY(),
                loc.getBlockZ(),
                radius,
                actor,
                minTick,
                maxTick
            )
            .whenComplete((status, err) -> {
                if (err != null) {
                    LOGGER.warn("[GoldLeaf-Replay S-004] Failed starting tunnel replay", err);
                    player.sendMessage(
                        msg("tunnel-start-failed", "Unable to start tunnel replay: {error}")
                            .replace("{error}", safeErrorReason(err)));
                    return;
                }
                this.onReplayStarted.accept(player);
                player.sendMessage(
                    "Started tunnel replay (ticks " + status.startTick() + ".." + status.endTick() + ")"
                );
            });
    }

    private void handleSpeed(final Player player, final UUID viewerId, final String[] args) {
        if (args.length < 2) {
            player.sendMessage(msg("speed-usage", "Usage: /glreplay speed <0.25..4.0>"));
            return;
        }
        try {
            final double spd = Double.parseDouble(args[1]);
            player.sendMessage(
                this.controller.setSpeed(viewerId, spd)
                    ? "Replay speed set to " + spd + "x."
                    : msg("no-active-replay", "No active replay.")
            );
        } catch (final IllegalArgumentException ex) {
            LOGGER.warn("[GoldLeaf-Replay S-004] Invalid replay speed argument '{}'", args[1], ex);
            player.sendMessage(msg("speed-invalid", "Replay speed must be between 0.25 and 4.0."));
        }
    }

    private void handleStep(final Player player, final UUID viewerId, final String[] args) {
        final long delta = args.length >= 2 ? parseLongOr(args[1], 1L) : 1L;
        player.sendMessage(
            this.controller.stepTicks(viewerId, delta)
                ? "Stepped replay by " + delta + " ticks."
                : msg("no-active-replay", "No active replay.")
        );
    }

    private void handleSeek(final Player player, final UUID viewerId, final String[] args) {
        if (args.length < 2) {
            player.sendMessage(msg("seek-usage", "Usage: /glreplay seek <tick>"));
            return;
        }
        final long target = parseLongOr(args[1], 0L);
        player.sendMessage(
            this.controller.seekTick(viewerId, target)
                ? "Seeked replay to tick " + target + "."
                : msg("no-active-replay", "No active replay.")
        );
    }

    private void handlePov(final Player player, final UUID viewerId, final String[] args) {
        if (!player.hasPermission(PERM_POV)) {
            player.sendMessage(
                msg("missing-pov-permission", "Missing permission: {perm}").replace("{perm}", PERM_POV));
            return;
        }
        final int idx = (args.length >= 2 && !"off".equalsIgnoreCase(args[1]))
            ? parseIntOr(args[1], 0)
            : -1;
        player.sendMessage(
            this.controller.setPovActor(viewerId, idx)
                ? (idx < 0 ? msg("pov-reset", "POV camera reset.") : "POV camera locked to actor #" + idx + ".")
                : msg("pov-failed", "Unable to change POV camera.")
        );
    }

    private void handleOverlay(final Player player, final UUID viewerId) {
        if (!this.controller.hasActiveSession(viewerId)) {
            player.sendMessage(msg("no-active-replay", "No active replay."));
            return;
        }
        final boolean on = this.controller.toggleOverlays(viewerId);
        player.sendMessage("Forensic look-ray/AABB overlays " + (on ? "enabled." : "disabled."));
    }

    private void handleUiToggle(final Player player, final UUID viewerId) {
        if (!this.controller.hasActiveSession(viewerId)) {
            player.sendMessage(msg("no-active-replay", "No active replay."));
            return;
        }
        final boolean installed = this.onToggleHotbarUi.test(player);
        player.sendMessage("Replay hotbar scrubber UI " + (installed ? "enabled." : "restored."));
    }

    @Override
    public Collection<String> suggest(final CommandSourceStack stack, final String[] args) {
        if (args.length <= 1) {
            final String prefix = args.length == 1 ? args[0].toLowerCase(Locale.ROOT) : "";
            return SUBCOMMANDS.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        return List.of();
    }

    private String msg(final String key, final String fallback) {
        return this.messageResolver.apply("messages." + key, fallback);
    }

    private static String safeErrorReason(final Throwable err) {
        final Throwable cause = err.getCause() != null ? err.getCause() : err;
        return cause.getMessage() != null && !cause.getMessage().isBlank()
            ? cause.getMessage()
            : cause.getClass().getSimpleName();
    }

    private static int parseIntOr(final String s, final int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (final NumberFormatException ex) {
            LOGGER.warn("[GoldLeaf-Replay S-004] Invalid integer argument '{}', falling back to {}", s, fallback, ex);
            return fallback;
        }
    }

    private static long parseLongOr(final String s, final long fallback) {
        try {
            return Long.parseLong(s);
        } catch (final NumberFormatException ex) {
            LOGGER.warn("[GoldLeaf-Replay S-004] Invalid long argument '{}', falling back to {}", s, fallback, ex);
            return fallback;
        }
    }
}
