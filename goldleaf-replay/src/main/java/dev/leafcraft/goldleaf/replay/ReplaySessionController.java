package dev.leafcraft.goldleaf.replay;

import io.github.dailystruggle.anvil.kinematics.CombatExchange80B;
import io.github.dailystruggle.anvil.kinematics.CombatExchangeCursor;
import io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkPlaybackCursor;
import io.papermc.paper.history.WorldHistoryService;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone moderator replay session controller supporting:
 * <ol>
 *   <li><b>Look-based combat / killaura {@code .lctk} clip replays</b> backed by
 *       {@link KinematicTelemetryService}, {@link LctkClipReader}/{@link LctkPlaybackCursor}, and
 *       {@link VirtualActorPacketService} inside reserved {@code [0x7000_0000, 0x7FFF_FFFE]}
 *       (with look-ray and rewound-hitbox overlays, speed/step/seek/POV controls, and Bedrock
 *       degradation).</li>
 *   <li><b>Historical X-ray / bot tunnel block-break replays</b> around recent block mutations
 *       backed by {@link WorldHistoryService#lookupRadiusAsync} and viewer-only block previews
 *       (zero world mutation, deterministic {@code S-002} block restoration on stop/quit).</li>
 * </ol>
 *
 * <p>Compiled strictly against {@code :GoldLeaf:folia-api} and pure-Java 17 {@code :anvil-api}
 * with zero NMS imports, zero {@code :folia-server} internals, and zero reflection
 * ({@code goldleaf-ADR-057} {@code LCTK-07}).</p>
 *
 * @governedBy goldleaf-ADR-057
 * @governedBy goldleaf-ADR-056
 * @trace REQ-GL-STOR-012
 * @trace REQ-GL-OPS-010
 * @trace S-001
 * @trace S-002
 * @trace S-004
 * @trace S-005
 */
public final class ReplaySessionController implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReplaySessionController.class);

    private static final double MIN_SPEED = 0.25;
    private static final double MAX_SPEED = 4.0;
    private static final double[] SPEED_PRESETS = {0.25, 0.5, 1.0, 2.0, 4.0};
    private static final double PLAYER_EYE_HEIGHT = 1.62;
    private static final double DEFAULT_LOOK_RAY_LENGTH = 5.0;
    private static final Map<EquipmentSlot, Material> COMBAT_VISUAL_GEAR =
        Map.of(EquipmentSlot.HAND, Material.IRON_SWORD);
    private static final Map<EquipmentSlot, Material> MINER_VISUAL_GEAR =
        Map.of(EquipmentSlot.HAND, Material.DIAMOND_PICKAXE);

    /** Active replay mode for a moderator viewer. */
    public enum SessionKind {
        KINEMATIC_CLIP,
        BLOCK_TUNNEL_HISTORY
    }

    /** Immutable snapshot of a moderator's active replay session for status/HUD reporting. */
    public record SessionStatus(
        SessionKind kind,
        long currentTick,
        long startTick,
        long endTick,
        boolean paused,
        double speed,
        boolean overlaysEnabled,
        int povActorIndex,
        boolean viewerIsBedrock,
        int actorCount
    ) {
    }

    private record BlockKey(int x, int y, int z) {
    }

    private final Supplier<@Nullable KinematicTelemetryService> telemetrySupplier;
    private final Supplier<@Nullable VirtualActorPacketService> virtualActorSupplier;
    private final Supplier<@Nullable WorldHistoryService> historySupplier;
    private final ReplayViewerAdapter viewerAdapter;
    private final Executor offTickExecutor;
    private final ConcurrentHashMap<UUID, ActiveSession> sessions = new ConcurrentHashMap<>();

    public ReplaySessionController(
        final Supplier<@Nullable KinematicTelemetryService> telemetrySupplier,
        final Supplier<@Nullable VirtualActorPacketService> virtualActorSupplier,
        final Supplier<@Nullable WorldHistoryService> historySupplier,
        final ReplayViewerAdapter viewerAdapter
    ) {
        this(telemetrySupplier, virtualActorSupplier, historySupplier, viewerAdapter, ForkJoinPool.commonPool());
    }

    public ReplaySessionController(
        final Supplier<@Nullable KinematicTelemetryService> telemetrySupplier,
        final Supplier<@Nullable VirtualActorPacketService> virtualActorSupplier,
        final Supplier<@Nullable WorldHistoryService> historySupplier,
        final ReplayViewerAdapter viewerAdapter,
        final Executor offTickExecutor
    ) {
        this.telemetrySupplier = Objects.requireNonNull(telemetrySupplier, "telemetrySupplier");
        this.virtualActorSupplier = Objects.requireNonNull(virtualActorSupplier, "virtualActorSupplier");
        this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
        this.viewerAdapter = Objects.requireNonNull(viewerAdapter, "viewerAdapter");
        this.offTickExecutor = Objects.requireNonNull(offTickExecutor, "offTickExecutor");
    }

    /**
     * Opens an archived {@code .lctk} clip off-tick ({@code S-005}) and starts a virtual-actor
     * combat/movement replay session for {@code viewerUuid}.
     */
    public CompletableFuture<SessionStatus> startClipReplayAsync(
        final UUID viewerUuid,
        final UUID clipId,
        final boolean enableForensicOverlays
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(clipId, "clipId");
        final KinematicTelemetryService telemetry = this.telemetrySupplier.get();
        final VirtualActorPacketService virtualActors = this.virtualActorSupplier.get();
        if (telemetry == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("KinematicTelemetryService is unavailable on this server"));
        }
        if (virtualActors == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("VirtualActorPacketService is unavailable on this server"));
        }
        return telemetry
            .openClipDataAsync(clipId)
            .thenApplyAsync(
                handle -> {
                    if (handle == null) {
                        throw new IllegalArgumentException("Archived clip not found: " + clipId);
                    }
                    final LctkClipReader reader;
                    try {
                        reader = LctkClipReader.open(handle.filePath());
                    } catch (final IOException ex) {
                        throw new IllegalStateException("Failed opening .lctk clip " + clipId, ex);
                    }
                    if (reader.gopCount() == 0) {
                        try {
                            reader.close();
                        } catch (final IOException closeEx) {
                            LOGGER.warn(
                                "[GoldLeaf-Replay S-004] Failed closing empty .lctk clip reader for {}",
                                clipId,
                                closeEx
                            );
                        }
                        throw new IllegalStateException("Clip contains 0 GOPs: " + clipId);
                    }

                    stopSession(viewerUuid);
                    final boolean viewerIsBedrock = isBedrockViewer(telemetry, viewerUuid);
                    final ClipSession session =
                        new ClipSession(
                            viewerUuid,
                            reader,
                            virtualActors,
                            this.viewerAdapter,
                            viewerIsBedrock,
                            enableForensicOverlays
                        );
                    session.spawnInitialActors();
                    this.sessions.put(viewerUuid, session);
                    return session.status();
                },
                this.offTickExecutor
            );
    }

    /**
     * Queries historical block breaks/places around {@code (worldName, cx, cy, cz, radius)}
     * off-tick via {@link WorldHistoryService#lookupRadiusAsync} ({@code S-005}) and starts a
     * chronological tunnel/X-ray block-delta replay session for {@code viewerUuid}.
     */
    public CompletableFuture<SessionStatus> startBlockHistoryReplayAsync(
        final UUID viewerUuid,
        final String worldName,
        final int cx,
        final int cy,
        final int cz,
        final int radius,
        final @Nullable String actorFilter,
        final long minTick,
        final long maxTick
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(worldName, "worldName");
        if (radius < 1 || radius > 64) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Replay tunnel radius must be in [1, 64], got " + radius));
        }
        final WorldHistoryService history = this.historySupplier.get();
        if (history == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("WorldHistoryService is unavailable on this server"));
        }
        final KinematicTelemetryService telemetry = this.telemetrySupplier.get();
        final boolean viewerIsBedrock = telemetry != null && isBedrockViewer(telemetry, viewerUuid);
        return history
            .lookupRadiusAsync(worldName, cx, cy, cz, radius, actorFilter, minTick, maxTick)
            .thenCompose(
                records -> {
                    final List<WorldHistoryService.ActionRecord> blockOps = new ArrayList<>();
                    for (final WorldHistoryService.ActionRecord rec : records) {
                        if (rec.actionType() == WorldHistoryService.ActionType.BLOCK_BREAK
                            || rec.actionType() == WorldHistoryService.ActionType.BLOCK_PLACE
                            || rec.actionType() == WorldHistoryService.ActionType.BLOCK_CHANGE) {
                            blockOps.add(rec);
                        }
                    }
                    if (blockOps.isEmpty()) {
                        return CompletableFuture.failedFuture(
                            new IllegalArgumentException(
                                "No historical block mutations found in radius " + radius));
                    }
                    blockOps.sort(Comparator.comparingLong(WorldHistoryService.ActionRecord::tick));
                    final long opsStartTick = blockOps.get(0).tick();
                    final long opsEndTick = blockOps.get(blockOps.size() - 1).tick();
                    final String targetActorName = actorFilter != null && !actorFilter.isBlank()
                        ? actorFilter
                        : blockOps.get(0).actorName();

                    return findOverlappingClipAsync(telemetry, worldName, opsStartTick, opsEndTick, targetActorName)
                        .thenApply(
                            stitched -> {
                                stopSession(viewerUuid);
                                final BlockTunnelSession session =
                                    new BlockTunnelSession(
                                        viewerUuid,
                                        blockOps,
                                        this.virtualActorSupplier.get(),
                                        this.viewerAdapter,
                                        viewerIsBedrock,
                                        stitched
                                    );
                                session.initializePreState();
                                this.sessions.put(viewerUuid, session);
                                return session.status();
                            }
                        );
                }
            );
    }

    /**
     * Off-tick probe for an archived {@code .lctk} clip whose world and tick window overlap a
     * tunnel block-history replay, returning an opened reader + matched actor index or {@code null}.
     */
    private CompletableFuture<@Nullable StitchedClipAttachment> findOverlappingClipAsync(
        final @Nullable KinematicTelemetryService telemetry,
        final String worldName,
        final long minTick,
        final long maxTick,
        final String actorName
    ) {
        if (telemetry == null) {
            return CompletableFuture.completedFuture(null);
        }
        return telemetry
            .listClipsAsync()
            .thenComposeAsync(
                clips -> {
                    if (clips == null || clips.isEmpty()) {
                        return CompletableFuture.completedFuture(null);
                    }
                    // Probe candidate clips in reverse chronological order (most recent first), bounded to 8.
                    final List<KinematicTelemetryService.ClipDataSummary> candidates = new ArrayList<>(clips);
                    candidates.sort(
                        Comparator.comparingLong(KinematicTelemetryService.ClipDataSummary::endWallMs).reversed());
                    final int limit = Math.min(8, candidates.size());
                    CompletableFuture<@Nullable StitchedClipAttachment> chain = CompletableFuture.completedFuture(null);
                    for (int i = 0; i < limit; i++) {
                        final UUID clipId = candidates.get(i).clipId();
                        chain = chain.thenComposeAsync(
                            found -> {
                                if (found != null) {
                                    return CompletableFuture.completedFuture(found);
                                }
                                return telemetry
                                    .openClipDataAsync(clipId)
                                    .thenApplyAsync(
                                        handle -> tryMatchClipForTunnel(handle, worldName, minTick, maxTick, actorName),
                                        this.offTickExecutor
                                    )
                                    .exceptionally(
                                        ex -> {
                                            LOGGER.warn(
                                                "[GoldLeaf-Replay S-004] Failed probing clip {} for tunnel stitching",
                                                clipId,
                                                ex
                                            );
                                            return null;
                                        }
                                    );
                            },
                            this.offTickExecutor
                        );
                    }
                    return chain;
                },
                this.offTickExecutor
            )
            .exceptionally(
                ex -> {
                    LOGGER.warn("[GoldLeaf-Replay S-004] Failed listing clips for tunnel stitching", ex);
                    return null;
                }
            );
    }

    private static @Nullable StitchedClipAttachment tryMatchClipForTunnel(
        final KinematicTelemetryService.@Nullable ClipDataHandle handle,
        final String worldName,
        final long minTick,
        final long maxTick,
        final String actorName
    ) {
        if (handle == null) {
            return null;
        }
        LctkClipReader reader = null;
        try {
            reader = LctkClipReader.open(handle.filePath());
            if (reader.gopCount() == 0) {
                reader.close();
                return null;
            }
            final LctkClipWriter.WorldLinkDescriptor link = reader.worldLink();
            if (link != null && !worldMatches(link.worldId(), worldName)) {
                reader.close();
                return null;
            }
            final List<LctkClipWriter.GopDirEntry> dir = reader.gopDirectory();
            final long clipStart = dir.get(0).startTick();
            final long clipEnd = dir.get(dir.size() - 1).endTick();
            if (clipEnd < minTick || clipStart > maxTick) {
                reader.close();
                return null;
            }
            final List<LctkClipWriter.ActorManifestEntry> actors = reader.actors();
            int matchedIdx = -1;
            for (int i = 0; i < actors.size(); i++) {
                if (actors.get(i).displayName().equalsIgnoreCase(actorName)) {
                    matchedIdx = i;
                    break;
                }
            }
            if (matchedIdx < 0) {
                reader.close();
                return null;
            }
            final LctkClipWriter.ActorManifestEntry matched = actors.get(matchedIdx);
            final LctkClipReader owned = reader;
            reader = null;
            return new StitchedClipAttachment(owned, matchedIdx, matched.actorUuid(), matched.displayName());
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Replay S-004] Failed inspecting .lctk clip {} for tunnel match", handle.clipId(), ex);
            if (reader != null) {
                try {
                    reader.close();
                } catch (final IOException closeEx) {
                    LOGGER.warn("[GoldLeaf-Replay S-004] Failed closing probed .lctk reader", closeEx);
                }
            }
            return null;
        }
    }

    private static boolean worldMatches(final String linkWorldKey, final String worldName) {
        if (linkWorldKey.equalsIgnoreCase(worldName)) {
            return true;
        }
        if ("world".equalsIgnoreCase(worldName) && "minecraft:overworld".equalsIgnoreCase(linkWorldKey)) {
            return true;
        }
        return linkWorldKey.endsWith(":" + worldName);
    }

    /** Advances {@code viewerUuid}'s active replay session by one server tick (call on viewer entity thread). */
    public boolean tickSession(final UUID viewerUuid) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        return session.tick();
    }

    public boolean togglePaused(final UUID viewerUuid) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        final boolean next = !session.paused;
        session.setPaused(next);
        return next;
    }

    public double cycleSpeed(final UUID viewerUuid) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return 1.0;
        }
        final double cur = session.speed;
        for (int i = 0; i < SPEED_PRESETS.length; i++) {
            if (cur < SPEED_PRESETS[i] - 1e-6) {
                session.setSpeed(SPEED_PRESETS[i]);
                return SPEED_PRESETS[i];
            }
        }
        session.setSpeed(SPEED_PRESETS[0]);
        return SPEED_PRESETS[0];
    }

    public int cyclePovActor(final UUID viewerUuid) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return -1;
        }
        final int count = session.status().actorCount();
        if (count <= 0) {
            return -1;
        }
        final int next = session.povActorIndex + 1;
        if (next >= count) {
            session.setPovActor(-1);
            return -1;
        }
        return session.setPovActor(next) ? next : -1;
    }

    public boolean setPaused(final UUID viewerUuid, final boolean paused) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        session.setPaused(paused);
        return true;
    }

    public boolean setSpeed(final UUID viewerUuid, final double speed) {
        if (!Double.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
            throw new IllegalArgumentException("Replay speed must be in [0.25, 4.0], got " + speed);
        }
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        session.setSpeed(speed);
        return true;
    }

    public boolean stepTicks(final UUID viewerUuid, final long deltaTicks) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        return session.step(deltaTicks);
    }

    public boolean seekTick(final UUID viewerUuid, final long targetTick) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        return session.seek(targetTick);
    }

    public boolean toggleOverlays(final UUID viewerUuid) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        return session.toggleOverlays();
    }

    /**
     * Locks POV camera onto {@code actorIndex} ({@code < 0} resets camera to moderator's own entity).
     * Degrades cleanly on Bedrock/Geyser viewers ({@code KTELEM-09}, {@code LCTK-07}).
     */
    public boolean setPovActor(final UUID viewerUuid, final int actorIndex) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        if (session == null) {
            return false;
        }
        return session.setPovActor(actorIndex);
    }

    public @Nullable SessionStatus statusFor(final UUID viewerUuid) {
        final ActiveSession session = this.sessions.get(viewerUuid);
        return session == null ? null : session.status();
    }

    public boolean hasActiveSession(final UUID viewerUuid) {
        return this.sessions.containsKey(viewerUuid);
    }

    public int activeSessionCount() {
        return this.sessions.size();
    }

    /** Stops and deterministically cleans up {@code viewerUuid}'s replay session ({@code S-002}). */
    public boolean stopSession(final UUID viewerUuid) {
        final ActiveSession removed = this.sessions.remove(viewerUuid);
        if (removed == null) {
            return false;
        }
        removed.close(true);
        return true;
    }

    /** Cleans up resources when {@code viewerUuid} disconnects without sending packets to a closed socket ({@code S-002}). */
    public void onViewerQuit(final UUID viewerUuid) {
        final ActiveSession removed = this.sessions.remove(viewerUuid);
        if (removed != null) {
            removed.close(false);
        }
    }

    @Override
    public void close() {
        for (final UUID viewerId : List.copyOf(this.sessions.keySet())) {
            stopSession(viewerId);
        }
    }

    private static boolean isBedrockViewer(
        final KinematicTelemetryService telemetry, final UUID viewerUuid
    ) {
        final int slot = telemetry.actorSlotFor(viewerUuid);
        if (slot <= 0) {
            return false;
        }
        final KinematicTelemetryService.ActorMetadata meta = telemetry.actorMetadata(slot);
        return meta != null && meta.isBedrockGeyser();
    }

    private abstract static class ActiveSession {
        final UUID viewerUuid;
        final boolean viewerIsBedrock;
        volatile boolean paused;
        volatile double speed = 1.0;
        final AtomicBoolean overlaysEnabled;
        volatile int povActorIndex = -1;
        double tickAccumulator;

        ActiveSession(final UUID viewerUuid, final boolean viewerIsBedrock, final boolean overlaysEnabled) {
            this.viewerUuid = viewerUuid;
            this.viewerIsBedrock = viewerIsBedrock;
            this.overlaysEnabled = new AtomicBoolean(overlaysEnabled);
        }

        void setPaused(final boolean paused) {
            this.paused = paused;
        }

        void setSpeed(final double speed) {
            this.speed = speed;
        }

        boolean toggleOverlays() {
            boolean prev;
            boolean next;
            do {
                prev = this.overlaysEnabled.get();
                next = !prev;
            } while (!this.overlaysEnabled.compareAndSet(prev, next));
            return next;
        }

        abstract boolean tick();

        abstract boolean step(long deltaTicks);

        abstract boolean seek(long targetTick);

        abstract boolean setPovActor(int actorIndex);

        abstract SessionStatus status();

        abstract void close(boolean viewerStillOnline);
    }

    private static final class ClipSession extends ActiveSession {
        private final LctkClipReader reader;
        private final LctkPlaybackCursor cursor;
        private final VirtualActorPacketService virtualActors;
        private final ReplayViewerAdapter viewerAdapter;
        private final long startTick;
        private final long endTick;
        private final int[] actorVirtualIds;
        private final Map<Integer, Integer> actorSlotToVirtualId = new HashMap<>();
        private final KinematicFrameCursor frameScratch = new KinematicFrameCursor();
        private final CombatExchangeCursor combatScratch = new CombatExchangeCursor();
        private final Set<BlockKey> modifiedPreviewBlocks = new LinkedHashSet<>();
        private long currentTick;

        ClipSession(
            final UUID viewerUuid,
            final LctkClipReader reader,
            final VirtualActorPacketService virtualActors,
            final ReplayViewerAdapter viewerAdapter,
            final boolean viewerIsBedrock,
            final boolean overlaysEnabled
        ) {
            super(viewerUuid, viewerIsBedrock, overlaysEnabled);
            this.reader = reader;
            this.cursor = new LctkPlaybackCursor(reader);
            this.virtualActors = virtualActors;
            this.viewerAdapter = viewerAdapter;
            final List<LctkClipWriter.GopDirEntry> dir = reader.gopDirectory();
            this.startTick = dir.get(0).startTick();
            this.endTick = dir.get(dir.size() - 1).endTick();
            this.currentTick = this.startTick;

            final List<LctkClipWriter.ActorManifestEntry> actors = reader.actors();
            this.actorVirtualIds = new int[actors.size()];
            int nextVid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN;
            for (int i = 0; i < actors.size(); i++) {
                if (nextVid > VirtualActorPacketService.VIRTUAL_ENTITY_ID_MAX) {
                    throw new IllegalStateException("Exhausted reserved virtual entity ID range");
                }
                final int vid = nextVid++;
                this.actorVirtualIds[i] = vid;
                this.actorSlotToVirtualId.put(actors.get(i).actorSlotId(), vid);
            }
        }

        void spawnInitialActors() {
            try {
                if (!this.cursor.seekTick(this.startTick)) {
                    return;
                }
                final LctkOffHeapGopView gop = this.cursor.currentGop();
                final List<LctkClipWriter.ActorManifestEntry> actors = this.reader.actors();
                final int count = Math.min(actors.size(), gop.actorCount());
                for (int i = 0; i < count; i++) {
                    this.cursor.readActorFrame(i, this.frameScratch);
                    final LctkClipWriter.ActorManifestEntry entry = actors.get(i);
                    final int vid = this.actorVirtualIds[i];
                    if (entry.actorKind() == 0) {
                        final ReplayViewerAdapter.CachedSkin skin =
                            this.viewerAdapter.resolveCachedSkin(entry.actorUuid(), entry.displayName());
                        final VirtualActorPacketService.VirtualPlayerProfile profile =
                            new VirtualActorPacketService.VirtualPlayerProfile(
                                entry.actorUuid(),
                                entry.displayName(),
                                skin.textureValue(),
                                skin.textureSignature()
                            );
                        this.virtualActors.spawnVirtualPlayer(
                            this.viewerUuid,
                            vid,
                            profile,
                            this.frameScratch.x,
                            this.frameScratch.y,
                            this.frameScratch.z,
                            this.frameScratch.yaw,
                            this.frameScratch.pitch,
                            this.frameScratch.yaw
                        );
                        this.virtualActors.setEquipmentMaterials(this.viewerUuid, vid, COMBAT_VISUAL_GEAR);
                    } else {
                        this.virtualActors.spawnVirtualEntity(
                            this.viewerUuid,
                            vid,
                            entry.actorUuid(),
                            mapActorKindToEntityType(entry.actorKind()),
                            this.frameScratch.x,
                            this.frameScratch.y,
                            this.frameScratch.z,
                            this.frameScratch.yaw,
                            this.frameScratch.pitch,
                            this.frameScratch.yaw
                        );
                    }
                }
            } catch (final IOException ex) {
                throw new IllegalStateException("Failed spawning initial clip actors", ex);
            }
        }

        @Override
        boolean tick() {
            if (this.paused) {
                return true;
            }
            this.tickAccumulator += this.speed;
            final long advance = (long) Math.floor(this.tickAccumulator);
            if (advance <= 0L) {
                return true;
            }
            this.tickAccumulator -= advance;
            final long next = Math.min(this.endTick, this.currentTick + advance);
            final boolean ok = renderTick(next);
            if (next >= this.endTick) {
                this.paused = true;
            }
            return ok;
        }

        @Override
        boolean step(final long deltaTicks) {
            this.paused = true;
            final long clamped = Math.max(this.startTick, Math.min(this.endTick, this.currentTick + deltaTicks));
            return renderTick(clamped);
        }

        @Override
        boolean seek(final long targetTick) {
            final long clamped = Math.max(this.startTick, Math.min(this.endTick, targetTick));
            return renderTick(clamped);
        }

        @Override
        boolean setPovActor(final int actorIndex) {
            if (actorIndex < 0) {
                this.povActorIndex = -1;
                this.virtualActors.resetCamera(this.viewerUuid);
                return true;
            }
            if (actorIndex >= this.actorVirtualIds.length) {
                return false;
            }
            if (this.viewerIsBedrock) {
                // Bedrock/Geyser degradation (KTELEM-09, LCTK-07): keep free-fly camera.
                this.povActorIndex = -1;
                this.viewerAdapter.sendMessage(
                    this.viewerUuid,
                    "POV camera lock is degraded to free-fly spectator mode for Bedrock/Geyser viewers."
                );
                return false;
            }
            this.povActorIndex = actorIndex;
            return this.virtualActors.setCameraTarget(this.viewerUuid, this.actorVirtualIds[actorIndex]);
        }

        private boolean renderTick(final long tick) {
            try {
                if (!this.cursor.seekTick(tick)) {
                    return false;
                }
                this.currentTick = tick;
                final LctkOffHeapGopView gop = this.cursor.currentGop();
                final int count = Math.min(this.actorVirtualIds.length, gop.actorCount());
                for (int i = 0; i < count; i++) {
                    this.cursor.readActorFrame(i, this.frameScratch);
                    final int vid = this.actorVirtualIds[i];
                    final boolean onGround = (this.frameScratch.inputAndPoseMask56 & 1L) != 0L;
                    final float headYaw = this.frameScratch.yaw + (this.frameScratch.headYawDelta8 * (360.0f / 256.0f));
                    this.virtualActors.moveAndLook(
                        this.viewerUuid,
                        vid,
                        this.frameScratch.x,
                        this.frameScratch.y,
                        this.frameScratch.z,
                        this.frameScratch.yaw,
                        this.frameScratch.pitch,
                        headYaw,
                        onGround
                    );
                    int poseFlags = 0;
                    if ((this.frameScratch.inputAndPoseMask56 & 4L) != 0L) {
                        poseFlags |= VirtualActorPacketService.POSE_FLAG_SPRINTING;
                    }
                    if ((this.frameScratch.inputAndPoseMask56 & 8L) != 0L) {
                        poseFlags |= VirtualActorPacketService.POSE_FLAG_SNEAKING;
                    }
                    if ((this.frameScratch.physicsContextMask64 & 4L) != 0L) {
                        poseFlags |= VirtualActorPacketService.POSE_FLAG_FALL_FLYING;
                    }
                    final boolean overlays = this.overlaysEnabled.get();
                    if (overlays) {
                        poseFlags |= VirtualActorPacketService.POSE_FLAG_GLOWING;
                    }
                    this.virtualActors.setPoseFlags(this.viewerUuid, vid, poseFlags);
                    if (overlays) {
                        this.viewerAdapter.renderLookRay(
                            this.viewerUuid,
                            this.frameScratch.x,
                            this.frameScratch.y + PLAYER_EYE_HEIGHT,
                            this.frameScratch.z,
                            headYaw,
                            this.frameScratch.pitch,
                            DEFAULT_LOOK_RAY_LENGTH
                        );
                    }
                }

                // Emit combat swing/crit animations & rewound target AABB overlay at exact combat tick.
                final int tickOffset = (int) (tick - gop.startTick());
                final int combatCount = gop.combatEventCount();
                for (int c = 0; c < combatCount; c++) {
                    final int evTickOff = gop.readCombatEvent(c, this.combatScratch);
                    if (evTickOff != tickOffset) {
                        continue;
                    }
                    final Integer attackerVid = this.actorSlotToVirtualId.get(this.combatScratch.attackerSlotId);
                    if (attackerVid != null) {
                        this.virtualActors.animate(
                            this.viewerUuid, attackerVid, VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND);
                    }
                    final Integer victimVid = this.actorSlotToVirtualId.get(this.combatScratch.victimSlotId);
                    if (victimVid != null) {
                        this.virtualActors.hurtAnimation(this.viewerUuid, victimVid, this.combatScratch.attackerYaw);
                        final VirtualActorPacketService.AnimationAction hitAnim =
                            (this.combatScratch.combatFlags & CombatExchange80B.FLAG_CRIT) != 0
                                ? VirtualActorPacketService.AnimationAction.CRITICAL_HIT
                                : VirtualActorPacketService.AnimationAction.MAGIC_CRITICAL_HIT;
                        this.virtualActors.animate(this.viewerUuid, victimVid, hitAnim);
                    }
                    if (this.overlaysEnabled.get()) {
                        final double eyeX = this.combatScratch.attackerEyeQx / 4096.0;
                        final double eyeY = this.combatScratch.attackerEyeQy / 4096.0;
                        final double eyeZ = this.combatScratch.attackerEyeQz / 4096.0;
                        final double tgtX = eyeX + (this.combatScratch.rewoundCenterDxQ12 / 4096.0);
                        final double tgtY = eyeY + (this.combatScratch.rewoundCenterDyQ12 / 4096.0);
                        final double tgtZ = eyeZ + (this.combatScratch.rewoundCenterDzQ12 / 4096.0);
                        final double halfW = this.combatScratch.rewoundHalfWidthQ12 / 4096.0;
                        final double height = this.combatScratch.rewoundHeightQ12 / 4096.0;
                        this.viewerAdapter.renderTargetAabb(this.viewerUuid, tgtX, tgtY, tgtZ, halfW, height);
                    }
                }

                // Emit inline historical world block deltas for this tick.
                gop.forEachWorldDelta(
                    (deltaTickOff, x, y, z, oldId, newId, flags) -> {
                        if (deltaTickOff == tickOffset) {
                            this.modifiedPreviewBlocks.add(new BlockKey(x, y, z));
                            this.viewerAdapter.sendBlockPreview(
                                this.viewerUuid, x, y, z, newId == 0 ? "minecraft:air" : "minecraft:stone");
                        }
                    });

                this.viewerAdapter.sendActionBar(
                    this.viewerUuid,
                    "Replay [CLIP] tick=" + tick + "/" + this.endTick
                        + " speed=" + this.speed + "x"
                        + (this.paused ? " [PAUSED]" : "")
                        + (this.overlaysEnabled.get() ? " [OVERLAY]" : "")
                );
                return true;
            } catch (final IOException ex) {
                this.viewerAdapter.sendMessage(this.viewerUuid, "Replay seek failed: " + ex.getMessage());
                this.paused = true;
                return false;
            }
        }

        @Override
        SessionStatus status() {
            return new SessionStatus(
                SessionKind.KINEMATIC_CLIP,
                this.currentTick,
                this.startTick,
                this.endTick,
                this.paused,
                this.speed,
                this.overlaysEnabled.get(),
                this.povActorIndex,
                this.viewerIsBedrock,
                this.actorVirtualIds.length
            );
        }

        @Override
        void close(final boolean viewerStillOnline) {
            if (viewerStillOnline) {
                this.virtualActors.despawnAllForViewer(this.viewerUuid);
                for (final BlockKey key : this.modifiedPreviewBlocks) {
                    this.viewerAdapter.restoreLiveBlock(this.viewerUuid, key.x(), key.y(), key.z());
                }
            }
            this.modifiedPreviewBlocks.clear();
            try {
                this.reader.close();
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-Replay S-004] Failed closing .lctk clip reader on teardown", ex);
            }
        }
    }

    private static EntityType mapActorKindToEntityType(final int actorKind) {
        return switch (actorKind) {
            case 2 -> EntityType.ARROW;
            case 3 -> EntityType.OAK_BOAT;
            default -> EntityType.ZOMBIE;
        };
    }

    private record StitchedClipAttachment(
        LctkClipReader reader,
        int actorIndex,
        UUID actorUuid,
        String actorName
    ) {}

    private static final class BlockTunnelSession extends ActiveSession {
        private final List<WorldHistoryService.ActionRecord> records;
        private final @Nullable VirtualActorPacketService virtualActors;
        private final ReplayViewerAdapter viewerAdapter;
        private final @Nullable StitchedClipAttachment stitchedClip;
        private final @Nullable LctkPlaybackCursor stitchedCursor;
        private final KinematicFrameCursor frameScratch = new KinematicFrameCursor();
        private final long startTick;
        private final long endTick;
        private final Set<BlockKey> touchedBlocks = new LinkedHashSet<>();
        private final int virtualMinerId = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN;
        private boolean minerSpawned;
        private double lastMinerX;
        private double lastMinerY;
        private double lastMinerZ;
        private long currentTick;
        private int nextRecordIdx;

        BlockTunnelSession(
            final UUID viewerUuid,
            final List<WorldHistoryService.ActionRecord> records,
            final @Nullable VirtualActorPacketService virtualActors,
            final ReplayViewerAdapter viewerAdapter,
            final boolean viewerIsBedrock,
            final @Nullable StitchedClipAttachment stitchedClip
        ) {
            super(viewerUuid, viewerIsBedrock, true);
            this.records = records;
            this.virtualActors = virtualActors;
            this.viewerAdapter = viewerAdapter;
            this.stitchedClip = stitchedClip;
            this.stitchedCursor = stitchedClip != null ? new LctkPlaybackCursor(stitchedClip.reader()) : null;
            this.startTick = records.get(0).tick();
            this.endTick = records.get(records.size() - 1).tick();
            this.currentTick = this.startTick - 1L;
        }

        void initializePreState() {
            // Rewind viewer-only blocks to their earliest pre-mutation oldStateSpec so the moderator
            // watches the tunnel get dug step by step from the original solid terrain.
            final Map<BlockKey, String> earliestOldState = new HashMap<>();
            for (final WorldHistoryService.ActionRecord rec : this.records) {
                final BlockKey key = new BlockKey(rec.x(), rec.y(), rec.z());
                earliestOldState.putIfAbsent(key, rec.oldStateSpec());
                this.touchedBlocks.add(key);
            }
            for (final var entry : earliestOldState.entrySet()) {
                this.viewerAdapter.sendBlockPreview(
                    this.viewerUuid,
                    entry.getKey().x(),
                    entry.getKey().y(),
                    entry.getKey().z(),
                    entry.getValue()
                );
            }
            if (this.virtualActors != null) {
                final WorldHistoryService.ActionRecord first = this.records.get(0);
                final UUID minerUuid = this.stitchedClip != null
                    ? this.stitchedClip.actorUuid()
                    : UUID.nameUUIDFromBytes(
                        ("replay:" + first.actorName()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                final String minerName = this.stitchedClip != null
                    ? this.stitchedClip.actorName()
                    : first.actorName();
                final ReplayViewerAdapter.CachedSkin skin =
                    this.viewerAdapter.resolveCachedSkin(minerUuid, minerName);
                final VirtualActorPacketService.VirtualPlayerProfile profile =
                    new VirtualActorPacketService.VirtualPlayerProfile(
                        minerUuid,
                        minerName,
                        skin.textureValue(),
                        skin.textureSignature()
                    );
                double spawnX = first.x() + 0.5;
                double spawnY = first.y();
                double spawnZ = first.z() + 0.5;
                float spawnYaw = 0.0f;
                float spawnPitch = 0.0f;
                if (this.stitchedClip != null && this.stitchedCursor != null) {
                    try {
                        if (this.stitchedCursor.seekTick(this.startTick)) {
                            this.stitchedCursor.readActorFrame(this.stitchedClip.actorIndex(), this.frameScratch);
                            spawnX = this.frameScratch.x;
                            spawnY = this.frameScratch.y;
                            spawnZ = this.frameScratch.z;
                            spawnYaw = this.frameScratch.yaw;
                            spawnPitch = this.frameScratch.pitch;
                        }
                    } catch (final IOException ex) {
                        LOGGER.warn("[GoldLeaf-Replay S-004] Failed seeking stitched .lctk spawn pose", ex);
                    }
                }
                this.lastMinerX = spawnX;
                this.lastMinerY = spawnY;
                this.lastMinerZ = spawnZ;
                this.minerSpawned =
                    this.virtualActors.spawnVirtualPlayer(
                        this.viewerUuid,
                        this.virtualMinerId,
                        profile,
                        spawnX,
                        spawnY,
                        spawnZ,
                        spawnYaw,
                        spawnPitch,
                        spawnYaw
                    );
                if (this.minerSpawned) {
                    this.virtualActors.setEquipmentMaterials(
                        this.viewerUuid, this.virtualMinerId, MINER_VISUAL_GEAR);
                }
            }
        }

        @Override
        @SuppressWarnings("java:S3516") // Implements ReplaySession.tick(); in-memory action replay has no I/O failure state
        boolean tick() {
            if (!this.paused) {
                this.tickAccumulator += this.speed;
                final long advance = (long) Math.floor(this.tickAccumulator);
                if (advance > 0L) {
                    this.tickAccumulator -= advance;
                    final long target = Math.min(this.endTick, Math.max(this.startTick, this.currentTick + advance));
                    applyUpToTick(target);
                    if (target >= this.endTick) {
                        this.paused = true;
                    }
                }
            }
            return true;
        }

        @Override
        boolean step(final long deltaTicks) {
            this.paused = true;
            return seek(this.currentTick + deltaTicks);
        }

        @Override
        boolean seek(final long targetTick) {
            final long clamped = Math.max(this.startTick - 1L, Math.min(this.endTick, targetTick));
            if (clamped < this.currentTick) {
                this.nextRecordIdx = 0;
                initializePreState();
            }
            applyUpToTick(clamped);
            return true;
        }

        @Override
        boolean setPovActor(final int actorIndex) {
            if (this.virtualActors == null || !this.minerSpawned) {
                return false;
            }
            if (actorIndex < 0) {
                this.povActorIndex = -1;
                return this.virtualActors.resetCamera(this.viewerUuid);
            }
            if (this.viewerIsBedrock) {
                this.povActorIndex = -1;
                return false;
            }
            this.povActorIndex = 0;
            return this.virtualActors.setCameraTarget(this.viewerUuid, this.virtualMinerId);
        }

        private void applyUpToTick(final long targetTick) {
            this.currentTick = targetTick;
            boolean usedStitchedPose = false;
            if (this.virtualActors != null
                && this.minerSpawned
                && this.stitchedClip != null
                && this.stitchedCursor != null) {
                try {
                    if (this.stitchedCursor.seekTick(targetTick)) {
                        this.stitchedCursor.readActorFrame(this.stitchedClip.actorIndex(), this.frameScratch);
                        final boolean onGround = (this.frameScratch.inputAndPoseMask56 & 1L) != 0L;
                        final float headYaw =
                            this.frameScratch.yaw + (this.frameScratch.headYawDelta8 * (360.0f / 256.0f));
                        this.virtualActors.moveAndLook(
                            this.viewerUuid,
                            this.virtualMinerId,
                            this.frameScratch.x,
                            this.frameScratch.y,
                            this.frameScratch.z,
                            this.frameScratch.yaw,
                            this.frameScratch.pitch,
                            headYaw,
                            onGround
                        );
                        int poseFlags = 0;
                        if ((this.frameScratch.inputAndPoseMask56 & 4L) != 0L) {
                            poseFlags |= VirtualActorPacketService.POSE_FLAG_SPRINTING;
                        }
                        if ((this.frameScratch.inputAndPoseMask56 & 8L) != 0L) {
                            poseFlags |= VirtualActorPacketService.POSE_FLAG_SNEAKING;
                        }
                        if (this.overlaysEnabled.get()) {
                            poseFlags |= VirtualActorPacketService.POSE_FLAG_GLOWING;
                            this.viewerAdapter.renderLookRay(
                                this.viewerUuid,
                                this.frameScratch.x,
                                this.frameScratch.y + PLAYER_EYE_HEIGHT,
                                this.frameScratch.z,
                                headYaw,
                                this.frameScratch.pitch,
                                DEFAULT_LOOK_RAY_LENGTH
                            );
                        }
                        this.virtualActors.setPoseFlags(this.viewerUuid, this.virtualMinerId, poseFlags);
                        this.lastMinerX = this.frameScratch.x;
                        this.lastMinerY = this.frameScratch.y;
                        this.lastMinerZ = this.frameScratch.z;
                        usedStitchedPose = true;
                    }
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Replay S-004] Failed reading stitched .lctk pose at tick {}", targetTick, ex);
                }
            }
            while (this.nextRecordIdx < this.records.size()
                && this.records.get(this.nextRecordIdx).tick() <= targetTick) {
                final WorldHistoryService.ActionRecord rec = this.records.get(this.nextRecordIdx++);
                this.viewerAdapter.sendBlockPreview(
                    this.viewerUuid, rec.x(), rec.y(), rec.z(), rec.newStateSpec());
                if (this.virtualActors != null && this.minerSpawned) {
                    if (!usedStitchedPose) {
                        final double targetX = rec.x() + 0.5;
                        final double targetY = rec.y();
                        final double targetZ = rec.z() + 0.5;
                        final float lookYaw = computeYawDegrees(this.lastMinerX, this.lastMinerZ, targetX, targetZ);
                        final float lookPitch = computePitchDegrees(
                            this.lastMinerX, this.lastMinerY + PLAYER_EYE_HEIGHT, this.lastMinerZ,
                            targetX, targetY + 0.5, targetZ);
                        this.virtualActors.moveAndLook(
                            this.viewerUuid,
                            this.virtualMinerId,
                            targetX,
                            targetY,
                            targetZ,
                            lookYaw,
                            lookPitch,
                            lookYaw,
                            true
                        );
                        if (this.overlaysEnabled.get()) {
                            this.viewerAdapter.renderLookRay(
                                this.viewerUuid,
                                targetX,
                                targetY + PLAYER_EYE_HEIGHT,
                                targetZ,
                                lookYaw,
                                lookPitch,
                                DEFAULT_LOOK_RAY_LENGTH
                            );
                        }
                        this.lastMinerX = targetX;
                        this.lastMinerY = targetY;
                        this.lastMinerZ = targetZ;
                    }
                    this.virtualActors.animate(
                        this.viewerUuid,
                        this.virtualMinerId,
                        VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND
                    );
                }
            }
            this.viewerAdapter.sendActionBar(
                this.viewerUuid,
                (this.stitchedClip != null ? "Replay [TUNNEL+LCTK] tick=" : "Replay [TUNNEL] tick=")
                    + targetTick + "/" + this.endTick
                    + " ops=" + this.nextRecordIdx + "/" + this.records.size()
                    + (this.paused ? " [PAUSED]" : "")
            );
        }

        private static float computeYawDegrees(
            final double fromX, final double fromZ, final double toX, final double toZ
        ) {
            final double dx = toX - fromX;
            final double dz = toZ - fromZ;
            if (dx * dx + dz * dz < 1e-6) {
                return 0.0f;
            }
            return (float) Math.toDegrees(Math.atan2(-dx, dz));
        }

        private static float computePitchDegrees(
            final double fromX, final double fromY, final double fromZ,
            final double toX, final double toY, final double toZ
        ) {
            final double dx = toX - fromX;
            final double dy = toY - fromY;
            final double dz = toZ - fromZ;
            final double horiz = Math.sqrt(dx * dx + dz * dz);
            if (horiz < 1e-6 && Math.abs(dy) < 1e-6) {
                return 0.0f;
            }
            return (float) -Math.toDegrees(Math.atan2(dy, horiz));
        }

        @Override
        SessionStatus status() {
            return new SessionStatus(
                SessionKind.BLOCK_TUNNEL_HISTORY,
                this.currentTick,
                this.startTick,
                this.endTick,
                this.paused,
                this.speed,
                this.overlaysEnabled.get(),
                this.povActorIndex,
                this.viewerIsBedrock,
                this.minerSpawned ? 1 : 0
            );
        }

        @Override
        void close(final boolean viewerStillOnline) {
            if (viewerStillOnline) {
                if (this.virtualActors != null && this.minerSpawned) {
                    this.virtualActors.despawnAllForViewer(this.viewerUuid);
                }
                for (final BlockKey key : this.touchedBlocks) {
                    this.viewerAdapter.restoreLiveBlock(this.viewerUuid, key.x(), key.y(), key.z());
                }
            }
            this.touchedBlocks.clear();
            this.minerSpawned = false;
            if (this.stitchedClip != null) {
                try {
                    this.stitchedClip.reader().close();
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Replay S-004] Failed closing stitched .lctk reader on tunnel teardown", ex);
                }
            }
        }
    }
}
