package dev.leafcraft.goldleaf.diagnostics;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.audit.GoldLeafAuditRollbackCoordinator;
import dev.leafcraft.goldleaf.audit.GoldLeafAuditService;
import dev.leafcraft.goldleaf.audit.GoldLeafClipArchiveService;
import dev.leafcraft.goldleaf.audit.GoldLeafWorldHistoryService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrRestoreCoordinator;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import dev.leafcraft.goldleaf.storage.StorageDaemonHistoryIpcClient;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkHistoryCli;
import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpCompactor;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified {@code /goldleaf history} (shorthand {@code /goldleaf h}) command router shared by
 * {@code goldleaf-ADR-054} (snapshots/rewind) and {@code goldleaf-ADR-055} (actions/inspect/lookup/rollback)
 * ({@code PITR-07}, {@code AUDIT-08}, {@code S-003}, {@code S-004}, {@code S-005}, {@code S-007}).
 *
 * <p>Implements fine-grained {@code goldleaf.history.*} RBAC, uniform {@code key:value} filter
 * grammar, sender-bound preview confirmation tokens ({@code confirm <token>} accepts zero policy
 * overrides), paginated {@code inspect}/{@code lookup} sessions, and configurable {@code S-007}
 * operator messages.</p>
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-055, goldleaf-ADR-011
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-003, S-004, S-005, S-007
 */
public final class GoldLeafHistoryCommand {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafHistoryCommand.class);
    private static final int PAGE_SIZE = 8;

    public static final String PERM_INSPECT = "goldleaf.history.inspect";
    public static final String PERM_LOOKUP = "goldleaf.history.lookup";
    public static final String PERM_ROLLBACK = "goldleaf.history.rollback";
    public static final String PERM_REWIND = "goldleaf.history.rewind";
    public static final String PERM_OVERRIDE = "goldleaf.history.override";
    public static final String PERM_ADMIN = "goldleaf.history.admin";
    public static final String PERM_CLIPS_LIST = "goldleaf.history.clips.list";
    public static final String PERM_CLIPS_RECORD = "goldleaf.history.clips.record";
    public static final String PERM_CLIPS_MANAGE = "goldleaf.history.clips.manage";

    private static final List<String> ALL_VERBS = List.of(
        "inspect", "lookup", "near", "page", "snapshots", "status", "checkpoint", "verify",
        "rewind", "rollback", "undo", "confirm", "cancel", "purge", "index", "clips"
    );

    private static final GoldLeafHistoryCommand GLOBAL = new GoldLeafHistoryCommand(
        GoldLeafPitrService.global(),
        GoldLeafAuditService.global(),
        null,
        null,
        System::currentTimeMillis
    );

    private final GoldLeafPitrService pitrService;
    private final GoldLeafAuditService auditService;
    private volatile @Nullable GoldLeafPitrRestoreCoordinator pitrCoordinator;
    private volatile @Nullable GoldLeafAuditRollbackCoordinator auditCoordinator;
    private volatile @Nullable StorageDaemonHistoryIpcClient storageDaemonClient;
    private volatile @Nullable GoldLeafClipArchiveService clipArchiveService;
    private volatile Function<Boolean, ClaimVerifier> claimVerifierSupplier =
        hasOverride -> ClaimVerifier.ALLOW_ALL;
    private final LongSupplier clockMillis;
    private final SecureRandom tokenRng = new SecureRandom();
    private final ConcurrentHashMap<String, PendingAction> pendingTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<String>> senderPages = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Boolean> inspectorWands = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UUID> lastUndoBySender = new ConcurrentHashMap<>();

    @FunctionalInterface
    private interface ConfirmedActionRunner {
        void run(CommandSender sender) throws IOException;
    }

    private record PendingAction(
        String token,
        String senderKey,
        long expiresAtMs,
        String summary,
        ConfirmedActionRunner runner
    ) {
    }

    /** Parsed unified {@code key:value} filter parameters for {@code /goldleaf history}. */
    public record ParsedArgs(
        @Nullable String timeSpec,
        @Nullable Long snapshotId,
        @Nullable Integer radius,
        boolean globalScope,
        int @Nullable [] box,
        int @Nullable [] region,
        @Nullable String worldName,
        @Nullable String actorName,
        @Nullable String excludeActorName,
        @Nullable String actionFilter,
        @Nullable String blockFilter,
        @Nullable String excludeBlockFilter,
        @Nullable Long causeId,
        @Nullable String containerPolicy,
        @Nullable String conflictPolicy,
        @Nullable String playersSelector,
        @Nullable String tierFilter,
        boolean previewFlag,
        List<String> positional
    ) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ParsedArgs other)) {
                return false;
            }
            return this.globalScope == other.globalScope
                && this.previewFlag == other.previewFlag
                && Objects.equals(this.timeSpec, other.timeSpec)
                && Objects.equals(this.snapshotId, other.snapshotId)
                && Objects.equals(this.radius, other.radius)
                && Arrays.equals(this.box, other.box)
                && Arrays.equals(this.region, other.region)
                && Objects.equals(this.worldName, other.worldName)
                && Objects.equals(this.actorName, other.actorName)
                && Objects.equals(this.excludeActorName, other.excludeActorName)
                && Objects.equals(this.actionFilter, other.actionFilter)
                && Objects.equals(this.blockFilter, other.blockFilter)
                && Objects.equals(this.excludeBlockFilter, other.excludeBlockFilter)
                && Objects.equals(this.causeId, other.causeId)
                && Objects.equals(this.containerPolicy, other.containerPolicy)
                && Objects.equals(this.conflictPolicy, other.conflictPolicy)
                && Objects.equals(this.playersSelector, other.playersSelector)
                && Objects.equals(this.tierFilter, other.tierFilter)
                && Objects.equals(this.positional, other.positional);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.timeSpec, this.snapshotId, this.radius, this.globalScope, this.worldName,
                this.actorName, this.excludeActorName, this.actionFilter, this.blockFilter,
                this.excludeBlockFilter, this.causeId, this.containerPolicy, this.conflictPolicy,
                this.playersSelector, this.tierFilter, this.previewFlag, this.positional
            );
            result = 31 * result + Arrays.hashCode(this.box);
            return 31 * result + Arrays.hashCode(this.region);
        }

        @Override
        public String toString() {
            return "ParsedArgs[timeSpec=" + this.timeSpec
                + ", snapshotId=" + this.snapshotId
                + ", radius=" + this.radius
                + ", globalScope=" + this.globalScope
                + ", box=" + Arrays.toString(this.box)
                + ", region=" + Arrays.toString(this.region)
                + ", worldName=" + this.worldName
                + ", actorName=" + this.actorName
                + ", excludeActorName=" + this.excludeActorName
                + ", actionFilter=" + this.actionFilter
                + ", blockFilter=" + this.blockFilter
                + ", excludeBlockFilter=" + this.excludeBlockFilter
                + ", causeId=" + this.causeId
                + ", containerPolicy=" + this.containerPolicy
                + ", conflictPolicy=" + this.conflictPolicy
                + ", playersSelector=" + this.playersSelector
                + ", tierFilter=" + this.tierFilter
                + ", previewFlag=" + this.previewFlag
                + ", positional=" + this.positional + "]";
        }
    }

    public static GoldLeafHistoryCommand global() {
        return GLOBAL;
    }

    public GoldLeafHistoryCommand(
        final GoldLeafPitrService pitrService,
        final GoldLeafAuditService auditService,
        final @Nullable GoldLeafPitrRestoreCoordinator pitrCoordinator,
        final @Nullable GoldLeafAuditRollbackCoordinator auditCoordinator,
        final LongSupplier clockMillis
    ) {
        this.pitrService = Objects.requireNonNull(pitrService, "pitrService");
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.pitrCoordinator = pitrCoordinator;
        this.auditCoordinator = auditCoordinator;
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public void attachCoordinators(
        final @Nullable GoldLeafPitrRestoreCoordinator pitrCoord,
        final @Nullable GoldLeafAuditRollbackCoordinator auditCoord
    ) {
        this.pitrCoordinator = pitrCoord;
        this.auditCoordinator = auditCoord;
    }

    public void attachStorageDaemonClient(final @Nullable StorageDaemonHistoryIpcClient client) {
        this.storageDaemonClient = client;
    }

    public void attachClipArchiveService(final @Nullable GoldLeafClipArchiveService service) {
        this.clipArchiveService = service;
    }

    public void setClaimVerifierSupplier(final Function<Boolean, ClaimVerifier> supplier) {
        this.claimVerifierSupplier = Objects.requireNonNull(supplier, "supplier");
    }

    /** Clears inspect-wand toggle state when a player disconnects ({@code S-002}). */
    public void onPlayerDisconnect(final UUID playerId) {
        if (playerId != null) {
            this.inspectorWands.remove(playerId);
        }
    }

    /** Returns {@code true} if {@code sender} holds any fine-grained {@code goldleaf.history.*} permission. */
    public static boolean hasAnyHistoryPermission(final CommandSender sender) {
        return sender.isOp()
            || sender.hasPermission(PERM_INSPECT)
            || sender.hasPermission(PERM_LOOKUP)
            || sender.hasPermission(PERM_ROLLBACK)
            || sender.hasPermission(PERM_REWIND)
            || sender.hasPermission(PERM_OVERRIDE)
            || sender.hasPermission(PERM_ADMIN)
            || sender.hasPermission(PERM_CLIPS_LIST)
            || sender.hasPermission(PERM_CLIPS_RECORD)
            || sender.hasPermission(PERM_CLIPS_MANAGE);
    }

    /** Returns whether {@code playerId} currently has the {@code /goldleaf history inspect} wand enabled. */
    public boolean isInspectWandEnabled(final UUID playerId) {
        return Boolean.TRUE.equals(this.inspectorWands.get(playerId));
    }

    /** Returns {@code true} if at least one player currently has the inspect wand enabled. */
    public boolean hasAnyInspectWandEnabled() {
        return !this.inspectorWands.isEmpty();
    }

    /** Dispatches an off-tick point inspection triggered by a live inspect-wand click ({@code S-005}). */
    public void inspectCoordinateAsync(
        final CommandSender sender,
        final String worldId,
        final int x,
        final int y,
        final int z
    ) {
        if (!this.auditService.isActive()) {
            return;
        }
        GoldLeafWorldHistoryService.global().offTickExecutor().execute(() -> {
            try {
                final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
                    worldId, x, y, z, Long.MIN_VALUE, Long.MAX_VALUE, false
                ).events();
                final List<String> lines = formatAuditLines(events);
                if (lines.isEmpty()) {
                    sender.sendMessage("No action history at " + worldId + " (" + x + "," + y + "," + z + ").");
                    return;
                }
                storeAndShowPage(sender, lines, 1);
            } catch (final IOException | RuntimeException ex) {
                LOGGER.warn("[GoldLeaf-History S-004] Inspect wand query failed at {} ({},{},{})", worldId, x, y, z, ex);
                sender.sendMessage("History inspect failed: " + ex.getMessage());
            }
        });
    }

    public void execute(final CommandSender sender, final String[] args) {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final GoldLeafConfig.History hist = cfg != null && cfg.history != null
            ? cfg.history
            : new GoldLeafConfig.History();
        if (args.length == 0) {
            sender.sendMessage(usageString());
            return;
        }
        final String verb = args[0].toLowerCase(Locale.ROOT);
        final String[] rest = new String[args.length - 1];
        System.arraycopy(args, 1, rest, 0, rest.length);

        // Keep wand-toggle, pagination, and cancel inline; offload disk and restore verbs off TickThread (S-005).
        if (TickThread.isTickThread() && requiresOffTickDispatch(verb, rest)) {
            GoldLeafWorldHistoryService.global().offTickExecutor().execute(() -> executeVerb(sender, verb, rest, hist));
            return;
        }
        executeVerb(sender, verb, rest, hist);
    }

    private static boolean requiresOffTickDispatch(final String verb, final String[] rest) {
        return switch (verb) {
            case "status", "snapshots", "lookup", "near", "checkpoint", "verify",
                 "rewind", "rollback", "undo", "confirm", "purge", "index", "clips" -> true;
            case "inspect" -> rest.length > 0;
            default -> false;
        };
    }

    private void executeVerb(
        final CommandSender sender,
        final String verb,
        final String[] rest,
        final GoldLeafConfig.History hist
    ) {
        try {
            switch (verb) {
                case "status" -> handleStatus(sender, hist);
                case "snapshots" -> handleSnapshots(sender, rest, hist);
                case "checkpoint" -> handleCheckpoint(sender, hist);
                case "verify" -> handleVerify(sender, hist);
                case "inspect" -> handleInspect(sender, rest, hist);
                case "lookup" -> handleLookup(sender, rest, hist);
                case "near" -> handleNear(sender, rest, hist);
                case "page" -> handlePage(sender, rest, hist);
                case "rewind" -> handleRewind(sender, rest, hist);
                case "rollback" -> handleRollback(sender, rest, hist);
                case "undo" -> handleUndo(sender, rest, hist);
                case "confirm" -> handleConfirm(sender, rest, hist);
                case "cancel" -> handleCancel(sender, rest);
                case "purge" -> handlePurge(sender, rest, hist);
                case "index" -> handleIndex(sender, rest, hist);
                case "clips" -> handleClips(sender, rest, hist);
                default -> sendMsg(sender, hist.commands.messages.invalidSyntax.replace("{detail}", "unknown verb '" + verb + "'"));
            }
        } catch (final IllegalArgumentException ex) {
            sendMsg(sender, hist.commands.messages.invalidSyntax.replace("{detail}", ex.getMessage()));
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-History S-004] Command '{}' failed for {}", verb, sender.getName(), ex);
            sender.sendMessage("History command failed: " + ex.getMessage());
        }
    }

    public List<String> tabComplete(final CommandSender sender, final String[] args) {
        if (!hasAnyHistoryPermission(sender)) {
            return List.of();
        }
        if (args.length <= 1) {
            final String prefix = args.length == 1 ? args[0].toLowerCase(Locale.ROOT) : "";
            final List<String> out = new ArrayList<>();
            for (final String v : ALL_VERBS) {
                if (v.startsWith(prefix)) {
                    out.add(v);
                }
            }
            return out;
        }
        final String verb = args[0].toLowerCase(Locale.ROOT);
        final String current = args[args.length - 1].toLowerCase(Locale.ROOT);
        final List<String> hints = switch (verb) {
            case "rewind" -> List.of("t:", "snapshot:", "r:", "box:", "region:", "w:", "containers:", "players:", "preview", "#preview");
            case "rollback" -> List.of("u:", "eu:", "cause:", "t:", "r:", "box:", "region:", "w:", "a:", "b:", "i:", "e:", "containers:", "conflicts:", "preview", "#preview");
            case "lookup" -> List.of("u:", "eu:", "cause:", "t:", "r:", "box:", "region:", "w:", "a:", "b:", "i:", "e:");
            case "near" -> List.of("5", "10", "t:", "u:", "a:", "b:", "e:");
            case "index" -> List.of("none", "bloom-hot", "bloom-full", "exact-full", "rebuild");
            case "clips" -> List.of("list", "info", "record", "pin", "unpin", "export", "purge");
            default -> List.of();
        };
        final List<String> out = new ArrayList<>();
        for (final String h : hints) {
            if (h.startsWith(current)) {
                out.add(h);
            }
        }
        return out;
    }

    private void handleStatus(final CommandSender sender, final GoldLeafConfig.History hist) {
        if (!checkPerm(sender, PERM_LOOKUP, hist)) {
            return;
        }
        final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;
        if (daemon != null && !this.pitrService.isActive() && !this.auditService.isActive()) {
            try {
                final StorageDaemonHistoryIpcClient.DaemonStatusResponse st = daemon.queryStatus();
                sender.sendMessage(
                    "GoldLeaf History Status (storage-daemon node=" + st.storageNodeId() + ")"
                        + " | snapshots[enabled=" + st.snapshotsEnabled()
                        + ", epochs=" + st.snapshotEpochCount()
                        + ", bytes=" + st.snapshotBytesUsed() + "/" + st.snapshotCapBytes() + "]"
                        + " | actions[enabled=" + st.actionsEnabled()
                        + ", segments=" + st.actionSegmentCount()
                        + ", bytes=" + st.actionBytesUsed() + "/" + st.actionCapBytes()
                        + ", secDedRepairs=" + st.secDedRepairsTotal() + "]"
                );
                return;
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-History S-004] storage-daemon status IPC failed", ex);
                sender.sendMessage("GoldLeaf storage-daemon status query failed: " + ex.getMessage());
                return;
            }
        }
        final GoldLeafPitrService.StatusSummary snap = this.pitrService.statusSummary();
        final GoldLeafAuditService.StatusSummary act = this.auditService.statusSummary();
        sender.sendMessage(
            "GoldLeaf History Status | snapshots[mode=" + snap.mode()
                + ", epochs=" + snap.epochCount()
                + ", bytes=" + snap.bytesUsed() + "/" + snap.maxArchiveBytes()
                + ", secDedRepairs=" + snap.secDedRepairsTotal()
                + ", faults=" + snap.quarantineFaultsTotal() + "]"
                + " | actions[mode=" + act.mode()
                + ", linked=" + act.linkedToSnapshots()
                + ", sidecar=" + act.sidecarMode()
                + ", segments=" + act.segmentCount()
                + ", bytes=" + act.bytesUsed() + "/" + act.maxArchiveBytes()
                + ", ringDrops=" + act.ringDropsTotal()
                + ", sidecarFallbacks=" + act.sidecarFallbacksTotal()
                + ", lodCompactions=" + act.lodCompactedSegmentsTotal()
                + ", burstFolds=" + act.burstFoldedEventsTotal() + "]"
        );
    }

    private void handleSnapshots(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_LOOKUP, hist)) {
            return;
        }
        if (!this.pitrService.isActive()) {
            sendMsg(sender, hist.commands.messages.snapshotsDisabled);
            return;
        }
        final ParsedArgs parsed = parseKeyValues(args);
        final List<EpochSnapshot> snaps = this.pitrService.listSnapshots();
        final List<String> lines = new ArrayList<>();
        for (final EpochSnapshot s : snaps) {
            if (parsed.tierFilter() != null && !s.tier().name().equalsIgnoreCase(parsed.tierFilter())) {
                continue;
            }
            lines.add(
                "snapshot#" + s.epochId()
                    + " tier=" + s.tier().name()
                    + " time=" + Instant.ofEpochMilli(s.wallTimeMillis())
                    + " entries=" + s.entries().size()
            );
        }
        if (lines.isEmpty()) {
            sender.sendMessage("No retained snapshots found.");
            return;
        }
        storeAndShowPage(sender, lines, 1);
    }

    private void handleCheckpoint(
        final CommandSender sender,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_ADMIN, hist)) {
            return;
        }
        if (!this.pitrService.isActive()) {
            sendMsg(sender, hist.commands.messages.snapshotsDisabled);
            return;
        }
        stageLoadedChunksForCheckpoint();
        final EpochSnapshot committed = this.pitrService.flushStagedEpochNow(
            this.clockMillis.getAsLong(), EpochTier.HOT
        );
        if (committed == null) {
            sender.sendMessage("No staged chunk or playerdata changes pending for a new snapshot checkpoint.");
            return;
        }
        sender.sendMessage(
            "Committed snapshot#" + committed.epochId()
                + " tier=" + committed.tier().name()
                + " time=" + Instant.ofEpochMilli(committed.wallTimeMillis())
                + " entries=" + committed.entries().size()
        );
    }

    private void handleVerify(
        final CommandSender sender,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_ADMIN, hist)) {
            return;
        }
        boolean checkedAny = false;
        final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;
        if (daemon != null && !this.pitrService.isActive() && !this.auditService.isActive()) {
            final StorageDaemonHistoryIpcClient.DaemonHealthResponse health = daemon.queryHealth();
            final StorageDaemonHistoryIpcClient.DaemonStatusResponse st = daemon.queryStatus();
            sender.sendMessage(
                "Storage-daemon verify: node=" + health.storageNodeId()
                    + " state=" + health.storageState()
                    + " walBacklogBytes=" + health.walBacklogBytes()
                    + " epochs=" + st.snapshotEpochCount()
                    + " segments=" + st.actionSegmentCount()
                    + " secDedRepairs=" + st.secDedRepairsTotal()
            );
            return;
        }
        if (this.pitrService.isActive()) {
            checkedAny = true;
            final LcpArchiveEngine.VerifyReport pitrRep = this.pitrService.verifyArchive();
            sender.sendMessage(
                "Snapshots verify: ok=" + pitrRep.healthy()
                    + " epochs=" + pitrRep.epochsChecked()
                    + " slabs=" + pitrRep.slabsVerified()
                    + " secDedRepairs=" + pitrRep.secDedRepairs()
                    + " faults=" + pitrRep.faults().size()
            );
        }
        if (this.auditService.isActive()) {
            checkedAny = true;
            this.auditService.drainAllRingsNow(0L, 0L);
            final LcauArchiveEngine.VerifyReport auditRep = this.auditService.verifyArchive();
            sender.sendMessage(
                "Actions verify: ok=" + auditRep.healthy()
                    + " segments=" + auditRep.segmentsChecked()
                    + " secDedRepairs=" + auditRep.secDedRepairs()
                    + " sidecarFaults=" + auditRep.sidecarFaults()
                    + " faults=" + auditRep.faults().size()
            );
        }
        if (!checkedAny) {
            sender.sendMessage("Neither snapshots nor action history are enabled in config/goldleaf.yml.");
        }
    }

    private void handleInspect(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_INSPECT, hist)) {
            return;
        }
        if (!this.auditService.isActive()) {
            sendMsg(sender, hist.commands.messages.actionsDisabled);
            return;
        }
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                sendMsg(sender, hist.commands.messages.invalidSyntax.replace("{detail}", "console must provide <x> <y> <z> [w:<world>]"));
                return;
            }
            final boolean nowOn = !isInspectWandEnabled(player.getUniqueId());
            if (nowOn) {
                this.inspectorWands.put(player.getUniqueId(), Boolean.TRUE);
            } else {
                this.inspectorWands.remove(player.getUniqueId());
            }
            sender.sendMessage("GoldLeaf history inspect wand " + (nowOn ? "enabled." : "disabled."));
            return;
        }
        final ParsedArgs parsed = parseKeyValues(args);
        if (parsed.positional().size() < 3) {
            throw new IllegalArgumentException("inspect requires <x> <y> <z> [w:<world>]");
        }
        final int x = Integer.parseInt(parsed.positional().get(0));
        final int y = Integer.parseInt(parsed.positional().get(1));
        final int z = Integer.parseInt(parsed.positional().get(2));
        final String world = resolveWorldName(sender, parsed.worldName());
        final List<AuditEvent> events = this.auditService.inspectBlockOffTick(
            world, x, y, z, Long.MIN_VALUE, Long.MAX_VALUE, false
        ).events();
        final List<String> lines = formatAuditLines(events);
        if (lines.isEmpty()) {
            sender.sendMessage("No action history at " + world + " (" + x + "," + y + "," + z + ").");
            return;
        }
        storeAndShowPage(sender, lines, 1);
    }

    private void handleNear(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_LOOKUP, hist)) {
            return;
        }
        if (!(sender instanceof Player)) {
            throw new IllegalArgumentException("near requires a player sender; console must use lookup box:<x1,y1,z1,x2,y2,z2>");
        }
        int radius = 5;
        final List<String> forwarded = new ArrayList<>(args.length + 1);
        boolean radiusProvided = false;
        for (final String token : args) {
            if (!radiusProvided && token.indexOf(':') < 0) {
                radius = Integer.parseInt(token);
                if (radius < 1) {
                    throw new IllegalArgumentException("near radius must be >= 1");
                }
                radiusProvided = true;
            } else {
                forwarded.add(token);
            }
        }
        forwarded.add(0, "r:" + radius);
        handleLookup(sender, forwarded.toArray(new String[0]), hist);
    }

    private void handleLookup(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_LOOKUP, hist)) {
            return;
        }
        if (!this.auditService.isActive()) {
            sendMsg(sender, hist.commands.messages.actionsDisabled);
            return;
        }
        final ParsedArgs parsed = parseKeyValues(args);
        if (parsed.radius() != null && !(sender instanceof Player)) {
            throw new IllegalArgumentException("Console must supply explicit box: or region: scope instead of r:<radius>");
        }
        final ActorFilterSet actorFilter = resolveActorFilters(parsed, false);
        if (actorFilter.hadIncludeNames() && actorFilter.includeIds().isEmpty()) {
            sender.sendMessage("No action history found for actor '" + parsed.actorName() + "'.");
            return;
        }
        final String explicitWorld = parsed.worldName() != null
            ? GoldLeafWorldHistoryService.normalizeWorldId(parsed.worldName())
            : null;
        final String resolvedWorld = resolveWorldName(sender, parsed.worldName());
        final long[] tickWindow = resolveTickWindow(resolvedWorld, parsed.timeSpec());
        final int actionMask = parseActionMask(parsed.actionFilter());
        final List<String> includeBlocks = parseCsvLower(parsed.blockFilter());
        final List<String> excludeBlocks = parseCsvLower(parsed.excludeBlockFilter());
        final Integer singleActorId = actorFilter.includeIds().size() == 1
            ? actorFilter.includeIds().iterator().next()
            : null;
        final int @Nullable [] regionBox = parsed.region() != null
            ? new int[]{
                parsed.region()[0] << 9, -64, parsed.region()[1] << 9,
                (parsed.region()[0] << 9) + 511, 319, (parsed.region()[1] << 9) + 511
            }
            : null;
        final List<AuditEvent> matched;
        if (parsed.radius() != null && sender instanceof Player player) {
            matched = this.auditService.lookupRadiusOffTick(
                resolvedWorld,
                player.getLocation().getBlockX(),
                player.getLocation().getBlockY(),
                player.getLocation().getBlockZ(),
                parsed.radius(),
                singleActorId,
                tickWindow[0],
                tickWindow[1]
            ).events();
        } else if (parsed.box() != null) {
            final int[] b = normalizeBox(parsed.box());
            matched = this.auditService.lookupRecentOffTick(
                resolvedWorld, b[0], b[3], b[1], b[4], b[2], b[5], singleActorId, tickWindow[0], tickWindow[1], 500
            ).events();
        } else if (regionBox != null) {
            matched = this.auditService.lookupRecentOffTick(
                resolvedWorld, regionBox[0], regionBox[3], regionBox[1], regionBox[4], regionBox[2], regionBox[5],
                singleActorId, tickWindow[0], tickWindow[1], 500
            ).events();
        } else if (!actorFilter.includeIds().isEmpty()) {
            final List<AuditEvent> merged = new ArrayList<>();
            for (final int aid : actorFilter.includeIds()) {
                merged.addAll(this.auditService.lookupActorOffTick(aid, tickWindow[0], tickWindow[1]).events());
            }
            matched = merged;
        } else {
            matched = this.auditService.lookupRecentOffTick(
                resolvedWorld, -30_000_000, 30_000_000, -64, 320, -30_000_000, 30_000_000,
                null, tickWindow[0], tickWindow[1], 500
            ).events();
        }
        final List<AuditEvent> filtered = new ArrayList<>();
        for (final AuditEvent e : matched) {
            if (e.tick() < tickWindow[0] || e.tick() > tickWindow[1]) {
                continue;
            }
            if (explicitWorld != null && !explicitWorld.equals(e.worldId())) {
                continue;
            }
            if (!actorFilter.includeIds().isEmpty() && !actorFilter.includeIds().contains(e.actorId())) {
                continue;
            }
            if (!actorFilter.excludeIds().isEmpty() && actorFilter.excludeIds().contains(e.actorId())) {
                continue;
            }
            if (actionMask != 0 && (LcauArchiveFormat.actionBit(e.action()) & actionMask) == 0) {
                continue;
            }
            if (parsed.causeId() != null && e.rootCauseId() != parsed.causeId()) {
                continue;
            }
            if (parsed.box() != null && !insideBox(e.x(), e.y(), e.z(), parsed.box())) {
                continue;
            }
            if (regionBox != null && !insideBox(e.x(), e.y(), e.z(), regionBox)) {
                continue;
            }
            if (!matchesBlockFilters(e, includeBlocks, excludeBlocks)) {
                continue;
            }
            filtered.add(e);
        }
        final List<String> lines = formatAuditLines(filtered);
        if (lines.isEmpty()) {
            sender.sendMessage("No action history matched lookup filters.");
            return;
        }
        storeAndShowPage(sender, lines, 1);
    }

    private void handlePage(final CommandSender sender, final String[] args, final GoldLeafConfig.History hist) {
        if (!sender.isOp() && !sender.hasPermission(PERM_INSPECT) && !sender.hasPermission(PERM_LOOKUP)) {
            sendMsg(sender, hist.commands.messages.noPermission.replace("{permission}", PERM_LOOKUP));
            return;
        }
        if (args.length < 1) {
            throw new IllegalArgumentException("page requires <number>");
        }
        final int page = Integer.parseInt(args[0]);
        final List<String> lines = this.senderPages.get(senderKey(sender));
        if (lines == null || lines.isEmpty()) {
            sender.sendMessage("No previous history result to paginate.");
            return;
        }
        showPage(sender, lines, page);
    }

    private void handleRewind(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_REWIND, hist)) {
            return;
        }
        if (!this.pitrService.isActive()) {
            sendMsg(sender, hist.commands.messages.snapshotsDisabled);
            return;
        }
        final ParsedArgs parsed = parseKeyValues(args);
        if (!hasSpatialScope(parsed)) {
            throw new IllegalArgumentException("rewind requires explicit scope (r:, box:, region:, or r:global)");
        }
        if (parsed.globalScope() && !checkPerm(sender, PERM_OVERRIDE, hist)) {
            return;
        }
        final ContainerPolicy containerPolicy = parsed.containerPolicy() != null
            ? ContainerPolicy.parse(parsed.containerPolicy())
            : ContainerPolicy.parse(hist.snapshots.defaultContainerPolicy);
        if (containerPolicy == ContainerPolicy.FORCE_WITH_AUDIT && !checkPerm(sender, PERM_OVERRIDE, hist)) {
            return;
        }
        if (parsed.playersSelector() != null && containerPolicy != ContainerPolicy.PAIRED_PLAYERDATA) {
            throw new IllegalArgumentException("players: is valid only with containers:paired-playerdata");
        }
        final long targetEpochId = resolveTargetEpoch(parsed);
        final String world = resolveWorldName(sender, parsed.worldName());
        final int[] box = resolveScopeBox(sender, parsed, world, targetEpochId);
        final GoldLeafPitrRestoreCoordinator coord = this.pitrCoordinator;
        if (coord == null) {
            sendMsg(sender, hist.commands.messages.busy);
            return;
        }
        final List<UUID> pairedPlayers = resolvePairedPlayers(parsed.playersSelector());

        final GoldLeafPitrRestoreCoordinator.RewindPlan plan = coord.planRewind(
            world, targetEpochId, box[0], box[1], box[2], box[3], box[4], box[5],
            containerPolicy, pairedPlayers, hist.snapshots.liveRewindMaxBlocks
        );
        final boolean mustPreview = parsed.previewFlag()
            || parsed.globalScope()
            || containerPolicy == ContainerPolicy.FORCE_WITH_AUDIT
            || plan.blockEdits().size() > hist.commands.requirePreviewAboveBlocks;

        final UUID actorUuid = sender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L);
        final boolean hasOverride = sender.isOp() || sender.hasPermission(PERM_OVERRIDE);
        final ClaimVerifier claimVerifier = this.claimVerifierSupplier.apply(hasOverride);
        final ConfirmedActionRunner runner = execSender -> {
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport rep = coord.executeRewind(
                plan, actorUuid, execSender.getName(), claimVerifier,
                hist.commands.offlineRegionPolicy, hasOverride
            ).join();
            if (rep.statusCode() == LshdHistoryRpcCodec.STATUS_OK && rep.undoId() != null) {
                this.lastUndoBySender.put(senderKey(execSender), rep.undoId());
            }
            reportRewindOutcome(execSender, rep, hist, containerPolicy);
        };

        if (mustPreview) {
            final String summary = "Rewind preview: snapshot#" + plan.targetEpochId()
                + " blocks=" + plan.blockEdits().size()
                + " chunks=" + plan.touchedChunks()
                + " containers=" + plan.containerDiffs().size()
                + " policy=" + containerPolicy.configName();
            final String token = mintPreviewToken(sender, hist.commands.previewTtlSeconds, summary, runner);
            sender.sendMessage(summary + " | Confirm with: /goldleaf history confirm " + token);
            return;
        }
        runner.run(sender);
    }

    private void handleRollback(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_ROLLBACK, hist)) {
            return;
        }
        if (!this.auditService.isActive()) {
            sendMsg(sender, hist.commands.messages.actionsDisabled);
            return;
        }
        final ParsedArgs parsed = parseKeyValues(args);
        if (parsed.causeId() == null && !hasSpatialScope(parsed)) {
            throw new IllegalArgumentException("rollback requires spatial scope (r:, box:, region:, or r:global) or cause:<id>");
        }
        if (parsed.globalScope() && !checkPerm(sender, PERM_OVERRIDE, hist)) {
            return;
        }
        final ConflictPolicy conflictPolicy = parsed.conflictPolicy() != null
            ? GoldLeafAuditService.parseConflictPolicy(parsed.conflictPolicy())
            : GoldLeafAuditService.parseConflictPolicy(hist.actions.conflictPolicy);
        final ContainerPolicy containerPolicy = parsed.containerPolicy() != null
            ? ContainerPolicy.parse(parsed.containerPolicy())
            : ContainerPolicy.parse(hist.actions.defaultContainerPolicy);
        if ((conflictPolicy == ConflictPolicy.OVERWRITE_ALL || containerPolicy == ContainerPolicy.FORCE_WITH_AUDIT)
            && !checkPerm(sender, PERM_OVERRIDE, hist)) {
            return;
        }
        final GoldLeafAuditRollbackCoordinator coord = this.auditCoordinator;
        if (coord == null) {
            sendMsg(sender, hist.commands.messages.busy);
            return;
        }
        final String world = resolveWorldName(sender, parsed.worldName());
        this.auditService.drainAllRingsNow(0L, 0L);
        final GoldLeafAuditRollbackCoordinator.PreparedRollback prepared;
        if (parsed.causeId() != null) {
            prepared = coord.planCausalUndo(
                world, parsed.causeId(), conflictPolicy, containerPolicy, hist.actions.rollbackMaxBlocks
            );
        } else {
            final ActorFilterSet actorFilter = resolveActorFilters(parsed, true);
            final int actionMask = parseActionMask(parsed.actionFilter());
            final List<String> includeBlocks = parseCsvLower(parsed.blockFilter());
            final List<String> excludeBlocks = parseCsvLower(parsed.excludeBlockFilter());
            final boolean hasFilterCriterion = actorFilter.hadIncludeNames()
                || !actorFilter.excludeIds().isEmpty()
                || parsed.timeSpec() != null
                || actionMask != 0
                || !includeBlocks.isEmpty()
                || !excludeBlocks.isEmpty();
            if (!hasFilterCriterion) {
                throw new IllegalArgumentException(
                    "rollback requires at least one filter (u:, t:, a:, b:, e:, or cause:<rootCauseId>)"
                );
            }
            if (actorFilter.hadIncludeNames() && actorFilter.unknownIncludeName() != null) {
                sender.sendMessage("Unknown actor '" + actorFilter.unknownIncludeName() + "' for rollback.");
                return;
            }
            final int[] box = resolveScopeBox(sender, parsed, world, null);
            final long[] tickWindow = resolveTickWindow(world, parsed.timeSpec());
            final Predicate<AuditEvent> blockPredicate = (!includeBlocks.isEmpty() || !excludeBlocks.isEmpty())
                ? e -> matchesBlockFilters(e, includeBlocks, excludeBlocks)
                : null;
            prepared = coord.planFilteredRollback(
                world,
                actorFilter.includeIds(),
                actorFilter.excludeIds(),
                actionMask,
                blockPredicate,
                box[0], box[1], box[2], box[3], box[4], box[5],
                tickWindow[0], tickWindow[1], conflictPolicy, containerPolicy, hist.actions.rollbackMaxBlocks
            );
        }

        final boolean mustPreview = parsed.previewFlag()
            || parsed.globalScope()
            || conflictPolicy == ConflictPolicy.OVERWRITE_ALL
            || containerPolicy == ContainerPolicy.FORCE_WITH_AUDIT
            || prepared.edits().size() > hist.commands.requirePreviewAboveBlocks;
        final UUID actorUuid = sender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L);
        final boolean hasOverride = sender.isOp() || sender.hasPermission(PERM_OVERRIDE);
        final ClaimVerifier claimVerifier = this.claimVerifierSupplier.apply(hasOverride);

        final ConfirmedActionRunner runner = execSender -> {
            final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport rep = coord.executeRollback(
                prepared, actorUuid, execSender.getName(), claimVerifier,
                hist.commands.offlineRegionPolicy, hasOverride
            ).join();
            if (rep.statusCode() == LshdHistoryRpcCodec.STATUS_OK && rep.undoId() != null) {
                this.lastUndoBySender.put(senderKey(execSender), rep.undoId());
            }
            execSender.sendMessage(
                "Rollback status=0x" + Integer.toHexString(rep.statusCode())
                    + " applied=" + (rep.appliedLocalBlocks() + rep.appliedRemoteBlocks())
                    + " appliedContainers=" + rep.appliedContainerDeltas()
                    + (rep.quarantinedContainers() > 0 ? " quarantinedContainers=" + rep.quarantinedContainers() : "")
                    + " skippedConflicts=" + rep.skippedConflictBlocks()
                    + " skippedClaims=" + rep.skippedClaimBlocks()
                    + " undoId=" + rep.undoId()
                    + " | " + rep.diagnosticMessage()
            );
        };

        if (mustPreview) {
            final String summary = "Rollback preview: blocks=" + prepared.edits().size()
                + " conflicts=" + prepared.skippedNewerConflicts()
                + " containers=" + prepared.matchedContainerEvents()
                + " containerDeltas=" + prepared.containerDeltas().size()
                + " policy=" + conflictPolicy.configName();
            final String token = mintPreviewToken(sender, hist.commands.previewTtlSeconds, summary, runner);
            sender.sendMessage(summary + " | Confirm with: /goldleaf history confirm " + token);
            return;
        }
        runner.run(sender);
    }

    private void handleUndo(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!sender.isOp() && !sender.hasPermission(PERM_REWIND) && !sender.hasPermission(PERM_ROLLBACK)) {
            sendMsg(sender, hist.commands.messages.noPermission.replace("{permission}", PERM_REWIND));
            return;
        }
        final UUID undoId;
        if (args.length < 1) {
            undoId = this.lastUndoBySender.get(senderKey(sender));
            if (undoId == null) {
                throw new IllegalArgumentException("undo requires <undoId> (no recent rollback/rewind found for sender)");
            }
        } else {
            undoId = UUID.fromString(args[0]);
        }
        final UUID actorUuid = sender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L);
        final boolean hasOverride = sender.isOp() || sender.hasPermission(PERM_OVERRIDE);
        final ClaimVerifier claimVerifier = this.claimVerifierSupplier.apply(hasOverride);
        final GoldLeafPitrRestoreCoordinator pitrCoord = this.pitrCoordinator;
        if (pitrCoord != null && pitrCoord.hasUndoScope(undoId)) {
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport rep = pitrCoord.executeUndo(
                undoId,
                actorUuid,
                sender.getName(),
                claimVerifier,
                hist.commands.offlineRegionPolicy,
                hist.snapshots.liveRewindMaxBlocks
            ).join();
            reportRewindOutcome(sender, rep, hist, ContainerPolicy.QUARANTINE_DIFF);
            return;
        }
        final GoldLeafAuditRollbackCoordinator auditCoord = this.auditCoordinator;
        if (auditCoord != null && auditCoord.hasUndoBatch(undoId)) {
            final GoldLeafAuditRollbackCoordinator.RollbackExecutionReport rep = auditCoord.executeUndo(
                undoId, actorUuid, sender.getName(), claimVerifier
            ).join();
            sender.sendMessage(
                "Undo status=0x" + Integer.toHexString(rep.statusCode())
                    + " applied=" + (rep.appliedLocalBlocks() + rep.appliedRemoteBlocks())
                    + " appliedContainers=" + rep.appliedContainerDeltas()
                    + " skippedClaims=" + rep.skippedClaimBlocks()
                    + " undoId=" + undoId
                    + " | " + rep.diagnosticMessage()
            );
            return;
        }
        final Long epochId = this.pitrService.resolveUndoEpochId(undoId);
        if (epochId == null) {
            sender.sendMessage("Unknown undoId: " + undoId);
            return;
        }
        sender.sendMessage("Resolved undo checkpoint epoch#" + epochId + " for undoId=" + undoId + ".");
    }

    private void handleConfirm(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!sender.isOp() && !sender.hasPermission(PERM_REWIND)
            && !sender.hasPermission(PERM_ROLLBACK) && !sender.hasPermission(PERM_ADMIN)) {
            sendMsg(sender, hist.commands.messages.noPermission.replace("{permission}", PERM_REWIND));
            return;
        }
        if (args.length != 1) {
            throw new IllegalArgumentException("confirm accepts only <token> with zero policy overrides");
        }
        final String token = args[0];
        final PendingAction pending = this.pendingTokens.get(token);
        final long now = this.clockMillis.getAsLong();
        if (pending == null || now > pending.expiresAtMs() || !pending.senderKey().equals(senderKey(sender))) {
            if (pending != null && now > pending.expiresAtMs()) {
                this.pendingTokens.remove(token, pending);
            }
            sendMsg(sender, hist.commands.messages.tokenMissingOrExpired.replace("{token}", token));
            return;
        }
        if (this.pendingTokens.remove(token, pending)) {
            pending.runner().run(sender);
        }
    }

    private void handleCancel(final CommandSender sender, final String[] args) {
        final String sKey = senderKey(sender);
        if (args.length >= 1) {
            final PendingAction p = this.pendingTokens.get(args[0]);
            if (p != null && p.senderKey().equals(sKey) && this.pendingTokens.remove(args[0], p)) {
                sender.sendMessage("Cancelled preview token " + args[0] + ".");
                return;
            }
            sender.sendMessage("No matching pending preview token '" + args[0] + "'.");
            return;
        }
        int removed = 0;
        for (final Map.Entry<String, PendingAction> e : List.copyOf(this.pendingTokens.entrySet())) {
            if (e.getValue().senderKey().equals(sKey) && this.pendingTokens.remove(e.getKey(), e.getValue())) {
                removed++;
            }
        }
        sender.sendMessage("Cancelled " + removed + " pending preview token(s).");
    }

    private void handlePurge(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) {
        if (!checkPerm(sender, PERM_ADMIN, hist)) {
            return;
        }
        if (args.length < 1) {
            throw new IllegalArgumentException("purge requires <age> (e.g. 30d)");
        }
        final long durationMs = parseDurationMillis(args[0]);
        final long durationTicks = Math.max(1L, durationMs / 50L);
        final String world = resolveWorldName(sender, null);
        final long currentTick = resolveCurrentGameTick(world);
        final long cutoffTick = Math.max(0L, currentTick - durationTicks);
        final long nowMs = this.clockMillis.getAsLong();
        final ConfirmedActionRunner runner = execSender -> {
            final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;
            if (daemon != null && !this.auditService.isActive() && !this.pitrService.isActive()) {
                final UUID actorUuid = execSender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L);
                final StorageDaemonHistoryIpcClient.StorageMaintOutcome rep = daemon.executeStorageMaint(
                    UUID.randomUUID(),
                    actorUuid,
                    execSender.getName(),
                    1, // MAINT_PURGE_EXECUTE
                    0x03,
                    cutoffTick,
                    0,
                    Math.max(1L, Math.abs((args[0] + ":" + cutoffTick).hashCode()))
                );
                execSender.sendMessage(
                    "Storage-daemon purge completed: status=0x" + Integer.toHexString(rep.statusCode())
                        + " purgedSegments=" + rep.purgedSegments()
                        + " cutoffTick=" + cutoffTick
                        + " | " + rep.diagnosticMessage()
                );
                return;
            }
            int purgedActions = 0;
            if (this.auditService.isActive()) {
                this.auditService.drainAllRingsNow(0L, 0L);
                purgedActions = this.auditService.purgeOlderThanOffTick(cutoffTick);
            }
            int compactedEpochs = 0;
            if (this.pitrService.isActive()) {
                final LcpCompactor.CompactionReport comp = this.pitrService.compactNow(nowMs, Set.of());
                compactedEpochs = comp.epochsPruned();
            }
            execSender.sendMessage(
                "Purge completed: actionSegmentsPurged=" + purgedActions
                    + " snapshotEpochsPruned=" + compactedEpochs
                    + " cutoffTick=" + cutoffTick
            );
        };
        final String summary = "Purge preview: age=" + args[0] + " cutoffTick=" + cutoffTick;
        final String token = mintPreviewToken(sender, hist.commands.previewTtlSeconds, summary, runner);
        sender.sendMessage(summary + " | Confirm with: /goldleaf history confirm " + token);
    }

    private void handleIndex(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (!checkPerm(sender, PERM_ADMIN, hist)) {
            return;
        }
        if (!this.auditService.isActive()) {
            final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;
            if (daemon != null && args.length >= 1) {
                final String modeArg = args[0].toLowerCase(Locale.ROOT);
                final SidecarMode mode = "rebuild".equals(modeArg)
                    ? GoldLeafAuditService.parseSidecarMode(hist.actions.sidecarMode)
                    : GoldLeafAuditService.parseSidecarMode(modeArg);
                final UUID actorUuid = sender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L);
                final StorageDaemonHistoryIpcClient.StorageMaintOutcome rep = daemon.executeStorageMaint(
                    UUID.randomUUID(),
                    actorUuid,
                    sender.getName(),
                    2, // MAINT_INDEX_REBUILD
                    0x02,
                    0L,
                    mode.ordinal(),
                    1L
                );
                sender.sendMessage(
                    "Storage-daemon index rebuild: status=0x" + Integer.toHexString(rep.statusCode())
                        + " rebuilt=" + rep.rebuiltSidecars()
                        + " | " + rep.diagnosticMessage()
                );
                return;
            }
            sendMsg(sender, hist.commands.messages.actionsDisabled);
            return;
        }
        if (args.length < 1) {
            throw new IllegalArgumentException("index requires <none|bloom-hot|bloom-full|exact-full|rebuild>");
        }
        final String modeArg = args[0].toLowerCase(Locale.ROOT);
        final SidecarMode mode = "rebuild".equals(modeArg)
            ? GoldLeafAuditService.parseSidecarMode(hist.actions.sidecarMode)
            : GoldLeafAuditService.parseSidecarMode(modeArg);
        final int rebuilt = this.auditService.rebuildSidecarsOffTick(mode);
        sender.sendMessage("Rebuilt " + rebuilt + " .lcax sidecar(s) in mode=" + mode.configName() + ".");
    }

    /**
     * Data-only {@code /goldleaf history clips <list|info|record|pin|unpin|export|purge>} handler
     * ({@code goldleaf-ADR-057} {@code LCTK-06}, {@code LCTK-07}, {@code S-005}, {@code S-007}).
     *
     * <p>Rejects in-game replay verbs ({@code play}/{@code stop}) because replay execution belongs
     * strictly to external plugins ({@code LCTK-07}).</p>
     */
    private void handleClips(
        final CommandSender sender,
        final String[] args,
        final GoldLeafConfig.History hist
    ) throws IOException {
        if (args.length == 0) {
            throw new IllegalArgumentException(
                "clips requires <list|info|record|pin|unpin|export|purge> (replay playback is plugin-owned)");
        }
        final String sub = args[0].toLowerCase(Locale.ROOT);
        final GoldLeafClipArchiveService localArchive =
            this.clipArchiveService != null ? this.clipArchiveService : GoldLeafClipArchiveService.global();
        final StorageDaemonHistoryIpcClient daemon = this.storageDaemonClient;

        switch (sub) {
            case "list" -> {
                if (!checkPerm(sender, PERM_CLIPS_LIST, hist)) {
                    return;
                }
                if (localArchive != null && localArchive.isEnabled()) {
                    final List<GoldLeafClipArchiveService.ClipSummary> clips = localArchive.listClips();
                    if (clips.isEmpty()) {
                        sender.sendMessage("No archived kinematic clips found.");
                        return;
                    }
                    sender.sendMessage("Archived clips (" + clips.size() + "):");
                    for (final GoldLeafClipArchiveService.ClipSummary c : clips) {
                        sender.sendMessage(
                            "  " + c.clipId()
                                + " pinned=" + c.pinned()
                                + " size=" + c.sizeBytes() + "B"
                                + " gops=" + c.gopCount()
                                + " actors=" + c.actorCount()
                                + " mode=" + c.fidelityMode() + "/" + c.worldMode()
                        );
                    }
                    return;
                }
                if (daemon != null) {
                    final List<LshdHistoryRpcCodec.ClipListEntry> remote = daemon.listClips();
                    sender.sendMessage("Storage-daemon archived clips (" + remote.size() + "):");
                    for (final LshdHistoryRpcCodec.ClipListEntry c : remote) {
                        sender.sendMessage(
                            "  " + c.clipId()
                                + " pinned=" + c.pinned()
                                + " size=" + c.sizeBytes() + "B"
                                + " gops=" + c.gopCount()
                                + " actors=" + c.actorCount()
                        );
                    }
                    return;
                }
                sender.sendMessage("Clip archival is disabled (enable history.clips.enabled in config/goldleaf.yml).");
            }
            case "info" -> {
                if (!checkPerm(sender, PERM_CLIPS_LIST, hist)) {
                    return;
                }
                if (args.length < 2) {
                    throw new IllegalArgumentException("clips info requires <clipId>");
                }
                final UUID clipId = UUID.fromString(args[1]);
                if (localArchive == null || !localArchive.isEnabled()) {
                    sender.sendMessage("Clip archive unavailable.");
                    return;
                }
                final GoldLeafClipArchiveService.ClipSummary s = localArchive.summaryFor(clipId);
                if (s == null) {
                    sender.sendMessage("Clip not found: " + clipId);
                    return;
                }
                sender.sendMessage(
                    "Clip " + s.clipId()
                        + " pinned=" + s.pinned()
                        + " bytes=" + s.sizeBytes()
                        + " start=" + Instant.ofEpochMilli(s.startWallMs())
                        + " end=" + Instant.ofEpochMilli(s.endWallMs())
                        + " fidelity=" + s.fidelityMode()
                        + " worldMode=" + s.worldMode()
                        + " gops=" + s.gopCount()
                        + " actors=" + s.actorCount()
                );
            }
            case "record" -> {
                if (!checkPerm(sender, PERM_CLIPS_RECORD, hist)) {
                    return;
                }
                final KinematicTelemetryService telemetry = KinematicTelemetryService.get();
                if (telemetry == null || !telemetry.isKinematicTelemetryEnabled()) {
                    sender.sendMessage("Kinematic telemetry is disabled (enable telemetry.kinematics.enabled).");
                    return;
                }
                final UUID anchorUuid = args.length >= 2
                    ? UUID.fromString(args[1])
                    : (sender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L));
                final int preSec = args.length >= 3 ? Integer.parseInt(args[2]) : 15;
                final int postSec = args.length >= 4 ? Integer.parseInt(args[3]) : 15;
                final KinematicTelemetryService.ClipTriggerResult res =
                    telemetry
                        .requestClip(
                            new KinematicTelemetryService.ClipTriggerRequest(
                                "admin-record",
                                "goldleaf-admin:" + sender.getName(),
                                anchorUuid,
                                List.of(),
                                32,
                                preSec,
                                postSec,
                                hist.clips != null ? hist.clips.defaultFidelity : "lossless-forensic",
                                "admin-command"
                            )
                        )
                        .join();
                sender.sendMessage(
                    "Clip trigger " + res.status()
                        + (res.clipId() != null ? " clipId=" + res.clipId() : "")
                        + " | " + res.message()
                );
            }
            case "pin", "unpin", "purge" -> {
                if (!checkPerm(sender, PERM_CLIPS_MANAGE, hist)) {
                    return;
                }
                if (args.length < 2) {
                    throw new IllegalArgumentException("clips " + sub + " requires <clipId>");
                }
                final UUID clipId = UUID.fromString(args[1]);
                if (localArchive != null && localArchive.isEnabled()) {
                    switch (sub) {
                        case "pin" -> {
                            localArchive.pinClip(clipId, null, null, false);
                            sender.sendMessage("Pinned clip " + clipId);
                        }
                        case "unpin" -> {
                            final boolean changed = localArchive.unpinClip(clipId);
                            sender.sendMessage(changed ? "Unpinned clip " + clipId : "Clip was not pinned: " + clipId);
                        }
                        case "purge" -> {
                            final boolean deleted = localArchive.purgeClip(clipId);
                            sender.sendMessage(deleted ? "Purged clip " + clipId : "Clip not found: " + clipId);
                        }
                        default -> { }
                    }
                    return;
                }
                if (daemon != null) {
                    final int maintOp = switch (sub) {
                        case "pin" -> LshdHistoryRpcCodec.CLIP_MAINT_PIN;
                        case "unpin" -> LshdHistoryRpcCodec.CLIP_MAINT_UNPIN;
                        default -> LshdHistoryRpcCodec.CLIP_MAINT_PURGE;
                    };
                    final StorageDaemonHistoryIpcClient.ClipMaintOutcome out =
                        daemon.executeClipMaint(UUID.randomUUID(), maintOp, clipId);
                    sender.sendMessage("Storage-daemon clips " + sub + ": " + out.detail());
                    return;
                }
                sender.sendMessage("Clip archive unavailable.");
            }
            case "export" -> {
                if (!checkPerm(sender, PERM_CLIPS_MANAGE, hist)) {
                    return;
                }
                if (args.length < 2) {
                    throw new IllegalArgumentException("clips export requires <clipId> [jsonl|csv] [--anonymize]");
                }
                if (localArchive == null || !localArchive.isEnabled()) {
                    sender.sendMessage("Clip archive unavailable.");
                    return;
                }
                final UUID clipId = UUID.fromString(args[1]);
                final Path clipPath = localArchive.clipPathFor(clipId);
                final String fmt = args.length >= 3 && !args[2].startsWith("--") ? args[2] : "jsonl";
                final boolean anonymize = Arrays.asList(args).contains("--anonymize");
                final Path outPath = localArchive.archiveRoot().resolve(clipId + ".export." + fmt);
                final List<String> cliArgs = new ArrayList<>();
                cliArgs.add("export");
                cliArgs.add(clipPath.toString());
                cliArgs.add("--format");
                cliArgs.add(fmt);
                cliArgs.add("--output");
                cliArgs.add(outPath.toString());
                if (anonymize) {
                    cliArgs.add("--anonymize");
                }
                final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                final int exit = LctkHistoryCli.run(
                    cliArgs.toArray(new String[0]),
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8)
                );
                if (exit != 0) {
                    sender.sendMessage("Clip export failed: " + errBuf.toString(StandardCharsets.UTF_8).trim());
                } else {
                    sender.sendMessage("Exported clip " + clipId + " to " + outPath.getFileName());
                }
            }
            default -> throw new IllegalArgumentException(
                "Unsupported clips action '" + sub + "' (allowed: list|info|record|pin|unpin|export|purge; replay playback is plugin-owned)"
            );
        }
    }

    private void reportRewindOutcome(
        final CommandSender sender,
        final GoldLeafPitrRestoreCoordinator.RewindExecutionReport rep,
        final GoldLeafConfig.History hist,
        final ContainerPolicy policy
    ) {
        if (rep.statusCode() == LshdHistoryRpcCodec.STATUS_REGION_OFFLINE) {
            sendMsg(sender, hist.commands.messages.regionOffline.replace("{policy}", hist.commands.offlineRegionPolicy));
            return;
        }
        if (rep.statusCode() == LshdHistoryRpcCodec.STATUS_LEASE_FENCED) {
            sendMsg(sender, hist.commands.messages.leaseFenced);
            return;
        }
        sender.sendMessage(
            "Rewind status=0x" + Integer.toHexString(rep.statusCode())
                + " applied=" + (rep.appliedLocalBlocks() + rep.appliedRemoteBlocks())
                + " skippedClaims=" + rep.skippedClaimBlocks()
                + " undoId=" + rep.undoId()
                + " | " + rep.diagnosticMessage()
        );
        if (rep.quarantinedContainers() > 0) {
            sendMsg(
                sender,
                hist.commands.messages.containerQuarantine
                    .replace("{count}", Integer.toString(rep.quarantinedContainers()))
                    .replace("{policy}", policy.configName())
            );
        }
    }

    private String mintPreviewToken(
        final CommandSender sender,
        final int ttlSeconds,
        final String summary,
        final ConfirmedActionRunner runner
    ) {
        final String token = String.format(Locale.ROOT, "%06x", this.tokenRng.nextInt(0x100_0000));
        final long expiresAt = this.clockMillis.getAsLong() + ttlSeconds * 1_000L;
        this.pendingTokens.put(token, new PendingAction(token, senderKey(sender), expiresAt, summary, runner));
        return token;
    }

    private long resolveTargetEpoch(final ParsedArgs parsed) throws IOException {
        if (parsed.snapshotId() != null) {
            return parsed.snapshotId();
        }
        if (parsed.timeSpec() == null) {
            throw new IllegalArgumentException("rewind requires t:<time> or snapshot:<id>");
        }
        final long targetMs = parseTargetWallTime(parsed.timeSpec(), this.clockMillis.getAsLong());
        final EpochSnapshot snap = this.pitrService.resolveSnapshotAtOrBefore(targetMs);
        if (snap == null) {
            throw new IllegalArgumentException("No snapshot exists at or before " + parsed.timeSpec());
        }
        return snap.epochId();
    }

    private void storeAndShowPage(final CommandSender sender, final List<String> lines, final int page) {
        this.senderPages.put(senderKey(sender), List.copyOf(lines));
        showPage(sender, lines, page);
    }

    private static void showPage(final CommandSender sender, final List<String> lines, final int page) {
        final int totalPages = Math.max(1, (lines.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        final int clamped = Math.max(1, Math.min(page, totalPages));
        final int start = (clamped - 1) * PAGE_SIZE;
        final int end = Math.min(lines.size(), start + PAGE_SIZE);
        sender.sendMessage("--- GoldLeaf History (page " + clamped + "/" + totalPages + ", total=" + lines.size() + ") ---");
        for (int i = start; i < end; i++) {
            sender.sendMessage(lines.get(i));
        }
    }

    private List<String> formatAuditLines(final List<AuditEvent> events) {
        final List<String> lines = new ArrayList<>(events.size());
        for (final AuditEvent e : events) {
            final int act = e.action();
            final String actionName = WorldHistoryService.ActionType.fromCode(act)
                .name()
                .toLowerCase(Locale.ROOT);
            final String detail;
            if (act == LcauArchiveFormat.ACTION_CONTAINER_ADD || act == LcauArchiveFormat.ACTION_CONTAINER_REMOVE) {
                final String itemLabel = GoldLeafWorldHistoryService.LIVE_STATE_CODEC.decodeItem(e.oldState());
                detail = " item=" + itemLabel + " amount=" + e.amount();
            } else if (act == LcauArchiveFormat.ACTION_CHAT || act == LcauArchiveFormat.ACTION_COMMAND) {
                final String text = (e.metaBytes() != null && e.metaBytes().length > 0)
                    ? new String(e.metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    : "";
                detail = " text=\"" + text + "\"";
            } else if (act == LcauArchiveFormat.ACTION_SIGN_EDIT) {
                final String signLabel = GoldLeafWorldHistoryService.decodeBlockStateSpec(e.oldState());
                final String text = (e.metaBytes() != null && e.metaBytes().length > 0)
                    ? " text=\"" + new String(e.metaBytes(), java.nio.charset.StandardCharsets.UTF_8) + "\""
                    : "";
                detail = " state=" + signLabel + text;
            } else if (act == LcauArchiveFormat.ACTION_ENTITY_KILL
                || act == LcauArchiveFormat.ACTION_HANGING_PLACE
                || act == LcauArchiveFormat.ACTION_HANGING_BREAK) {
                final String entityType = (e.metaBytes() != null && e.metaBytes().length > 0)
                    ? new String(e.metaBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    : Integer.toString(act == LcauArchiveFormat.ACTION_HANGING_PLACE ? e.newState() : e.oldState());
                detail = " entity=" + entityType;
            } else {
                final String oldLabel = GoldLeafWorldHistoryService.decodeBlockStateSpec(e.oldState());
                final String newLabel = GoldLeafWorldHistoryService.decodeBlockStateSpec(e.newState());
                detail = " state=" + oldLabel + "->" + newLabel
                    + (e.amount() > 0 ? " amount=" + e.amount() : "");
            }
            lines.add(
                "tick=" + e.tick()
                    + " actor=" + this.auditService.resolveActorName(e.actorId())
                    + " act=" + actionName
                    + " pos=(" + e.x() + "," + e.y() + "," + e.z() + ")"
                    + detail
                    + (e.rootCauseId() > 0L ? " cause:" + e.rootCauseId() : "")
            );
        }
        return lines;
    }

    /** Parses unified {@code key:value} tokens per {@code goldleaf-ADR-054} §5.2 & {@code ADR-055} §4.1. */
    public static ParsedArgs parseKeyValues(final String[] tokens) {
        String timeSpec = null;
        Long snapshotId = null;
        Integer radius = null;
        boolean globalScope = false;
        int[] box = null;
        int[] region = null;
        String world = null;
        String actor = null;
        String excludeActor = null;
        String action = null;
        String block = null;
        String excludeBlock = null;
        Long causeId = null;
        String containerPolicy = null;
        String conflictPolicy = null;
        String players = null;
        String tier = null;
        boolean preview = false;
        final List<String> positional = new ArrayList<>();

        for (final String raw : tokens) {
            if ("preview".equalsIgnoreCase(raw) || "#preview".equalsIgnoreCase(raw)) {
                preview = true;
                continue;
            }
            final int sep = raw.indexOf(':');
            if (sep <= 0) {
                positional.add(raw);
                continue;
            }
            final String k = raw.substring(0, sep).toLowerCase(Locale.ROOT);
            final String v = raw.substring(sep + 1);
            switch (k) {
                case "t" -> timeSpec = v;
                case "snapshot" -> snapshotId = Long.parseLong(v);
                case "r" -> {
                    if ("global".equalsIgnoreCase(v) || "#global".equalsIgnoreCase(v)) {
                        globalScope = true;
                    } else {
                        radius = Integer.parseInt(v);
                        if (radius < 1) {
                            throw new IllegalArgumentException("r:<radius> must be >= 1");
                        }
                    }
                }
                case "box" -> box = parseCsvInts(v, 6);
                case "region" -> region = parseCsvInts(v, 2);
                case "w" -> world = v;
                case "u" -> actor = v;
                case "eu" -> excludeActor = v;
                case "a" -> action = v;
                case "b", "i" -> block = v;
                case "e" -> excludeBlock = v;
                case "cause" -> causeId = Long.parseLong(v);
                case "containers" -> containerPolicy = v;
                case "conflicts" -> conflictPolicy = v;
                case "players" -> players = v;
                case "tier" -> tier = v;
                default -> throw new IllegalArgumentException("Unknown parameter '" + raw + "'");
            }
        }
        return new ParsedArgs(
            timeSpec, snapshotId, radius, globalScope, box, region, world, actor, excludeActor,
            action, block, excludeBlock, causeId, containerPolicy, conflictPolicy, players, tier,
            preview, List.copyOf(positional)
        );
    }

    private static boolean hasSpatialScope(final ParsedArgs p) {
        return p.globalScope() || p.radius() != null || p.box() != null || p.region() != null;
    }

    private int[] resolveScopeBox(
        final CommandSender sender,
        final ParsedArgs p,
        final String worldId,
        final @Nullable Long targetEpochId
    ) throws IOException {
        if (p.box() != null) {
            final int[] b = p.box();
            return new int[]{
                Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
                Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
            };
        }
        if (p.region() != null) {
            final int rx = p.region()[0];
            final int rz = p.region()[1];
            return new int[]{rx << 9, -64, rz << 9, (rx << 9) + 511, 319, (rz << 9) + 511};
        }
        if (p.radius() != null && sender instanceof Player player) {
            final int cx = player.getLocation().getBlockX();
            final int cy = player.getLocation().getBlockY();
            final int cz = player.getLocation().getBlockZ();
            final int r = p.radius();
            return new int[]{cx - r, Math.max(-64, cy - r), cz - r, cx + r, Math.min(319, cy + r), cz + r};
        }
        if (p.globalScope()) {
            if (targetEpochId != null && this.pitrService.isActive()) {
                final int[] bounds = this.pitrService.resolveEpochBlockBounds(worldId, targetEpochId);
                if (bounds != null) {
                    return bounds;
                }
            }
            if (this.auditService.isActive()) {
                final int[] bounds = this.auditService.resolveArchiveBlockBounds(worldId);
                if (bounds != null) {
                    return bounds;
                }
            }
            return new int[]{-512, -64, -512, 511, 319, 511};
        }
        throw new IllegalArgumentException("Console must supply explicit box: or region: scope");
    }

    private long resolveCurrentGameTick(final String worldId) {
        final ServerLevel level = GoldLeafWorldHistoryService.findServerLevel(worldId);
        if (level != null) {
            return level.getGameTime();
        }
        final long recorded = this.auditService.latestRecordedTick();
        return recorded > 0L ? recorded : (this.clockMillis.getAsLong() / 50L);
    }

    private long[] resolveTickWindow(final String worldId, final @Nullable String timeSpec) {
        if (timeSpec == null || timeSpec.isBlank()) {
            return new long[]{Long.MIN_VALUE, Long.MAX_VALUE};
        }
        if (timeSpec.contains("..")) {
            final String[] parts = timeSpec.split("\\.\\.");
            if (parts.length != 2) {
                throw new IllegalArgumentException("Expected t:<minTick>..<maxTick>, got '" + timeSpec + "'");
            }
            return new long[]{Long.parseLong(parts[0].trim()), Long.parseLong(parts[1].trim())};
        }
        final long durationMs = parseDurationMillis(timeSpec);
        final long durationTicks = Math.max(1L, durationMs / 50L);
        final long nowTick = resolveCurrentGameTick(worldId);
        return new long[]{Math.max(0L, nowTick - durationTicks), Long.MAX_VALUE};
    }

    private record ActorFilterSet(
        Set<Integer> includeIds,
        Set<Integer> excludeIds,
        boolean hadIncludeNames,
        @Nullable String unknownIncludeName
    ) {
    }

    private ActorFilterSet resolveActorFilters(final ParsedArgs parsed, final boolean strictUnknown) {
        final Set<Integer> includeIds = new LinkedHashSet<>();
        final Set<Integer> excludeIds = new LinkedHashSet<>();
        boolean hadIncludeNames = false;
        String unknownInclude = null;
        if (parsed.actorName() != null && !parsed.actorName().isBlank()) {
            for (final String raw : parsed.actorName().split(",")) {
                final String token = raw.trim();
                if (token.isEmpty()) {
                    continue;
                }
                if (token.startsWith("!") && token.length() > 1) {
                    final Integer exId = this.auditService.findActorIdByName(token.substring(1));
                    if (exId != null) {
                        excludeIds.add(exId);
                    }
                } else {
                    hadIncludeNames = true;
                    final Integer id = this.auditService.findActorIdByName(token);
                    if (id != null) {
                        includeIds.add(id);
                    } else if (strictUnknown && unknownInclude == null) {
                        unknownInclude = token;
                    }
                }
            }
        }
        if (parsed.excludeActorName() != null && !parsed.excludeActorName().isBlank()) {
            for (final String raw : parsed.excludeActorName().split(",")) {
                final String token = raw.trim();
                if (token.isEmpty()) {
                    continue;
                }
                final Integer exId = this.auditService.findActorIdByName(token);
                if (exId != null) {
                    excludeIds.add(exId);
                }
            }
        }
        return new ActorFilterSet(Set.copyOf(includeIds), Set.copyOf(excludeIds), hadIncludeNames, unknownInclude);
    }

    private static List<String> parseCsvLower(final @Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        final List<String> out = new ArrayList<>();
        for (final String part : raw.split(",")) {
            final String norm = part.trim().toLowerCase(Locale.ROOT);
            if (!norm.isEmpty()) {
                out.add(norm);
            }
        }
        return List.copyOf(out);
    }

    private static boolean matchesBlockFilters(
        final AuditEvent e,
        final List<String> includeBlocks,
        final List<String> excludeBlocks
    ) {
        if (includeBlocks.isEmpty() && excludeBlocks.isEmpty()) {
            return true;
        }
        final boolean isContainer = e.action() == LcauArchiveFormat.ACTION_CONTAINER_ADD
            || e.action() == LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
        final String oldSpec = (isContainer
            ? GoldLeafWorldHistoryService.LIVE_STATE_CODEC.decodeItem(e.oldState())
            : GoldLeafWorldHistoryService.decodeBlockStateSpec(e.oldState())).toLowerCase(Locale.ROOT);
        final String newSpec = isContainer
            ? ""
            : GoldLeafWorldHistoryService.decodeBlockStateSpec(e.newState()).toLowerCase(Locale.ROOT);
        if (!includeBlocks.isEmpty()) {
            boolean matchedAny = false;
            for (final String inc : includeBlocks) {
                if (oldSpec.contains(inc) || newSpec.contains(inc)) {
                    matchedAny = true;
                    break;
                }
            }
            if (!matchedAny) {
                return false;
            }
        }
        for (final String exc : excludeBlocks) {
            if (oldSpec.contains(exc) || newSpec.contains(exc)) {
                return false;
            }
        }
        return true;
    }

    private static int[] normalizeBox(final int[] b) {
        return new int[]{
            Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5]),
            Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])
        };
    }

    private static int parseActionMask(final @Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        int mask = 0;
        for (final String part : raw.split(",")) {
            final String norm = part.trim().toLowerCase(Locale.ROOT);
            if (norm.isEmpty()) {
                continue;
            }
            boolean allDigits = true;
            for (int i = 0; i < norm.length(); i++) {
                if (!Character.isDigit(norm.charAt(i))) {
                    allDigits = false;
                    break;
                }
            }
            if (allDigits) {
                final int code = Integer.parseInt(norm);
                final int bit = LcauArchiveFormat.actionBit(code);
                if (bit == 0) {
                    throw new IllegalArgumentException("Action code out of range: " + raw);
                }
                mask |= bit;
                continue;
            }
            mask |= switch (norm) {
                case "block" -> LcauArchiveFormat.ACTION_MASK_BLOCK;
                case "break", "block_break", "-block" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_BLOCK_BREAK);
                case "place", "block_place", "+block" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_BLOCK_PLACE);
                case "change", "block_change" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_BLOCK_CHANGE);
                case "container" -> LcauArchiveFormat.ACTION_MASK_CONTAINER;
                case "container_add", "+container" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_CONTAINER_ADD);
                case "container_remove", "-container" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_CONTAINER_REMOVE);
                case "sign", "sign_edit" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_SIGN_EDIT);
                case "chat" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_CHAT);
                case "command", "cmd" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_COMMAND);
                case "kill", "entity_kill" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_ENTITY_KILL);
                case "hanging" -> LcauArchiveFormat.ACTION_MASK_HANGING;
                case "hanging_place", "+hanging" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_HANGING_PLACE);
                case "hanging_break", "-hanging" -> LcauArchiveFormat.actionBit(LcauArchiveFormat.ACTION_HANGING_BREAK);
                default -> throw new IllegalArgumentException("Unknown action filter '" + part + "'");
            };
        }
        return mask;
    }

    private List<UUID> resolvePairedPlayers(final @Nullable String selector) {
        if (selector == null || selector.isBlank()) {
            return List.of();
        }
        final List<UUID> out = new ArrayList<>();
        final MinecraftServer server = MinecraftServer.getServer();
        for (final String raw : selector.split(",")) {
            final String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            if ("all".equalsIgnoreCase(token) || "*".equals(token)) {
                if (server != null) {
                    for (final net.minecraft.server.level.ServerPlayer sp : server.getPlayerList().getPlayers()) {
                        out.add(sp.getUUID());
                    }
                }
                continue;
            }
            if (token.length() == 36 && token.charAt(8) == '-' && token.charAt(13) == '-'
                && token.charAt(18) == '-' && token.charAt(23) == '-') {
                try {
                    out.add(UUID.fromString(token));
                    continue;
                } catch (final IllegalArgumentException ex) {
                    LOGGER.warn("[GoldLeaf-History S-004] Invalid UUID token '{}' in players selector", token, ex);
                }
            }
            if (server != null) {
                final net.minecraft.server.level.ServerPlayer sp = server.getPlayerList().getPlayerByName(token);
                if (sp != null) {
                    out.add(sp.getUUID());
                }
            }
        }
        return List.copyOf(out);
    }

    private void stageLoadedChunksForCheckpoint() {
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        for (final ServerLevel level : server.getAllLevels()) {
            if (level == null || level.getWorld() == null) {
                continue;
            }
            final String dimId = level.dimension().identifier().toString();
            for (final org.bukkit.Chunk bukkitChunk : level.getWorld().getLoadedChunks()) {
                final var access = level.getChunkIfLoadedImmediately(bukkitChunk.getX(), bukkitChunk.getZ());
                if (!(access instanceof LevelChunk lc) || !lc.isUnsaved()) {
                    continue;
                }
                final LevelChunkSection[] secs = lc.getSections();
                final int[][] voxels = new int[secs.length][4096];
                for (int s = 0; s < secs.length; s++) {
                    final LevelChunkSection sec = secs[s];
                    if (sec == null || sec.hasOnlyAir()) {
                        continue;
                    }
                    final int[] dst = voxels[s];
                    for (int y = 0; y < 16; y++) {
                        final int yBase = y << 8;
                        for (int z = 0; z < 16; z++) {
                            final int yzBase = yBase | (z << 4);
                            for (int x = 0; x < 16; x++) {
                                dst[yzBase | x] = Block.BLOCK_STATE_REGISTRY.getId(sec.getBlockState(x, y, z));
                            }
                        }
                    }
                }
                this.pitrService.stageChunkVoxelsOffTick(dimId, bukkitChunk.getX(), bukkitChunk.getZ(), voxels);
            }
        }
    }

    private static boolean insideBox(final int x, final int y, final int z, final int[] box) {
        return x >= Math.min(box[0], box[3]) && x <= Math.max(box[0], box[3])
            && y >= Math.min(box[1], box[4]) && y <= Math.max(box[1], box[4])
            && z >= Math.min(box[2], box[5]) && z <= Math.max(box[2], box[5]);
    }

    private static String resolveWorldName(final CommandSender sender, final @Nullable String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            return GoldLeafWorldHistoryService.normalizeWorldId(explicit);
        }
        if (sender instanceof Player player && player.getWorld() != null) {
            return GoldLeafWorldHistoryService.normalizeWorldId(player.getWorld().getName());
        }
        return "minecraft:overworld";
    }

    private static long parseTargetWallTime(final String raw, final long nowMs) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("Empty timestamp");
        }
        if (raw.indexOf('T') >= 0 || raw.indexOf('-') >= 0) {
            return Instant.parse(raw).toEpochMilli();
        }
        if (Character.isDigit(raw.charAt(raw.length() - 1))) {
            return Long.parseLong(raw);
        }
        return nowMs - parseDurationMillis(raw);
    }

    public static long parseDurationMillis(final String raw) {
        if (raw == null || raw.length() < 2) {
            throw new IllegalArgumentException("Invalid duration: " + raw);
        }
        final char unit = Character.toLowerCase(raw.charAt(raw.length() - 1));
        final long qty = Long.parseLong(raw.substring(0, raw.length() - 1));
        if (qty <= 0L) {
            throw new IllegalArgumentException("Duration must be > 0: " + raw);
        }
        return switch (unit) {
            case 's' -> qty * 1_000L;
            case 'm' -> qty * 60_000L;
            case 'h' -> qty * 3_600_000L;
            case 'd' -> qty * 86_400_000L;
            default -> throw new IllegalArgumentException("Unsupported duration unit '" + unit + "' in " + raw);
        };
    }

    private static int[] parseCsvInts(final String csv, final int expected) {
        final String[] parts = csv.split(",");
        if (parts.length != expected) {
            throw new IllegalArgumentException("Expected " + expected + " comma-separated integers, got '" + csv + "'");
        }
        final int[] out = new int[expected];
        for (int i = 0; i < expected; i++) {
            out[i] = Integer.parseInt(parts[i].trim());
        }
        return out;
    }

    private static boolean checkPerm(
        final CommandSender sender,
        final String perm,
        final GoldLeafConfig.History hist
    ) {
        if (sender.isOp() || sender.hasPermission(perm)) {
            return true;
        }
        sendMsg(sender, hist.commands.messages.noPermission.replace("{permission}", perm));
        return false;
    }

    private static void sendMsg(final CommandSender sender, final String msg) {
        sender.sendMessage(msg);
    }

    private static String senderKey(final CommandSender sender) {
        return sender instanceof Player p ? "player:" + p.getUniqueId() : "console:" + sender.getName();
    }

    private static String usageString() {
        return "Usage: /goldleaf history <inspect|lookup|near|page|snapshots|checkpoint|verify|status|rewind|rollback|undo|confirm|cancel|purge|index|clips> [...]";
    }
}
