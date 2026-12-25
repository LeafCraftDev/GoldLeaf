package io.papermc.paper.spi;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate concurrent scoreboard SPI ({@code goldleaf-ADR-044} {@code COMPAT-03}).
 *
 * <p>Provides lock-free packet-backed virtual plugin scoreboards ({@code getNewScoreboard} /
 * {@code setPlayerBoard}) alongside region-safe global-thread coordination for the vanilla main
 * scoreboard ({@code getMainScoreboard}), preserving {@code ScoreboardSaveData} and shard sync
 * hooks with zero tick-thread locks ({@code S-005}).</p>
 */
public final class PaperScoreboardSpi {

    public interface VirtualScoreboardState {
        long boardId();

        boolean registerObjective(String name, String criteria, String displayName);

        boolean unregisterObjective(String name);

        boolean hasObjective(String name);

        Set<String> objectiveNames();

        void setScore(String objectiveName, String entry, int score);

        @Nullable Integer getScore(String objectiveName, String entry);

        void resetScores(String entry);

        void setDisplaySlot(String slotName, @Nullable String objectiveName);

        @Nullable String getObjectiveInSlot(String slotName);

        boolean registerTeam(String name);

        boolean unregisterTeam(String name);

        boolean hasTeam(String name);

        Set<String> teamNames();

        void addTeamEntry(String teamName, String entry);

        boolean removeTeamEntry(String teamName, String entry);

        Set<String> getTeamEntries(String teamName);

        Collection<UUID> viewers();
    }

    public interface Provider {
        VirtualScoreboardState createVirtualBoard();

        void assignPlayerToVirtualBoard(UUID playerId, VirtualScoreboardState board);

        void clearPlayerVirtualBoard(UUID playerId);

        @Nullable VirtualScoreboardState getPlayerVirtualBoard(UUID playerId);

        void coordinateMainScoreboardMutation(Runnable mutation);
    }

    private static volatile @Nullable Provider provider;

    private PaperScoreboardSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static @Nullable VirtualScoreboardState createVirtualBoard() {
        final Provider p = provider;
        return p != null ? p.createVirtualBoard() : null;
    }

    public static void assignPlayerToVirtualBoard(final UUID playerId, final VirtualScoreboardState board) {
        final Provider p = provider;
        if (p != null) {
            p.assignPlayerToVirtualBoard(playerId, board);
        }
    }

    public static void clearPlayerVirtualBoard(final UUID playerId) {
        final Provider p = provider;
        if (p != null) {
            p.clearPlayerVirtualBoard(playerId);
        }
    }

    public static @Nullable VirtualScoreboardState getPlayerVirtualBoard(final UUID playerId) {
        final Provider p = provider;
        return p != null ? p.getPlayerVirtualBoard(playerId) : null;
    }

    public static void coordinateMainScoreboardMutation(final Runnable mutation) {
        final Provider p = provider;
        if (p != null) {
            p.coordinateMainScoreboardMutation(mutation);
        } else {
            mutation.run();
        }
    }
}
