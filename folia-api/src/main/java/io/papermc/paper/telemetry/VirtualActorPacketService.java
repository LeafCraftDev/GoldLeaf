package io.papermc.paper.telemetry;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Minimal Layer 1 viewer-scoped packet-only virtual actor service operating strictly within the
 * reserved disjoint virtual entity ID range {@code [0x7000_0000, 0x7FFF_FFFE]}
 * ({@code goldleaf-ADR-057} {@code LCTK-07}).
 *
 * <p>Allows external replay, forensic, preview, and NPC plugins to spawn, move, pose, animate,
 * lock POV camera onto, and despawn viewer-only virtual player actors without NMS reflection or
 * third-party packet injectors while never mutating real world or entity state.</p>
 */
public interface VirtualActorPacketService {

    /** Inclusive lower bound of reserved disjoint virtual entity IDs. */
    int VIRTUAL_ENTITY_ID_MIN = 0x7000_0000;

    /** Inclusive upper bound of reserved disjoint virtual entity IDs. */
    int VIRTUAL_ENTITY_ID_MAX = 0x7FFF_FFFE;

    /** Pose flag indicating the virtual actor is sneaking/crouching. */
    int POSE_FLAG_SNEAKING = 1 << 0;

    /** Pose flag indicating the virtual actor is sprinting. */
    int POSE_FLAG_SPRINTING = 1 << 1;

    /** Pose flag indicating the virtual actor is swimming. */
    int POSE_FLAG_SWIMMING = 1 << 2;

    /** Pose flag indicating the virtual actor has the glowing outline effect. */
    int POSE_FLAG_GLOWING = 1 << 3;

    /** Pose flag indicating the virtual actor is elytra fall-flying. */
    int POSE_FLAG_FALL_FLYING = 1 << 4;

    /** Supported clientbound animation actions for virtual actors. */
    enum AnimationAction {
        /** Main-hand arm swing animation. */
        SWING_MAIN_HAND(0),
        /** Off-hand arm swing animation. */
        SWING_OFF_HAND(3),
        /** Melee critical-hit particle burst. */
        CRITICAL_HIT(4),
        /** Enchanted/magic critical-hit particle burst. */
        MAGIC_CRITICAL_HIT(5);

        private final int protocolActionId;

        AnimationAction(final int protocolActionId) {
            this.protocolActionId = protocolActionId;
        }

        /**
         * Returns the Minecraft protocol action identifier.
         *
         * @return protocol animation ID
         */
        public int protocolActionId() {
            return this.protocolActionId;
        }
    }

    /**
     * Profile metadata for a viewer-only virtual player actor.
     *
     * @param profileUuid      synthetic or recorded player UUID for the virtual actor
     * @param displayName      short display name (1..16 characters)
     * @param textureValue     optional base64 Mojang textures property value
     * @param textureSignature optional Mojang textures property signature
     */
    record VirtualPlayerProfile(
        UUID profileUuid,
        String displayName,
        @Nullable String textureValue,
        @Nullable String textureSignature
    ) {
        /**
         * Validates required fields and truncates blank/overlong display names safely.
         *
         * @param profileUuid      synthetic or recorded player UUID for the virtual actor
         * @param displayName      short display name (1..16 characters)
         * @param textureValue     optional base64 Mojang textures property value
         * @param textureSignature optional Mojang textures property signature
         */
        public VirtualPlayerProfile {
            Objects.requireNonNull(profileUuid, "profileUuid");
            final String clean = displayName == null || displayName.isBlank() ? "ReplayActor" : displayName.trim();
            displayName = clean.length() > 16 ? clean.substring(0, 16) : clean;
        }
    }

    /**
     * Returns whether {@code entityId} lies inside the reserved virtual entity ID range
     * {@code [0x7000_0000, 0x7FFF_FFFE]}.
     *
     * @param entityId candidate entity ID
     * @return {@code true} if inside the reserved disjoint virtual range
     */
    static boolean isReservedVirtualEntityId(final int entityId) {
        return entityId >= VIRTUAL_ENTITY_ID_MIN && entityId <= VIRTUAL_ENTITY_ID_MAX;
    }

    /**
     * Spawns a viewer-only virtual player actor at {@code (x, y, z, yaw, pitch, headYaw)}.
     *
     * @param viewerUuid      online spectator/moderator player UUID
     * @param virtualEntityId reserved virtual entity ID in {@code [0x7000_0000, 0x7FFF_FFFE]}
     * @param profile         virtual player profile metadata
     * @param x               world X coordinate
     * @param y               world Y coordinate
     * @param z               world Z coordinate
     * @param yaw             body yaw in degrees
     * @param pitch           head pitch in degrees
     * @param headYaw         head yaw in degrees
     * @return {@code true} if packets were dispatched to an active viewer
     */
    boolean spawnVirtualPlayer(
        UUID viewerUuid,
        int virtualEntityId,
        VirtualPlayerProfile profile,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        float headYaw
    );

    /**
     * Spawns a viewer-only non-player virtual entity (mob, projectile, vehicle) at
     * {@code (x, y, z, yaw, pitch, headYaw)} strictly inside {@code [0x7000_0000, 0x7FFF_FFFE]}.
     *
     * @param viewerUuid      online spectator/moderator player UUID
     * @param virtualEntityId reserved virtual entity ID in {@code [0x7000_0000, 0x7FFF_FFFE]}
     * @param entityUuid      synthetic or recorded entity UUID
     * @param entityType      Bukkit entity type (non-{@code PLAYER})
     * @param x               world X coordinate
     * @param y               world Y coordinate
     * @param z               world Z coordinate
     * @param yaw             body yaw in degrees
     * @param pitch           head pitch in degrees
     * @param headYaw         head yaw in degrees
     * @return {@code true} if the spawn packet was dispatched to an active viewer
     */
    default boolean spawnVirtualEntity(
        final UUID viewerUuid,
        final int virtualEntityId,
        final UUID entityUuid,
        final EntityType entityType,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final float headYaw
    ) {
        return false;
    }

    /**
     * Plays a clientbound hurt red-flash animation on a virtual actor for {@code viewerUuid}.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @param hurtYaw         horizontal knockback/hurt direction yaw in degrees
     * @return {@code true} if the hurt animation packet was dispatched
     */
    default boolean hurtAnimation(final UUID viewerUuid, final int virtualEntityId, final float hurtYaw) {
        return false;
    }

    /**
     * Updates visible held-item and armor equipment slots on a virtual actor for {@code viewerUuid}.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @param equipment       non-empty mapping of equipment slots to Bukkit item stacks ({@code null} clears slot)
     * @return {@code true} if the equipment packet was dispatched
     */
    default boolean setEquipment(
        final UUID viewerUuid,
        final int virtualEntityId,
        final Map<EquipmentSlot, @Nullable ItemStack> equipment
    ) {
        return false;
    }

    /**
     * Updates visible held-item and armor equipment slots using plain {@link Material} items
     * without requiring full item metadata construction.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @param equipment       non-empty mapping of equipment slots to materials ({@code null} or {@code AIR} clears slot)
     * @return {@code true} if the equipment packet was dispatched
     */
    default boolean setEquipmentMaterials(
        final UUID viewerUuid,
        final int virtualEntityId,
        final Map<EquipmentSlot, @Nullable Material> equipment
    ) {
        return false;
    }

    /**
     * Updates position, body rotation, and head yaw of a spawned virtual actor for {@code viewerUuid}.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @param x               world X coordinate
     * @param y               world Y coordinate
     * @param z               world Z coordinate
     * @param yaw             body yaw in degrees
     * @param pitch           head pitch in degrees
     * @param headYaw         head yaw in degrees
     * @param onGround        whether the virtual actor is on ground
     * @return {@code true} if packets were dispatched
     */
    boolean moveAndLook(
        UUID viewerUuid,
        int virtualEntityId,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        float headYaw,
        boolean onGround
    );

    /**
     * Updates synched entity pose and shared flags (sneak, sprint, swim, glowing, elytra glide)
     * on a virtual actor for {@code viewerUuid}.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @param poseFlags       bitmask of {@code POSE_FLAG_*} constants
     * @return {@code true} if packets were dispatched
     */
    boolean setPoseFlags(UUID viewerUuid, int virtualEntityId, int poseFlags);

    /**
     * Plays a clientbound animation (swing, crit, magic crit) on a virtual actor for {@code viewerUuid}.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @param action          animation action to play
     * @return {@code true} if packets were dispatched
     */
    boolean animate(UUID viewerUuid, int virtualEntityId, AnimationAction action);

    /**
     * Locks {@code viewerUuid}'s POV camera onto {@code virtualEntityId}.
     *
     * @param viewerUuid      online viewer UUID
     * @param virtualEntityId reserved virtual entity ID
     * @return {@code true} if the camera packet was dispatched
     */
    boolean setCameraTarget(UUID viewerUuid, int virtualEntityId);

    /**
     * Resets {@code viewerUuid}'s POV camera back to the viewer's own player entity.
     *
     * @param viewerUuid online viewer UUID
     * @return {@code true} if the camera reset packet was dispatched
     */
    boolean resetCamera(UUID viewerUuid);

    /**
     * Despawns one or more virtual actors and cleans up their unlisted player-info profiles for
     * {@code viewerUuid}.
     *
     * @param viewerUuid       online viewer UUID
     * @param virtualEntityIds reserved virtual entity IDs to despawn
     * @return number of tracked virtual actors removed for {@code viewerUuid}
     */
    int despawnVirtualActors(UUID viewerUuid, int... virtualEntityIds);

    /**
     * Resets camera and despawns every virtual actor currently tracked for {@code viewerUuid}.
     *
     * @param viewerUuid online viewer UUID
     * @return number of tracked virtual actors removed
     */
    int despawnAllForViewer(UUID viewerUuid);

    /** Global service holder populated by server bootstrap. */
    final class Holder {
        private static volatile @Nullable VirtualActorPacketService instance;

        private Holder() {
        }
    }

    /**
     * Returns the registered {@link VirtualActorPacketService}, or {@code null} if unavailable.
     *
     * @return registered service instance, or {@code null}
     */
    static @Nullable VirtualActorPacketService get() {
        return Holder.instance;
    }

    /**
     * Registers or clears the global {@link VirtualActorPacketService} instance.
     *
     * @param service service instance, or {@code null} to clear
     */
    static void register(final @Nullable VirtualActorPacketService service) {
        Holder.instance = service;
    }
}
