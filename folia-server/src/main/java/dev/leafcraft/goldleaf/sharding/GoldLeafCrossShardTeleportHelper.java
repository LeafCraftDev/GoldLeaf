package dev.leafcraft.goldleaf.sharding;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 upfront cross-shard player and mounted-vehicle teleport interceptor for
 * {@code Entity#teleportAsync}.
 *
 * <p>Short-circuits explicit teleports targeting remotely leased {@link RegionShardFence} sections
 * or placement-policy pre-routed unleased regions ({@link RegionMigrationHook#resolvePreRoutedRemoteShard})
 * before the source shard loads destination chunks ({@code S-005}), closes open non-inventory
 * containers ({@code S-002}), bakes destination coordinates, orientation, velocity, dimension
 * metadata, and {@code RootVehicle} transform into the inline {@code 0x15}
 * {@link PlayerStateDictionaryCodec} snapshot, and emits {@code 0x14} directly while bypassing
 * border-hysteresis deadband checks so teleports landing inside the 32-block seam margin hand off
 * immediately.</p>
 *
 * @governedBy goldleaf-ADR-034, goldleaf-ADR-036
 * @trace REQ-GL-SHARD-002
 */
public final class GoldLeafCrossShardTeleportHelper {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafCrossShardTeleportHelper.class);
    private static final int MAX_PASSENGER_BAKE_DEPTH = 16;

    /** Snapshot boolean tag indicating destination shard must emit an explicit client teleport packet. */
    public static final String NBT_EXPLICIT_TELEPORT = "GoldLeafExplicitTeleport";
    /** Snapshot integer tag preserving client self-{@code entityId} across seamless shard swaps. */
    public static final String NBT_CLIENT_ENTITY_ID = "GoldLeafClientEntityId";
    public static final String NBT_SPRINTING = "GoldLeafSprinting";
    public static final String NBT_SHIFT_KEY_DOWN = "GoldLeafShiftKeyDown";
    public static final String NBT_SWIMMING = "GoldLeafSwimming";
    public static final String NBT_FALL_FLYING = "GoldLeafFallFlying";

    /**
     * Outcome of attempting to intercept an {@code Entity#teleportAsync} call on the source shard.
     */
    public enum InterceptOutcome {
        /** Destination is not an eligible remote-leased or pre-routed section; continue normal Folia teleport. */
        NOT_REMOTE_LEASED,
        /** Upfront {@code 0x15}/{@code 0x14} handoff emitted; caller returns {@code true} without local chunk loads. */
        HANDED_OFF,
        /** Player already has an outbound handoff in flight; caller fails closed returning {@code false}. */
        REJECTED_IN_FLIGHT
    }

    private GoldLeafCrossShardTeleportHelper() {
    }

    /**
     * Resolves the remote owning shard ID if the teleport is eligible for upfront cross-shard
     * interception (either via an active remote {@link RegionShardFence} lease or via
     * {@link RegionMigrationHook#resolvePreRoutedRemoteShard} for an unleased region), or
     * {@code null} when normal local/Folia teleport handling should proceed.
     */
    static @Nullable String resolveRemoteTargetShard(
        final @Nullable RegionShardFence shardFence,
        final @Nullable RegionMigrationHook migrationHook,
        final @Nullable ServerLevel destination,
        final @Nullable UUID playerId,
        final int destChunkX,
        final int destChunkZ,
        final int regionShift,
        final boolean isShardReplica,
        final boolean isVehicle,
        final boolean isPassenger,
        final boolean isSilentHaloTransfer
    ) {
        if (shardFence == null || isShardReplica || isVehicle || isPassenger || isSilentHaloTransfer) {
            return null;
        }
        if (migrationHook != null && playerId != null) {
            final RegionMigrationHook.TeleportRouteOverride override =
                migrationHook.resolveCrowdOffloadTeleportTarget(destination, playerId, destChunkX, destChunkZ);
            if (override != null) {
                if (override.decision() == RegionMigrationHook.TeleportRouteDecision.KEEP_LOCAL) {
                    return null;
                }
                if (override.decision() == RegionMigrationHook.TeleportRouteDecision.ROUTE_REMOTE) {
                    return override.targetShardId();
                }
            }
        }
        final int sectionX = destChunkX >> regionShift;
        final int sectionZ = destChunkZ >> regionShift;
        if (shardFence.isRemoteLeasedSection(destination, sectionX, sectionZ)) {
            final String targetShard = shardFence.resolveRemoteShardId(destination, sectionX, sectionZ);
            return (targetShard == null || targetShard.isBlank()) ? null : targetShard;
        }
        if (migrationHook != null && playerId != null) {
            final String preRouted = migrationHook.resolvePreRoutedRemoteShard(
                destination,
                playerId,
                destChunkX,
                destChunkZ
            );
            return (preRouted == null || preRouted.isBlank()) ? null : preRouted;
        }
        return null;
    }

    /**
     * Resolves the eligible {@link ServerPlayer} carried by {@code root}: either an unmounted,
     * non-replica {@link ServerPlayer}, or the unique {@link ServerPlayer} passenger of a
     * persistent root vehicle tree when {@code TELEPORT_FLAG_TELEPORT_PASSENGERS} is set
     * (matching {@code ServerPlayer#saveParentVehicle} and {@code PlayerList#remove} invariants).
     */
    static @Nullable ServerPlayer resolveEligibleTeleportPlayer(final Entity root, final long teleportFlags) {
        if (root instanceof ServerPlayer player) {
            return (!player.isShardReplica && !player.isVehicle() && !player.isPassenger()) ? player : null;
        }
        if ((teleportFlags & Entity.TELEPORT_FLAG_TELEPORT_PASSENGERS) == 0L
            || root.isPassenger()
            || root.isRemoved()
            || !root.hasExactlyOnePlayerPassenger()) {
            return null;
        }
        ServerPlayer foundPlayer = null;
        for (final Entity passenger : root.getIndirectPassengers()) {
            if (passenger instanceof ServerPlayer sp) {
                if (foundPlayer != null || sp.isShardReplica) {
                    return null;
                }
                foundPlayer = sp;
            }
        }
        if (foundPlayer == null || foundPlayer.getVehicle() == null) {
            return null;
        }
        for (Entity mount = foundPlayer.getVehicle(); mount != null; mount = mount.getVehicle()) {
            if (!mount.persist || mount.isRemoved()) {
                return null;
            }
        }
        return foundPlayer;
    }

    /**
     * Overwrites destination transform, world/dimension metadata, client entity ID, pose flags,
     * {@code RootVehicle} entity transform (when mounted), and {@link #NBT_EXPLICIT_TELEPORT}
     * inside a captured player snapshot while preserving inventory, health, XP, advancements, and
     * plugin contributions.
     */
    public static void bakeDestinationIntoSnapshot(
        final CompoundTag snapshotTag,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final double vx,
        final double vy,
        final double vz,
        final String dimensionId,
        final @Nullable UUID worldUuid,
        final @Nullable String worldName,
        final int clientEntityId,
        final boolean sprinting,
        final boolean shiftKeyDown,
        final boolean swimming,
        final boolean fallFlying
    ) {
        Objects.requireNonNull(snapshotTag, "snapshotTag");
        Objects.requireNonNull(dimensionId, "dimensionId");

        final float safeYaw = Float.isFinite(yaw) ? yaw : 0.0F;
        final float safePitch = Float.isFinite(pitch) ? pitch : 0.0F;
        final double safeVx = Double.isFinite(vx) ? vx : 0.0D;
        final double safeVy = Double.isFinite(vy) ? vy : 0.0D;
        final double safeVz = Double.isFinite(vz) ? vz : 0.0D;

        writePosAndMotion(snapshotTag, x, y, z, safeVx, safeVy, safeVz);

        final ListTag rotList = new ListTag();
        rotList.add(FloatTag.valueOf(safeYaw));
        rotList.add(FloatTag.valueOf(safePitch));
        snapshotTag.put("Rotation", rotList);

        snapshotTag.putString("Dimension", dimensionId);
        if (worldUuid != null) {
            snapshotTag.putLong("WorldUUIDMost", worldUuid.getMostSignificantBits());
            snapshotTag.putLong("WorldUUIDLeast", worldUuid.getLeastSignificantBits());
        }
        if (worldName != null && !worldName.isBlank()) {
            snapshotTag.putString("world", worldName);
        }
        if (clientEntityId > 0) {
            snapshotTag.putInt(NBT_CLIENT_ENTITY_ID, clientEntityId);
        }
        if (sprinting) {
            snapshotTag.putBoolean(NBT_SPRINTING, true);
        } else {
            snapshotTag.remove(NBT_SPRINTING);
        }
        if (shiftKeyDown) {
            snapshotTag.putBoolean(NBT_SHIFT_KEY_DOWN, true);
        } else {
            snapshotTag.remove(NBT_SHIFT_KEY_DOWN);
        }
        if (swimming) {
            snapshotTag.putBoolean(NBT_SWIMMING, true);
        } else {
            snapshotTag.remove(NBT_SWIMMING);
        }
        if (fallFlying) {
            snapshotTag.putBoolean(NBT_FALL_FLYING, true);
        } else {
            snapshotTag.remove(NBT_FALL_FLYING);
        }
        bakeRootVehicleTransform(snapshotTag, x, y, z, safeVx, safeVy, safeVz);
        snapshotTag.putBoolean(NBT_EXPLICIT_TELEPORT, true);
    }

    /**
     * Recursively rewrites {@code Pos} and {@code Motion} on {@code RootVehicle.Entity} and any
     * nested {@code Passengers} inside a {@code 0x15} player snapshot so mounted vehicles spawn at
     * the exact destination coordinates on the target shard (even for short cross-seam teleports).
     *
     * @return {@code true} if a {@code RootVehicle.Entity} tag was present and updated
     */
    static boolean bakeRootVehicleTransform(
        final CompoundTag snapshotTag,
        final double x,
        final double y,
        final double z,
        final double vx,
        final double vy,
        final double vz
    ) {
        final Optional<CompoundTag> rootVehicle = snapshotTag.getCompound("RootVehicle");
        if (rootVehicle.isEmpty()) {
            return false;
        }
        final Optional<CompoundTag> entityTag = rootVehicle.get().getCompound("Entity");
        if (entityTag.isEmpty()) {
            return false;
        }
        rewriteEntityTreePosAndMotion(entityTag.get(), x, y, z, vx, vy, vz, 0);
        return true;
    }

    private static void rewriteEntityTreePosAndMotion(
        final CompoundTag entityTag,
        final double x,
        final double y,
        final double z,
        final double vx,
        final double vy,
        final double vz,
        final int depth
    ) {
        if (depth >= MAX_PASSENGER_BAKE_DEPTH) {
            return;
        }
        writePosAndMotion(entityTag, x, y, z, vx, vy, vz);
        final Optional<ListTag> passengers = entityTag.getList("Passengers");
        if (passengers.isPresent()) {
            for (final Tag element : passengers.get()) {
                if (element instanceof CompoundTag child) {
                    rewriteEntityTreePosAndMotion(child, x, y, z, vx, vy, vz, depth + 1);
                }
            }
        }
    }

    private static void writePosAndMotion(
        final CompoundTag target,
        final double x,
        final double y,
        final double z,
        final double vx,
        final double vy,
        final double vz
    ) {
        final ListTag posList = new ListTag();
        posList.add(DoubleTag.valueOf(x));
        posList.add(DoubleTag.valueOf(y));
        posList.add(DoubleTag.valueOf(z));
        target.put("Pos", posList);

        final ListTag motionList = new ListTag();
        motionList.add(DoubleTag.valueOf(vx));
        motionList.add(DoubleTag.valueOf(vy));
        motionList.add(DoubleTag.valueOf(vz));
        target.put("Motion", motionList);
    }

    /**
     * Executes the fail-closed upfront handoff sequence: in-flight check, container close
     * ({@code S-002}), inline {@code 0x15} snapshot delivery, {@code 0x14} proxy switch request
     * bypassing border deadband hysteresis, and caller callback completion.
     */
    static InterceptOutcome executeUpfrontHandoff(
        final @Nullable ServerLevel destination,
        final UUID playerId,
        final String targetShardId,
        final int destChunkX,
        final int destChunkZ,
        final RegionMigrationHook migrationHook,
        final Runnable closeContainerAction,
        final Supplier<@Nullable CompoundTag> snapshotSupplier,
        final Runnable onHandoffAccepted
    ) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(targetShardId, "targetShardId");
        Objects.requireNonNull(migrationHook, "migrationHook");
        Objects.requireNonNull(closeContainerAction, "closeContainerAction");
        Objects.requireNonNull(snapshotSupplier, "snapshotSupplier");
        Objects.requireNonNull(onHandoffAccepted, "onHandoffAccepted");

        if (migrationHook.isPlayerHandoffInFlight(playerId)) {
            return InterceptOutcome.REJECTED_IN_FLIGHT;
        }

        closeContainerAction.run();

        if (migrationHook.wantsInlinePlayerStateSnapshot(playerId)) {
            try {
                final CompoundTag snapshotTag = snapshotSupplier.get();
                if (snapshotTag != null) {
                    final byte[] encoded = PlayerStateDictionaryCodec.encode(snapshotTag);
                    migrationHook.onPlayerStateSnapshotReady(destination, playerId, targetShardId, encoded);
                }
            } catch (final Exception ex) {
                LOGGER.warn(
                    "[GoldLeaf-Shard S-004] Failed to capture upfront cross-shard teleport snapshot for {} -> {}",
                    playerId,
                    targetShardId,
                    ex
                );
            }
        }

        migrationHook.onProxyPlayerSwitchRequest(destination, playerId, targetShardId, destChunkX, destChunkZ);
        onHandoffAccepted.run();
        return InterceptOutcome.HANDED_OFF;
    }

    /**
     * Intercepts {@code Entity#teleportAsync} for an unmounted {@link ServerPlayer} or a
     * persistent single-player root vehicle tree targeting a remotely leased or placement-policy
     * pre-routed section on another shard. Must be invoked on {@code root}'s owning region tick
     * thread ({@code F-001}).
     */
    public static InterceptOutcome tryInterceptTeleportAsync(
        final Entity root,
        final ServerLevel destination,
        final Vec3 pos,
        final @Nullable Float yaw,
        final @Nullable Float pitch,
        final @Nullable Vec3 velocity,
        final long teleportFlags,
        final @Nullable Consumer<Entity> teleportComplete
    ) {
        TickThread.ensureTickThread(root, "Cannot intercept cross-shard teleport off region thread");

        final ServerPlayer player = resolveEligibleTeleportPlayer(root, teleportFlags);
        if (player == null) {
            return InterceptOutcome.NOT_REMOTE_LEASED;
        }
        final RegionMigrationHook migrationHook = RegionMigrationHook.get();
        if (migrationHook == null) {
            return InterceptOutcome.NOT_REMOTE_LEASED;
        }

        final int destChunkX = CoordinateUtils.getChunkX(pos);
        final int destChunkZ = CoordinateUtils.getChunkZ(pos);
        final int rawShift = TickRegions.getRegionChunkShift();
        final int regionShift = rawShift >= 31 ? 4 : rawShift;
        final String targetShard = resolveRemoteTargetShard(
            RegionShardFence.get(),
            migrationHook,
            destination,
            player.getUUID(),
            destChunkX,
            destChunkZ,
            regionShift,
            player.isShardReplica,
            false,
            false,
            (teleportFlags & Entity.TELEPORT_FLAG_SILENT_HALO_TRANSFER) != 0L
        );
        if (targetShard == null) {
            return InterceptOutcome.NOT_REMOTE_LEASED;
        }

        final float effectiveYaw = yaw != null ? yaw : player.getYRot();
        final float effectivePitch = pitch != null ? pitch : player.getXRot();
        final Vec3 effectiveVelocity = velocity != null ? velocity : root.getDeltaMovement();
        final String dimensionId = destination.dimension().identifier().toString();
        final UUID worldUuid = destination.getWorld().getUID();
        final String worldName = destination.getWorld().getName();

        return executeUpfrontHandoff(
            destination,
            player.getUUID(),
            targetShard,
            destChunkX,
            destChunkZ,
            migrationHook,
            () -> {
                if (player.containerMenu != player.inventoryMenu) {
                    player.closeContainer(InventoryCloseEvent.Reason.TELEPORT);
                }
            },
            () -> {
                try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
                    final TagValueOutput output = TagValueOutput.createWithContext(reporter, player.registryAccess());
                    player.saveWithoutId(output);
                    final CompoundTag snapshotTag = output.buildResult();
                    bakeDestinationIntoSnapshot(
                        snapshotTag,
                        pos.x,
                        pos.y,
                        pos.z,
                        effectiveYaw,
                        effectivePitch,
                        effectiveVelocity.x,
                        effectiveVelocity.y,
                        effectiveVelocity.z,
                        dimensionId,
                        worldUuid,
                        worldName,
                        player.getId(),
                        player.isSprinting(),
                        player.isShiftKeyDown(),
                        player.isSwimming(),
                        player.isFallFlying()
                    );
                    GoldLeafShardStateService.global().capturePlayerContributions(player, targetShard, snapshotTag);
                    return snapshotTag;
                }
            },
            () -> {
                if (teleportComplete != null) {
                    teleportComplete.accept(root);
                }
            }
        );
    }
}
