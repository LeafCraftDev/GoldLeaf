package dev.leafcraft.goldleaf.compat;

import io.papermc.paper.spi.PaperScoreboardSpi;
import io.papermc.paper.spi.PaperScoreboardSpi.VirtualScoreboardState;
import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free concurrent virtual scoreboard manager and global main-scoreboard coordinator
 * ({@code goldleaf-ADR-044} §3.3.1, {@code COMPAT-03}, {@code S-005}).
 *
 * <p>Virtual plugin scoreboards ({@code getNewScoreboard()} / {@code setPlayerBoard()}) maintain
 * lock-free concurrent objectives, scores, display slots, teams, and viewer sets while emitting
 * minimal packet delta events dispatched to subscribed viewers via {@code EntityScheduler#executeImmediate}
 * (or test sinks). Main vanilla scoreboard mutations coordinate safely on the global tick thread
 * without blocking region tick threads.</p>
 */
public final class GoldLeafVirtualScoreboardManager implements PaperScoreboardSpi.Provider {

    public enum DeltaType {
        OBJECTIVE_ADD,
        OBJECTIVE_REMOVE,
        SCORE_UPDATE,
        SCORE_RESET,
        DISPLAY_SLOT_SET,
        TEAM_ADD,
        TEAM_REMOVE,
        TEAM_ENTRY_ADD,
        TEAM_ENTRY_REMOVE,
        BOARD_ASSIGNED,
        BOARD_CLEARED
    }

    public record ScoreboardPacketDelta(
        UUID viewerId,
        long boardId,
        DeltaType type,
        String targetName,
        @Nullable String secondaryName,
        int value
    ) {
        public ScoreboardPacketDelta {
            Objects.requireNonNull(viewerId, "viewerId");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(targetName, "targetName");
        }
    }

    private static final GoldLeafVirtualScoreboardManager GLOBAL = new GoldLeafVirtualScoreboardManager();

    private final AtomicLong boardIds = new AtomicLong(1L);
    private final ConcurrentHashMap<UUID, ConcurrentVirtualBoard> playerBoards = new ConcurrentHashMap<>();
    private volatile @Nullable Consumer<ScoreboardPacketDelta> packetSink;
    private volatile @Nullable Consumer<Runnable> mainBoardCoordinator;

    public GoldLeafVirtualScoreboardManager() {
    }

    public static GoldLeafVirtualScoreboardManager global() {
        return GLOBAL;
    }

    public void setPacketSink(final @Nullable Consumer<ScoreboardPacketDelta> sink) {
        this.packetSink = sink;
    }

    public void setMainBoardCoordinator(final @Nullable Consumer<Runnable> coordinator) {
        this.mainBoardCoordinator = coordinator;
    }

    @Override
    public VirtualScoreboardState createVirtualBoard() {
        return new ConcurrentVirtualBoard(this.boardIds.getAndIncrement(), this::emitDelta);
    }

    @Override
    public void assignPlayerToVirtualBoard(final UUID playerId, final VirtualScoreboardState board) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(board, "board");
        if (!(board instanceof ConcurrentVirtualBoard concurrentBoard)) {
            throw new IllegalArgumentException("Unsupported VirtualScoreboardState implementation: " + board.getClass());
        }
        final ConcurrentVirtualBoard prev = this.playerBoards.put(playerId, concurrentBoard);
        if (prev != null && prev != concurrentBoard) {
            prev.removeViewer(playerId);
        }
        concurrentBoard.addViewer(playerId);
        emitDelta(new ScoreboardPacketDelta(
            playerId,
            concurrentBoard.boardId(),
            DeltaType.BOARD_ASSIGNED,
            "board:" + concurrentBoard.boardId(),
            null,
            0
        ));
    }

    @Override
    public void clearPlayerVirtualBoard(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        final ConcurrentVirtualBoard prev = this.playerBoards.remove(playerId);
        if (prev != null) {
            prev.removeViewer(playerId);
            emitDelta(new ScoreboardPacketDelta(
                playerId,
                prev.boardId(),
                DeltaType.BOARD_CLEARED,
                "board:" + prev.boardId(),
                null,
                0
            ));
        }
    }

    @Override
    public @Nullable VirtualScoreboardState getPlayerVirtualBoard(final UUID playerId) {
        return playerId != null ? this.playerBoards.get(playerId) : null;
    }

    @Override
    public void coordinateMainScoreboardMutation(final Runnable mutation) {
        Objects.requireNonNull(mutation, "mutation");
        final Consumer<Runnable> coordinator = this.mainBoardCoordinator;
        if (coordinator != null) {
            coordinator.accept(mutation);
        } else {
            mutation.run();
        }
    }

    private void emitDelta(final ScoreboardPacketDelta delta) {
        final Consumer<ScoreboardPacketDelta> sink = this.packetSink;
        if (sink != null) {
            sink.accept(delta);
        }
    }

    public void resetForTest() {
        this.playerBoards.clear();
        this.packetSink = null;
        this.mainBoardCoordinator = null;
    }

    public static final class ConcurrentVirtualBoard implements VirtualScoreboardState {
        private record ObjectiveState(
            String name,
            String criteria,
            String displayName,
            ConcurrentHashMap<String, Integer> scores
        ) {
        }

        private final long id;
        private final Consumer<ScoreboardPacketDelta> deltaEmitter;
        private final ConcurrentHashMap<String, ObjectiveState> objectives = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> displaySlots = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Set<String>> teams = new ConcurrentHashMap<>();
        private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();

        ConcurrentVirtualBoard(final long id, final Consumer<ScoreboardPacketDelta> deltaEmitter) {
            this.id = id;
            this.deltaEmitter = deltaEmitter;
        }

        void addViewer(final UUID viewerId) {
            this.viewers.add(viewerId);
        }

        void removeViewer(final UUID viewerId) {
            this.viewers.remove(viewerId);
        }

        private void broadcast(
            final DeltaType type,
            final String targetName,
            final @Nullable String secondaryName,
            final int value
        ) {
            for (final UUID viewer : this.viewers) {
                this.deltaEmitter.accept(new ScoreboardPacketDelta(
                    viewer, this.id, type, targetName, secondaryName, value
                ));
            }
        }

        @Override
        public long boardId() {
            return this.id;
        }

        @Override
        public boolean registerObjective(final String name, final String criteria, final String displayName) {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(criteria, "criteria");
            Objects.requireNonNull(displayName, "displayName");
            final ObjectiveState created = new ObjectiveState(name, criteria, displayName, new ConcurrentHashMap<>());
            if (this.objectives.putIfAbsent(name, created) != null) {
                return false;
            }
            broadcast(DeltaType.OBJECTIVE_ADD, name, displayName, 0);
            return true;
        }

        @Override
        public boolean unregisterObjective(final String name) {
            Objects.requireNonNull(name, "name");
            if (this.objectives.remove(name) == null) {
                return false;
            }
            this.displaySlots.entrySet().removeIf(entry -> name.equals(entry.getValue()));
            broadcast(DeltaType.OBJECTIVE_REMOVE, name, null, 0);
            return true;
        }

        @Override
        public boolean hasObjective(final String name) {
            return name != null && this.objectives.containsKey(name);
        }

        @Override
        public Set<String> objectiveNames() {
            return Collections.unmodifiableSet(Set.copyOf(this.objectives.keySet()));
        }

        @Override
        public void setScore(final String objectiveName, final String entry, final int score) {
            Objects.requireNonNull(objectiveName, "objectiveName");
            Objects.requireNonNull(entry, "entry");
            final ObjectiveState obj = this.objectives.get(objectiveName);
            if (obj == null) {
                throw new IllegalArgumentException("Unknown objective: " + objectiveName);
            }
            obj.scores().put(entry, score);
            broadcast(DeltaType.SCORE_UPDATE, objectiveName, entry, score);
        }

        @Override
        public @Nullable Integer getScore(final String objectiveName, final String entry) {
            final ObjectiveState obj = this.objectives.get(objectiveName);
            return obj != null ? obj.scores().get(entry) : null;
        }

        @Override
        public void resetScores(final String entry) {
            Objects.requireNonNull(entry, "entry");
            for (final ObjectiveState obj : this.objectives.values()) {
                if (obj.scores().remove(entry) != null) {
                    broadcast(DeltaType.SCORE_RESET, obj.name(), entry, 0);
                }
            }
        }

        @Override
        public void setDisplaySlot(final String slotName, final @Nullable String objectiveName) {
            Objects.requireNonNull(slotName, "slotName");
            if (objectiveName == null) {
                this.displaySlots.remove(slotName);
            } else {
                if (!this.objectives.containsKey(objectiveName)) {
                    throw new IllegalArgumentException("Unknown objective for slot " + slotName + ": " + objectiveName);
                }
                this.displaySlots.put(slotName, objectiveName);
            }
            broadcast(DeltaType.DISPLAY_SLOT_SET, slotName, objectiveName, 0);
        }

        @Override
        public @Nullable String getObjectiveInSlot(final String slotName) {
            return slotName != null ? this.displaySlots.get(slotName) : null;
        }

        @Override
        public boolean registerTeam(final String name) {
            Objects.requireNonNull(name, "name");
            if (this.teams.putIfAbsent(name, ConcurrentHashMap.newKeySet()) != null) {
                return false;
            }
            broadcast(DeltaType.TEAM_ADD, name, null, 0);
            return true;
        }

        @Override
        public boolean unregisterTeam(final String name) {
            Objects.requireNonNull(name, "name");
            if (this.teams.remove(name) == null) {
                return false;
            }
            broadcast(DeltaType.TEAM_REMOVE, name, null, 0);
            return true;
        }

        @Override
        public boolean hasTeam(final String name) {
            return name != null && this.teams.containsKey(name);
        }

        @Override
        public Set<String> teamNames() {
            return Collections.unmodifiableSet(Set.copyOf(this.teams.keySet()));
        }

        @Override
        public void addTeamEntry(final String teamName, final String entry) {
            Objects.requireNonNull(teamName, "teamName");
            Objects.requireNonNull(entry, "entry");
            final Set<String> entries = this.teams.get(teamName);
            if (entries == null) {
                throw new IllegalArgumentException("Unknown team: " + teamName);
            }
            if (entries.add(entry)) {
                broadcast(DeltaType.TEAM_ENTRY_ADD, teamName, entry, 0);
            }
        }

        @Override
        public boolean removeTeamEntry(final String teamName, final String entry) {
            Objects.requireNonNull(teamName, "teamName");
            Objects.requireNonNull(entry, "entry");
            final Set<String> entries = this.teams.get(teamName);
            if (entries == null) {
                return false;
            }
            final boolean removed = entries.remove(entry);
            if (removed) {
                broadcast(DeltaType.TEAM_ENTRY_REMOVE, teamName, entry, 0);
            }
            return removed;
        }

        @Override
        public Set<String> getTeamEntries(final String teamName) {
            final Set<String> entries = this.teams.get(teamName);
            return entries != null ? Set.copyOf(entries) : Set.of();
        }

        @Override
        public Collection<UUID> viewers() {
            return Set.copyOf(this.viewers);
        }
    }
}
