package io.papermc.paper.threadedregions.spi;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate region lifecycle &amp; migration hook SPI for {@code TickRegions}.
 *
 * <p>Exposes region merge, split, inactivity, destruction, and cross-shard player handoff
 * notifications so external sharding or storage engines can flush region deltas and coordinate
 * proxy switching without patching Folia's core regionizer.</p>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-034
 */
public interface RegionMigrationHook {

    /**
     * Target world and chunk coordinates announced by a peer shard in an inbound {@code 0x14}
     * player handoff frame so {@code PrepareSpawnTask} spawns the incoming player in the intended
     * local section rather than stale {@code playerdata}.
     *
     * @param worldId      target world identifier
     * @param targetChunkX target chunk X coordinate
     * @param targetChunkZ target chunk Z coordinate
     */
    record PendingPlayerHandoff(String worldId, int targetChunkX, int targetChunkZ) {
        public PendingPlayerHandoff {
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    default void onPreMerge(final @Nullable ServerLevel world, final long fromRegionId, final long intoRegionId) {
    }

    default void onPreSplit(final @Nullable ServerLevel world, final long fromRegionId, final long[] intoRegionIds) {
    }

    default void onRegionInactive(final @Nullable ServerLevel world, final long regionId) {
    }

    default void onRegionDestroy(final @Nullable ServerLevel world, final long regionId) {
    }

    /**
     * Signals that a player is crossing into a remotely leased shard and requires proxy handoff
     * (e.g., PSBD Velocity proxy switching).
     *
     * @param world         source server level, if available
     * @param playerId      migrating player UUID
     * @param targetShardId destination shard identifier
     * @param targetChunkX  destination chunk X coordinate
     * @param targetChunkZ  destination chunk Z coordinate
     */
    default void onProxyPlayerSwitchRequest(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final String targetShardId,
        final int targetChunkX,
        final int targetChunkZ
    ) {
    }

    /**
     * Atomically consumes and returns any pending inbound cross-shard handoff target for
     * {@code playerId}, or {@code null} if none is pending or the entry has expired.
     *
     * @param playerId joining player UUID
     * @return pending handoff target coordinates, or {@code null}
     */
    default @Nullable PendingPlayerHandoff consumePendingPlayerHandoff(final UUID playerId) {
        return null;
    }

    /**
     * Returns {@code true} if the active migration hook wants {@code ServerPlayer} to serialize
     * an inline gzipped player NBT snapshot prior to {@link #onProxyPlayerSwitchRequest}
     * ({@code goldleaf-ADR-034}).
     *
     * @param playerId migrating player UUID
     * @return {@code true} if an inline player-state snapshot should be serialized
     */
    default boolean wantsInlinePlayerStateSnapshot(final UUID playerId) {
        return false;
    }

    /**
     * Delivers an inline gzipped player NBT snapshot captured immediately before cross-shard
     * handoff so inventory, health, XP, enderchest, and position transfer atomically to
     * {@code targetShardId} ({@code goldleaf-ADR-034}).
     *
     * @param world         source server level, if available
     * @param playerId      migrating player UUID
     * @param targetShardId destination shard identifier
     * @param compressedNbt serialized player NBT payload
     */
    default void onPlayerStateSnapshotReady(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final String targetShardId,
        final byte[] compressedNbt
    ) {
    }

    /**
     * Atomically consumes and returns any pending inbound gzipped player NBT snapshot for
     * {@code playerId}, or {@code null} if none is pending or expired ({@code goldleaf-ADR-034}).
     *
     * @param playerId joining player UUID
     * @return pending serialized player NBT payload, or {@code null}
     */
    default byte @Nullable [] consumePendingPlayerState(final UUID playerId) {
        return null;
    }

    /**
     * Atomically consumes and returns any unexpired client self-{@code entityId} propagated via
     * {@code goldleaf:proxy_tag} v2 for {@code playerId} (fallback when an abrupt backend
     * {@code SIGKILL} prevents a {@code 0x15} player-state snapshot from arriving;
     * {@code goldleaf-ADR-036}).
     *
     * @param playerId joining player UUID
     * @return positive preserved client {@code entityId}, or {@code -1} if none is pending/expired
     */
    default int consumePendingClientEntityId(final UUID playerId) {
        return -1;
    }

    /**
     * Non-destructive check indicating whether this shard currently holds an unexpired inbound
     * cross-shard handoff ({@code 0x14}), player-state snapshot ({@code 0x15}), or v2 proxy-tag
     * failover {@code entityId} for {@code playerId} ({@code goldleaf-ADR-034},
     * {@code goldleaf-ADR-036}).
     *
     * @param playerId joining player UUID
     * @return {@code true} if an unexpired cross-shard handoff is pending for {@code playerId}
     */
    default boolean hasPendingCrossShardHandoff(final UUID playerId) {
        return false;
    }

    /**
     * Returns {@code true} when this shard recently handed {@code playerId} off to a peer shard
     * and the origin disconnect path should suppress writing {@code playerdata}, {@code stats},
     * and {@code advancements} so it cannot overwrite newer destination-shard state on shared
     * storage ({@code goldleaf-ADR-034}, {@code S-004}).
     *
     * @param playerId disconnecting player UUID
     * @return {@code true} if disconnect disk saves should be suppressed
     */
    default boolean shouldSuppressDisconnectSave(final UUID playerId) {
        return false;
    }

    static @Nullable RegionMigrationHook get() {
        return Holder.current;
    }

    static void register(final @Nullable RegionMigrationHook hook) {
        Holder.current = hook;
    }

    static void resetDefault() {
        Holder.current = null;
    }

    final class Holder {
        private static volatile @Nullable RegionMigrationHook current;

        private Holder() {
        }
    }
}
