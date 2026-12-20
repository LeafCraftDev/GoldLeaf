package io.papermc.paper.spi;

import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate history &amp; audit hook SPI bridging internal Minecraft mutation seams
 * into Layer 2 4D snapshot ({@code goldleaf-ADR-054}) and causal action audit ({@code goldleaf-ADR-055})
 * engines ({@code GL-PATCH-001}, {@code AUDIT-04}, {@code PITR-01}, {@code S-005}).
 *
 * <p>Exposes two single-{@code volatile} fast-path guards ({@link #isActionsActive()} and
 * {@link #isSnapshotsActive()}) so disabled deployments incur {@code ~0 ns} and {@code 0 B}
 * allocation across all server mutation seams.</p>
 */
public final class PaperHistorySpi {

    public interface Provider {

        default boolean isActionsActive() {
            return false;
        }

        default boolean isSnapshotsActive() {
            return false;
        }

        default boolean hasAnyInspectWandActive() {
            return false;
        }

        default long allocateRootCauseId() {
            return 0L;
        }

        default void onBlockBreak(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState oldState,
            final BlockState newState,
            final long rootCauseId
        ) {
        }

        default void onBlockPlace(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState oldState,
            final BlockState newState,
            final long rootCauseId
        ) {
        }

        default void onBlockChange(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState oldState,
            final BlockState newState,
            final long rootCauseId
        ) {
        }

        default void onContainerTransfer(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final int itemRegistryId,
            final int signedDelta,
            final long rootCauseId
        ) {
        }

        default void onSignEdit(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState signState
        ) {
        }

        default void onSignEdit(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState signState,
            final @Nullable String signText
        ) {
            this.onSignEdit(level, pos, actorUuid, actorName, signState);
        }

        default void onRegionChunkSaved(
            final String worldId,
            final int chunkX,
            final int chunkZ
        ) {
        }

        default void onChat(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String message
        ) {
        }

        default void onCommand(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String commandLine
        ) {
        }

        default void onEntityKill(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String entityTypeKey,
            final long rootCauseId
        ) {
        }

        default void onHangingPlace(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String entityTypeKey,
            final long rootCauseId
        ) {
        }

        default void onHangingBreak(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String entityTypeKey,
            final long rootCauseId
        ) {
        }

        default void onPlayerDisconnect(final UUID playerId) {
        }

        default void onMcaChunkWritten(
            final String worldId,
            final int chunkX,
            final int chunkZ,
            final byte[] uncompressedChunkNbt
        ) {
        }

        /**
         * Invoked on left-click or right-click block interaction when an inspect wand may be active.
         *
         * @param player interacting player
         * @param level  owning server level
         * @param pos    clicked block position
         * @return {@code true} if the player had the inspect wand active and the click was consumed
         */
        default boolean tryHandleInspectWandClick(
            final ServerPlayer player,
            final ServerLevel level,
            final BlockPos pos
        ) {
            return false;
        }

        default void onPlayerDataSaved(final UUID playerId, final byte[] compressedNbt) {
        }
    }

    private static volatile @Nullable Provider provider;
    private static volatile boolean actionsActive = false;
    private static volatile boolean snapshotsActive = false;

    private PaperHistorySpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
        refreshActiveFlags();
    }

    public static void refreshActiveFlags() {
        final Provider p = provider;
        actionsActive = p != null && p.isActionsActive();
        snapshotsActive = p != null && p.isSnapshotsActive();
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
        actionsActive = false;
        snapshotsActive = false;
    }

    /**
     * Single volatile read fast-path for tick-thread audit hooks ({@code ~0 ns} when disabled).
     *
     * @return {@code true} if causal action audit is active
     */
    public static boolean isActionsActive() {
        return actionsActive;
    }

    /**
     * Single volatile read fast-path for PITR staging hooks ({@code ~0 ns} when disabled).
     *
     * @return {@code true} if 4D PITR snapshots are active
     */
    public static boolean isSnapshotsActive() {
        return snapshotsActive;
    }

    public static long allocateRootCauseId() {
        final Provider p = provider;
        return (actionsActive && p != null) ? p.allocateRootCauseId() : 0L;
    }

    public static void onBlockBreak(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onBlockBreak(level, pos, actorUuid, actorName, oldState, newState, rootCauseId);
        }
    }

    public static void onBlockPlace(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onBlockPlace(level, pos, actorUuid, actorName, oldState, newState, rootCauseId);
        }
    }

    public static void onBlockChange(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onBlockChange(level, pos, actorUuid, actorName, oldState, newState, rootCauseId);
        }
    }

    public static void onContainerTransfer(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int itemRegistryId,
        final int signedDelta,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onContainerTransfer(level, pos, actorUuid, actorName, itemRegistryId, signedDelta, rootCauseId);
        }
    }

    public static void onSignEdit(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState signState
    ) {
        onSignEdit(level, pos, actorUuid, actorName, signState, null);
    }

    public static void onSignEdit(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState signState,
        final @Nullable String signText
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onSignEdit(level, pos, actorUuid, actorName, signState, signText);
        }
    }

    public static void onRegionChunkSaved(
        final String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onRegionChunkSaved(worldId, chunkX, chunkZ);
        }
    }

    public static boolean tryHandleInspectWandClick(
        final ServerPlayer player,
        final ServerLevel level,
        final BlockPos pos
    ) {
        if (!actionsActive) {
            return false;
        }
        final Provider p = provider;
        return p != null && p.hasAnyInspectWandActive() && p.tryHandleInspectWandClick(player, level, pos);
    }

    public static void onPlayerDataSaved(final UUID playerId, final byte[] compressedNbt) {
        if (!snapshotsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onPlayerDataSaved(playerId, compressedNbt);
        }
    }

    public static void onChat(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String message
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onChat(level, pos, actorUuid, actorName, message);
        }
    }

    public static void onCommand(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String commandLine
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onCommand(level, pos, actorUuid, actorName, commandLine);
        }
    }

    public static void onEntityKill(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onEntityKill(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId);
        }
    }

    public static void onHangingPlace(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onHangingPlace(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId);
        }
    }

    public static void onHangingBreak(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onHangingBreak(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId);
        }
    }

    public static void onPlayerDisconnect(final UUID playerId) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerDisconnect(playerId);
        }
    }

    public static void onMcaChunkWritten(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final byte[] uncompressedChunkNbt
    ) {
        if (!snapshotsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onMcaChunkWritten(worldId, chunkX, chunkZ, uncompressedChunkNbt);
        }
    }
}
