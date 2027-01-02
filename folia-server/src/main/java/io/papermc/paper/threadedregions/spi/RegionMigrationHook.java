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
     * Outcome of evaluating an active {@code 0x1E} Shared-World Crowd Offload roster for an
     * explicit player teleport destination ({@code goldleaf-ADR-036} §3.3.2).
     */
    enum TeleportRouteDecision {
        /** No active crowd-offload override applies; fall through to lease/pre-route lookup. */
        NONE,
        /** An active crowd-offload roster applies and the local shard retains the teleport. */
        KEEP_LOCAL,
        /** An active crowd-offload roster selected a specific remote shard identifier. */
        ROUTE_REMOTE
    }

    /**
     * Immutable routing override returned by {@link #resolveCrowdOffloadTeleportTarget}.
     *
     * @param decision      routing decision
     * @param targetShardId non-blank target shard ID iff {@code decision == ROUTE_REMOTE}
     */
    record TeleportRouteOverride(TeleportRouteDecision decision, @Nullable String targetShardId) {
        public static final TeleportRouteOverride NONE =
            new TeleportRouteOverride(TeleportRouteDecision.NONE, null);
        public static final TeleportRouteOverride KEEP_LOCAL =
            new TeleportRouteOverride(TeleportRouteDecision.KEEP_LOCAL, null);

        public TeleportRouteOverride {
            Objects.requireNonNull(decision, "decision");
            if (decision == TeleportRouteDecision.ROUTE_REMOTE) {
                if (targetShardId == null || targetShardId.isBlank()) {
                    throw new IllegalArgumentException("targetShardId must not be blank for ROUTE_REMOTE");
                }
            } else if (targetShardId != null) {
                throw new IllegalArgumentException("targetShardId must be null unless ROUTE_REMOTE");
            }
        }

        public static TeleportRouteOverride routeRemote(final String targetShardId) {
            Objects.requireNonNull(targetShardId, "targetShardId");
            return new TeleportRouteOverride(TeleportRouteDecision.ROUTE_REMOTE, targetShardId);
        }
    }

    /**
     * Resolves a {@code 0x1E} Shared-World Crowd Offload routing decision for an explicit player
     * teleport targeting {@code (destChunkX, destChunkZ)} ({@code goldleaf-ADR-036} §3.3.2,
     * {@code S-004}, {@code S-005}).
     *
     * <p>Evaluated prior to {@link RegionShardFence#isRemoteLeasedSection} so players hosted on an
     * active offload shard are not bounced back to an overloaded primary, and teleports into hot
     * sections (such as {@code /spawn}) fan out across the primary and active {@code 0x1E} offload
     * peers.</p>
     *
     * @param world      destination server level, if available
     * @param playerId   teleporting player UUID
     * @param destChunkX destination chunk X coordinate
     * @param destChunkZ destination chunk Z coordinate
     * @return crowd-offload routing override, or {@link TeleportRouteOverride#NONE}
     */
    default TeleportRouteOverride resolveCrowdOffloadTeleportTarget(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final int destChunkX,
        final int destChunkZ
    ) {
        return TeleportRouteOverride.NONE;
    }

    /**
     * Resolves a placement-policy-selected remote target shard for an explicit player teleport
     * targeting an <em>unleased</em> destination chunk {@code (destChunkX, destChunkZ)} so distant
     * teleports pre-route directly to the intended owning shard without loading or claiming the
     * region locally on the source shard ({@code goldleaf-ADR-036}, {@code S-005}).
     *
     * <p>Returns {@code null} if the section is already leased locally, no placement policy is
     * active, the local shard is the selected owner, or no healthy remote peer is available.</p>
     *
     * @param world      destination server level, if available
     * @param playerId   teleporting player UUID
     * @param destChunkX destination chunk X coordinate
     * @param destChunkZ destination chunk Z coordinate
     * @return remote target shard identifier, or {@code null} to keep local handling
     */
    default @Nullable String resolvePreRoutedRemoteShard(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final int destChunkX,
        final int destChunkZ
    ) {
        return null;
    }

    /**
     * Returns {@code true} when an outbound cross-shard handoff for {@code playerId} is already
     * in flight on this shard (within its handoff cooldown window) so duplicate teleport or border
     * triggers can fail closed without re-emitting conflicting handoffs ({@code goldleaf-ADR-034},
     * {@code S-004}).
     *
     * @param playerId player UUID to check
     * @return {@code true} if an outbound handoff is currently in flight
     */
    default boolean isPlayerHandoffInFlight(final UUID playerId) {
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
