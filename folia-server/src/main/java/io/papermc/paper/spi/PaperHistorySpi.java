package io.papermc.paper.spi;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

        default void onBlockBreak(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState oldState,
            final BlockState newState,
            final long rootCauseId,
            final byte @Nullable [] blockEntityNbt
        ) {
            this.onBlockBreak(level, pos, actorUuid, actorName, oldState, newState, rootCauseId);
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

        default void onBlockPlace(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState oldState,
            final BlockState newState,
            final long rootCauseId,
            final byte @Nullable [] blockEntityNbt
        ) {
            this.onBlockPlace(level, pos, actorUuid, actorName, oldState, newState, rootCauseId);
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

        default void onBlockChange(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final BlockState oldState,
            final BlockState newState,
            final long rootCauseId,
            final byte @Nullable [] blockEntityNbt
        ) {
            this.onBlockChange(level, pos, actorUuid, actorName, oldState, newState, rootCauseId);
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

        default void onContainerTransfer(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final int itemRegistryId,
            final int signedDelta,
            final long rootCauseId,
            final byte @Nullable [] itemComponentNbt
        ) {
            this.onContainerTransfer(level, pos, actorUuid, actorName, itemRegistryId, signedDelta, rootCauseId);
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

        default void onEntityKill(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String entityTypeKey,
            final long rootCauseId,
            final byte @Nullable [] entityNbt
        ) {
            this.onEntityKill(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId);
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

        default void onHangingPlace(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String entityTypeKey,
            final long rootCauseId,
            final byte @Nullable [] entityNbt
        ) {
            this.onHangingPlace(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId);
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

        default void onHangingBreak(
            final ServerLevel level,
            final BlockPos pos,
            final @Nullable UUID actorUuid,
            final String actorName,
            final String entityTypeKey,
            final long rootCauseId,
            final byte @Nullable [] entityNbt
        ) {
            this.onHangingBreak(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId);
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

        default void onPlayerAuxDataSaved(final UUID playerId, final String relativePath, final byte[] data) {
        }
    }

    public static final int MAX_CONTAINER_ITEM_META_BYTES = 65_536;
    public static final int MAX_HISTORY_NBT_BYTES = 65_536;

    private static final Logger LOGGER = LoggerFactory.getLogger(PaperHistorySpi.class);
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

    /**
     * Serializes full {@link BlockEntity} NBT prior to block destruction ({@code goldleaf-ADR-055}).
     * Returns {@code null} with zero allocation whenever {@code oldState} has no block entity.
     *
     * @param level    owning server level
     * @param pos      block position
     * @param oldState previous block state
     * @return raw Mojang NBT compound bytes, or {@code null}
     */
    public static byte @Nullable [] encodeBlockEntity(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable BlockState oldState
    ) {
        if (!actionsActive || oldState == null || !oldState.hasBlockEntity()) {
            return null;
        }
        final BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            return null;
        }
        try {
            final CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                NbtIo.write(tag, dos);
            }
            final byte[] bytes = baos.toByteArray();
            if (bytes.length > MAX_HISTORY_NBT_BYTES) {
                LOGGER.warn(
                    "[PaperHistorySpi S-004] Dropping oversized BlockEntity NBT ({} B > {} B) at {}",
                    bytes.length, MAX_HISTORY_NBT_BYTES, pos
                );
                return null;
            }
            return bytes;
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[PaperHistorySpi S-004] Failed serializing BlockEntity NBT at {}", pos, ex);
            return null;
        }
    }

    /**
     * Classifies whether {@code entity} belongs to Tier 1 (full lossless NBT capture) versus Tier 2
     * (unnamed generic mob/farm animal eligible for proximal octant collapsing).
     *
     * @param entity entity being captured
     * @return {@code true} if full entity NBT should be serialized
     */
    public static boolean isHighValueRollbackEntity(final @Nullable Entity entity) {
        if (entity == null || entity instanceof ServerPlayer) {
            return false;
        }
        if (entity.hasCustomName()
            || entity instanceof HangingEntity
            || entity instanceof ArmorStand
            || entity instanceof Container
            || entity instanceof ContainerEntity
            || entity instanceof AbstractVillager
            || entity instanceof AbstractHorse
            || entity instanceof Allay) {
            return true;
        }
        if (entity instanceof TamableAnimal ta && ta.isTame()) {
            return true;
        }
        if (entity instanceof Mob mob && mob.isPersistenceRequired()) {
            return true;
        }
        if (entity instanceof LivingEntity living) {
            for (final EquipmentSlot slot : EquipmentSlot.values()) {
                final ItemStack st = living.getItemBySlot(slot);
                if (!st.isEmpty() && !st.getComponentsPatch().isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Serializes a Tier 1 entity (preserving {@code Pos}, {@code Motion} velocity, {@code Rotation},
     * {@code Passengers}, container {@code Items}, villager trades, owner, custom name, and pose)
     * into raw Mojang binary NBT bytes, or returns {@code null} with zero allocation for Tier 2
     * unnamed generic mobs.
     *
     * @param entity entity to serialize
     * @return raw Mojang NBT compound bytes, or {@code null}
     */
    public static byte @Nullable [] encodeEntityForRollback(final @Nullable Entity entity) {
        if (!actionsActive || entity == null || !isHighValueRollbackEntity(entity)) {
            return null;
        }
        try {
            final TagValueOutput output = TagValueOutput.createWithContext(
                ProblemReporter.DISCARDING, entity.registryAccess()
            );
            if (!entity.saveAsPassenger(output, true, false, true)) {
                return null;
            }
            final CompoundTag tag = output.buildResult();
            if (entity instanceof LivingEntity living) {
                tag.putFloat("Health", living.getMaxHealth());
                tag.putShort("DeathTime", (short) 0);
                tag.putShort("HurtTime", (short) 0);
            }
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                NbtIo.write(tag, dos);
            }
            final byte[] bytes = baos.toByteArray();
            if (bytes.length > MAX_HISTORY_NBT_BYTES) {
                LOGGER.warn(
                    "[PaperHistorySpi S-004] Dropping oversized entity NBT ({} B > {} B) for {}",
                    bytes.length, MAX_HISTORY_NBT_BYTES, BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType())
                );
                return null;
            }
            return bytes;
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[PaperHistorySpi S-004] Failed serializing entity NBT for {}", entity.getType(), ex);
            return null;
        }
    }

    /**
     * Resolves the acting player's UUID from a {@link DamageSource}, or {@code null} for
     * non-player damage sources.
     *
     * @param source damage source
     * @return player UUID, or {@code null}
     */
    public static @Nullable UUID resolveDamageActorUuid(final @Nullable DamageSource source) {
        if (source == null) {
            return null;
        }
        final Entity attacker = source.getEntity();
        return attacker instanceof ServerPlayer sp ? sp.getUUID() : null;
    }

    /**
     * Resolves a human-readable actor name from a {@link DamageSource}.
     *
     * @param source damage source
     * @return player name or {@code #<entity_type>} / {@code #<damage_id>}
     */
    public static String resolveDamageActorName(final @Nullable DamageSource source) {
        if (source == null) {
            return "#environment";
        }
        final Entity attacker = source.getEntity();
        if (attacker instanceof ServerPlayer sp) {
            return sp.getScoreboardName();
        }
        if (attacker != null) {
            return "#" + BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()).getPath();
        }
        return "#" + source.getMsgId();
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
        onBlockBreak(level, pos, actorUuid, actorName, oldState, newState, rootCauseId, null);
    }

    public static void onBlockBreak(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId,
        final byte @Nullable [] blockEntityNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onBlockBreak(level, pos, actorUuid, actorName, oldState, newState, rootCauseId, blockEntityNbt);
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
        onBlockPlace(level, pos, actorUuid, actorName, oldState, newState, rootCauseId, null);
    }

    public static void onBlockPlace(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId,
        final byte @Nullable [] blockEntityNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onBlockPlace(level, pos, actorUuid, actorName, oldState, newState, rootCauseId, blockEntityNbt);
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
        onBlockChange(level, pos, actorUuid, actorName, oldState, newState, rootCauseId, null);
    }

    public static void onBlockChange(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final BlockState oldState,
        final BlockState newState,
        final long rootCauseId,
        final byte @Nullable [] blockEntityNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onBlockChange(level, pos, actorUuid, actorName, oldState, newState, rootCauseId, blockEntityNbt);
        }
    }

    /**
     * Serializes non-empty {@link DataComponentPatch} metadata for an {@link ItemStack} into raw
     * Mojang binary NBT bytes for container audit capture ({@code goldleaf-ADR-055}). Returns
     * {@code null} with zero allocation for empty or plain (no-component) stacks.
     *
     * @param level owning server level providing registry serialization context
     * @param stack item stack whose component patch should be encoded
     * @return raw Mojang NBT bytes for non-empty component patches, or {@code null}
     */
    public static byte @Nullable [] encodeItemComponents(final ServerLevel level, final @Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        final DataComponentPatch patch = stack.getComponentsPatch();
        if (patch.isEmpty()) {
            return null;
        }
        try {
            final Tag encoded = DataComponentPatch.CODEC.encodeStart(
                level.registryAccess().createSerializationContext(NbtOps.INSTANCE),
                patch
            ).resultOrPartial(err -> LOGGER.warn("[PaperHistorySpi S-004] Failed encoding item components: {}", err))
                .orElse(null);
            if (!(encoded instanceof CompoundTag compound) || compound.isEmpty()) {
                return null;
            }
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                NbtIo.write(compound, dos);
            }
            final byte[] bytes = baos.toByteArray();
            if (bytes.length > MAX_CONTAINER_ITEM_META_BYTES) {
                LOGGER.warn(
                    "[PaperHistorySpi S-004] Dropping oversized container item metadata ({} B > {} B)",
                    bytes.length, MAX_CONTAINER_ITEM_META_BYTES
                );
                return null;
            }
            return bytes;
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[PaperHistorySpi S-004] Failed serializing container item components", ex);
            return null;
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
        onContainerTransfer(level, pos, actorUuid, actorName, itemRegistryId, signedDelta, rootCauseId, null);
    }

    public static void onContainerTransfer(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final int itemRegistryId,
        final int signedDelta,
        final long rootCauseId,
        final byte @Nullable [] itemComponentNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onContainerTransfer(
                level, pos, actorUuid, actorName, itemRegistryId, signedDelta, rootCauseId, itemComponentNbt
            );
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

    public static void onPlayerAuxDataSaved(final UUID playerId, final String relativePath, final byte[] data) {
        if (!snapshotsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onPlayerAuxDataSaved(playerId, relativePath, data);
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
        onEntityKill(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId, null);
    }

    public static void onEntityKill(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId,
        final byte @Nullable [] entityNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onEntityKill(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId, entityNbt);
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
        onHangingPlace(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId, null);
    }

    public static void onHangingPlace(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId,
        final byte @Nullable [] entityNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onHangingPlace(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId, entityNbt);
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
        onHangingBreak(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId, null);
    }

    public static void onHangingBreak(
        final ServerLevel level,
        final BlockPos pos,
        final @Nullable UUID actorUuid,
        final String actorName,
        final String entityTypeKey,
        final long rootCauseId,
        final byte @Nullable [] entityNbt
    ) {
        if (!actionsActive) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onHangingBreak(level, pos, actorUuid, actorName, entityTypeKey, rootCauseId, entityNbt);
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
