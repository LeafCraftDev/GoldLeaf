package dev.leafcraft.goldleaf.telemetry;

import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import com.mojang.datafixers.util.Pair;
import io.netty.buffer.Unpooled;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.craftbukkit.CraftEquipmentSlot;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 stateless MC {@code 26.3+} packet emitter implementing {@link VirtualActorPacketService}
 * strictly inside the reserved disjoint virtual entity ID range
 * {@code [0x7000_0000, 0x7FFF_FFFE]} ({@code goldleaf-ADR-057} {@code LCTK-07},
 * {@code REQ-GL-STOR-012}).
 *
 * <p>Emits viewer-only virtual player packets with zero real world/entity mutation ({@code S-001}),
 * releases every temporary {@link FriendlyByteBuf} in {@code finally} ({@code S-002}), fails
 * closed on out-of-range virtual entity IDs or non-finite coordinates ({@code S-004}), and tracks
 * per-viewer spawned IDs for deterministic teardown on disconnect or shutdown ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-057
 * @governedBy goldleaf-ADR-056
 * @governedBy ADR-115
 * @trace REQ-GL-STOR-012
 * @trace S-001
 * @trace S-002
 * @trace S-004
 */
public final class GoldLeafVirtualActorPacketService implements VirtualActorPacketService {

    private static final EnumSet<ClientboundPlayerInfoUpdatePacket.Action> VIRTUAL_INFO_ACTIONS =
        EnumSet.of(
            ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED
        );

    private static final int SHARED_FLAGS_DATA_ID = 0;
    private static final int POSE_DATA_ID = 6;

    /** Abstraction over viewer packet delivery for deterministic headless unit tests. */
    public interface ViewerPacketTransport {
        /** Sends {@code packet} to {@code viewerUuid}, returning {@code false} if offline. */
        boolean send(UUID viewerUuid, Packet<?> packet);

        /** Returns the online viewer's real entity ID, or {@code -1} if offline. */
        int viewerEntityId(UUID viewerUuid);
    }

    private static final ViewerPacketTransport SERVER_TRANSPORT = new ViewerPacketTransport() {
        @Override
        @SuppressWarnings("java:S2583") // MinecraftServer.getServer() is null in headless unit tests
        public boolean send(final UUID viewerUuid, final Packet<?> packet) {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null) {
                return false;
            }
            final ServerPlayer player = server.getPlayerList().getPlayer(viewerUuid);
            if (player == null || player.connection == null) {
                return false;
            }
            player.connection.send(packet);
            return true;
        }

        @Override
        @SuppressWarnings("java:S2583")
        public int viewerEntityId(final UUID viewerUuid) {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null) {
                return -1;
            }
            final ServerPlayer player = server.getPlayerList().getPlayer(viewerUuid);
            return player == null ? -1 : player.getId();
        }
    };

    private static final GoldLeafVirtualActorPacketService GLOBAL =
        new GoldLeafVirtualActorPacketService(SERVER_TRANSPORT);

    /** Sentinel UUID marking a tracked non-player virtual entity with no tab-list profile entry. */
    private static final UUID NON_PLAYER_PROFILE_SENTINEL = new UUID(0L, 0L);

    private static final class ViewerState {
        final ConcurrentHashMap<Integer, UUID> entityIdToProfileUuid = new ConcurrentHashMap<>();
        volatile int activeCameraTargetId = -1;
    }

    private final ViewerPacketTransport transport;
    private final ConcurrentHashMap<UUID, ViewerState> viewers = new ConcurrentHashMap<>();

    public GoldLeafVirtualActorPacketService(final ViewerPacketTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    public static GoldLeafVirtualActorPacketService global() {
        return GLOBAL;
    }

    @Override
    public boolean spawnVirtualPlayer(
        final UUID viewerUuid,
        final int virtualEntityId,
        final VirtualPlayerProfile profile,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final float headYaw
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(profile, "profile");
        requireReservedEntityId(virtualEntityId);
        requireFinitePose(x, y, z, yaw, pitch, headYaw);

        final GameProfile gameProfile = buildGameProfile(profile);
        final ClientboundPlayerInfoUpdatePacket.Entry infoEntry =
            new ClientboundPlayerInfoUpdatePacket.Entry(
                profile.profileUuid(),
                gameProfile,
                false, // listed = false so replay ghosts never clutter the moderator's tab list
                0,
                GameType.SURVIVAL,
                null,
                true,
                0,
                null
            );
        final ClientboundPlayerInfoUpdatePacket infoPkt =
            new ClientboundPlayerInfoUpdatePacket(VIRTUAL_INFO_ACTIONS, infoEntry);
        final ClientboundAddEntityPacket addPkt =
            new ClientboundAddEntityPacket(
                virtualEntityId,
                profile.profileUuid(),
                x,
                y,
                z,
                pitch,
                yaw,
                EntityTypes.PLAYER,
                0,
                Vec3.ZERO,
                headYaw
            );
        if (!this.transport.send(viewerUuid, infoPkt)) {
            return false;
        }
        if (!this.transport.send(viewerUuid, addPkt)) {
            return false;
        }
        final ViewerState state = this.viewers.computeIfAbsent(viewerUuid, ignored -> new ViewerState());
        state.entityIdToProfileUuid.put(virtualEntityId, profile.profileUuid());
        return true;
    }

    @Override
    public boolean spawnVirtualEntity(
        final UUID viewerUuid,
        final int virtualEntityId,
        final UUID entityUuid,
        final org.bukkit.entity.EntityType entityType,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final float headYaw
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(entityUuid, "entityUuid");
        Objects.requireNonNull(entityType, "entityType");
        requireReservedEntityId(virtualEntityId);
        requireFinitePose(x, y, z, yaw, pitch, headYaw);
        if (entityType == org.bukkit.entity.EntityType.PLAYER) {
            throw new IllegalArgumentException(
                "Use spawnVirtualPlayer for EntityType.PLAYER so unlisted tab profile is initialized (S-004)");
        }
        final NamespacedKey key = entityType.getKey();
        final EntityType<?> mcType = BuiltInRegistries.ENTITY_TYPE
            .getOptional(Identifier.fromNamespaceAndPath(key.getNamespace(), key.getKey()))
            .orElseThrow(() -> new IllegalArgumentException("Unsupported virtual entity type: " + key));
        final ClientboundAddEntityPacket addPkt =
            new ClientboundAddEntityPacket(
                virtualEntityId,
                entityUuid,
                x,
                y,
                z,
                pitch,
                yaw,
                mcType,
                0,
                Vec3.ZERO,
                headYaw
            );
        if (!this.transport.send(viewerUuid, addPkt)) {
            return false;
        }
        final ViewerState state = this.viewers.computeIfAbsent(viewerUuid, ignored -> new ViewerState());
        state.entityIdToProfileUuid.put(virtualEntityId, NON_PLAYER_PROFILE_SENTINEL);
        return true;
    }

    @Override
    public boolean hurtAnimation(final UUID viewerUuid, final int virtualEntityId, final float hurtYaw) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        requireReservedEntityId(virtualEntityId);
        if (!Float.isFinite(hurtYaw)) {
            throw new IllegalArgumentException("hurtYaw must be finite (S-004)");
        }
        return this.transport.send(viewerUuid, new ClientboundHurtAnimationPacket(virtualEntityId, hurtYaw));
    }

    @Override
    public boolean setEquipment(
        final UUID viewerUuid,
        final int virtualEntityId,
        final Map<EquipmentSlot, @Nullable ItemStack> equipment
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(equipment, "equipment");
        requireReservedEntityId(virtualEntityId);
        if (equipment.isEmpty()) {
            return false;
        }
        final List<Pair<net.minecraft.world.entity.EquipmentSlot, net.minecraft.world.item.ItemStack>> pairs =
            new ArrayList<>(equipment.size());
        for (final Map.Entry<EquipmentSlot, @Nullable ItemStack> entry : equipment.entrySet()) {
            final EquipmentSlot bukkitSlot = Objects.requireNonNull(entry.getKey(), "equipment slot");
            final net.minecraft.world.entity.EquipmentSlot mcSlot = CraftEquipmentSlot.getNMS(bukkitSlot);
            final ItemStack bukkitStack = entry.getValue();
            final net.minecraft.world.item.ItemStack mcStack =
                bukkitStack == null ? net.minecraft.world.item.ItemStack.EMPTY : CraftItemStack.asNMSCopy(bukkitStack);
            pairs.add(Pair.of(mcSlot, mcStack));
        }
        return this.transport.send(viewerUuid, new ClientboundSetEquipmentPacket(virtualEntityId, pairs));
    }

    @Override
    public boolean setEquipmentMaterials(
        final UUID viewerUuid,
        final int virtualEntityId,
        final Map<EquipmentSlot, @Nullable Material> equipment
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(equipment, "equipment");
        requireReservedEntityId(virtualEntityId);
        if (equipment.isEmpty()) {
            return false;
        }
        final List<Pair<net.minecraft.world.entity.EquipmentSlot, net.minecraft.world.item.ItemStack>> pairs =
            new ArrayList<>(equipment.size());
        for (final Map.Entry<EquipmentSlot, @Nullable Material> entry : equipment.entrySet()) {
            final EquipmentSlot bukkitSlot = Objects.requireNonNull(entry.getKey(), "equipment slot");
            final net.minecraft.world.entity.EquipmentSlot mcSlot = CraftEquipmentSlot.getNMS(bukkitSlot);
            final Material mat = entry.getValue();
            final net.minecraft.world.item.ItemStack mcStack;
            if (mat == null || mat == Material.AIR) {
                mcStack = net.minecraft.world.item.ItemStack.EMPTY;
            } else {
                final NamespacedKey key = mat.getKey();
                final Item item = BuiltInRegistries.ITEM
                    .getOptional(Identifier.fromNamespaceAndPath(key.getNamespace(), key.getKey()))
                    .orElse(Items.AIR);
                mcStack = item == Items.AIR
                    ? net.minecraft.world.item.ItemStack.EMPTY
                    : new net.minecraft.world.item.ItemStack(item);
            }
            pairs.add(Pair.of(mcSlot, mcStack));
        }
        return this.transport.send(viewerUuid, new ClientboundSetEquipmentPacket(virtualEntityId, pairs));
    }

    @Override
    public boolean moveAndLook(
        final UUID viewerUuid,
        final int virtualEntityId,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final float headYaw,
        final boolean onGround
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        requireReservedEntityId(virtualEntityId);
        requireFinitePose(x, y, z, yaw, pitch, headYaw);

        final ClientboundTeleportEntityPacket movePkt =
            ClientboundTeleportEntityPacket.teleport(
                virtualEntityId,
                new PositionMoveRotation(new Vec3(x, y, z), Vec3.ZERO, yaw, pitch),
                Set.of(),
                onGround
            );
        if (!this.transport.send(viewerUuid, movePkt)) {
            return false;
        }
        final ClientboundRotateHeadPacket headPkt = createRotateHeadPacket(virtualEntityId, headYaw);
        return this.transport.send(viewerUuid, headPkt);
    }

    @Override
    public boolean setPoseFlags(
        final UUID viewerUuid, final int virtualEntityId, final int poseFlags
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        requireReservedEntityId(virtualEntityId);

        byte sharedFlags = 0;
        Pose pose = Pose.STANDING;
        if ((poseFlags & POSE_FLAG_SNEAKING) != 0) {
            sharedFlags |= (byte) (1 << 1);
            pose = Pose.CROUCHING;
        }
        if ((poseFlags & POSE_FLAG_SPRINTING) != 0) {
            sharedFlags |= (byte) (1 << 3);
        }
        if ((poseFlags & POSE_FLAG_SWIMMING) != 0) {
            sharedFlags |= (byte) (1 << 4);
            pose = Pose.SWIMMING;
        }
        if ((poseFlags & POSE_FLAG_GLOWING) != 0) {
            sharedFlags |= (byte) (1 << 6);
        }
        if ((poseFlags & POSE_FLAG_FALL_FLYING) != 0) {
            sharedFlags |= (byte) (1 << 7);
            pose = Pose.FALL_FLYING;
        }
        final List<SynchedEntityData.DataValue<?>> values = List.of(
            new SynchedEntityData.DataValue<>(SHARED_FLAGS_DATA_ID, EntityDataSerializers.BYTE, sharedFlags),
            new SynchedEntityData.DataValue<>(POSE_DATA_ID, EntityDataSerializers.POSE, pose)
        );
        return this.transport.send(viewerUuid, new ClientboundSetEntityDataPacket(virtualEntityId, values));
    }

    @Override
    public boolean animate(
        final UUID viewerUuid, final int virtualEntityId, final AnimationAction action
    ) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        Objects.requireNonNull(action, "action");
        requireReservedEntityId(virtualEntityId);
        final Packet<?> packet = switch (action) {
            case SWING_MAIN_HAND -> new ClientboundSwingAnimationPacket(
                virtualEntityId, InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT);
            case SWING_OFF_HAND -> new ClientboundSwingAnimationPacket(
                virtualEntityId, InteractionHand.OFF_HAND, SwingAnimation.DEFAULT);
            case CRITICAL_HIT -> createAnimatePacket(virtualEntityId, ClientboundAnimatePacket.CRITICAL_HIT);
            case MAGIC_CRITICAL_HIT -> createAnimatePacket(
                virtualEntityId, ClientboundAnimatePacket.MAGIC_CRITICAL_HIT);
        };
        return this.transport.send(viewerUuid, packet);
    }

    @Override
    public boolean setCameraTarget(final UUID viewerUuid, final int virtualEntityId) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        requireReservedEntityId(virtualEntityId);
        if (!this.transport.send(viewerUuid, createSetCameraPacket(virtualEntityId))) {
            return false;
        }
        final ViewerState state = this.viewers.computeIfAbsent(viewerUuid, ignored -> new ViewerState());
        state.activeCameraTargetId = virtualEntityId;
        return true;
    }

    @Override
    public boolean resetCamera(final UUID viewerUuid) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        final ViewerState state = this.viewers.get(viewerUuid);
        if (state != null) {
            state.activeCameraTargetId = -1;
        }
        final int viewerEntityId = this.transport.viewerEntityId(viewerUuid);
        if (viewerEntityId < 0) {
            return false;
        }
        return this.transport.send(viewerUuid, createSetCameraPacket(viewerEntityId));
    }

    @Override
    public int despawnVirtualActors(final UUID viewerUuid, final int... virtualEntityIds) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        if (virtualEntityIds == null || virtualEntityIds.length == 0) {
            return 0;
        }
        for (final int id : virtualEntityIds) {
            requireReservedEntityId(id);
        }
        final ViewerState state = this.viewers.get(viewerUuid);
        final List<UUID> profilesToRemove = new ArrayList<>(virtualEntityIds.length);
        int removed = 0;
        boolean resetCam = false;
        if (state != null) {
            for (final int id : virtualEntityIds) {
                if (state.activeCameraTargetId == id) {
                    resetCam = true;
                }
                final UUID profileUuid = state.entityIdToProfileUuid.remove(id);
                if (profileUuid != null) {
                    if (!NON_PLAYER_PROFILE_SENTINEL.equals(profileUuid)) {
                        profilesToRemove.add(profileUuid);
                    }
                    removed++;
                }
            }
            if (state.entityIdToProfileUuid.isEmpty() && state.activeCameraTargetId < 0) {
                this.viewers.remove(viewerUuid, state);
            }
        }
        if (resetCam) {
            resetCamera(viewerUuid);
        }
        this.transport.send(viewerUuid, new ClientboundRemoveEntitiesPacket(virtualEntityIds));
        if (!profilesToRemove.isEmpty()) {
            this.transport.send(viewerUuid, new ClientboundPlayerInfoRemovePacket(profilesToRemove));
        }
        return removed;
    }

    @Override
    public int despawnAllForViewer(final UUID viewerUuid) {
        Objects.requireNonNull(viewerUuid, "viewerUuid");
        final ViewerState state = this.viewers.remove(viewerUuid);
        if (state == null) {
            return 0;
        }
        if (state.activeCameraTargetId >= 0) {
            state.activeCameraTargetId = -1;
            final int viewerEntityId = this.transport.viewerEntityId(viewerUuid);
            if (viewerEntityId >= 0) {
                this.transport.send(viewerUuid, createSetCameraPacket(viewerEntityId));
            }
        }
        if (state.entityIdToProfileUuid.isEmpty()) {
            return 0;
        }
        final int count = state.entityIdToProfileUuid.size();
        final int[] ids = new int[count];
        final List<UUID> profiles = new ArrayList<>(count);
        int i = 0;
        for (final var entry : state.entityIdToProfileUuid.entrySet()) {
            ids[i++] = entry.getKey();
            if (!NON_PLAYER_PROFILE_SENTINEL.equals(entry.getValue())) {
                profiles.add(entry.getValue());
            }
        }
        state.entityIdToProfileUuid.clear();
        this.transport.send(viewerUuid, new ClientboundRemoveEntitiesPacket(ids));
        if (!profiles.isEmpty()) {
            this.transport.send(viewerUuid, new ClientboundPlayerInfoRemovePacket(profiles));
        }
        return count;
    }

    /** Clears viewer tracking state on player disconnect without emitting packets on a closed channel ({@code S-002}). */
    public void onViewerDisconnect(final UUID viewerUuid) {
        if (viewerUuid != null) {
            this.viewers.remove(viewerUuid);
        }
    }

    /** Clears all tracked viewer state during server shutdown ({@code S-002}). */
    public void clearAll() {
        this.viewers.clear();
    }

    public int trackedViewerCount() {
        return this.viewers.size();
    }

    public int trackedEntityCountFor(final UUID viewerUuid) {
        final ViewerState state = this.viewers.get(viewerUuid);
        return state == null ? 0 : state.entityIdToProfileUuid.size();
    }

    private static void requireReservedEntityId(final int entityId) {
        if (!VirtualActorPacketService.isReservedVirtualEntityId(entityId)) {
            throw new IllegalArgumentException(
                "Virtual entity ID 0x"
                    + Integer.toHexString(entityId)
                    + " is outside reserved disjoint range [0x70000000, 0x7FFFFFFE] (LCTK-07, S-001)"
            );
        }
    }

    private static void requireFinitePose(
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final float headYaw
    ) {
        if (!Double.isFinite(x)
            || !Double.isFinite(y)
            || !Double.isFinite(z)
            || !Float.isFinite(yaw)
            || !Float.isFinite(pitch)
            || !Float.isFinite(headYaw)) {
            throw new IllegalArgumentException("Virtual actor coordinates and rotations must be finite (S-004)");
        }
    }

    private static GameProfile buildGameProfile(final VirtualPlayerProfile profile) {
        if (profile.textureValue() != null && !profile.textureValue().isBlank()) {
            final Property prop = profile.textureSignature() != null
                ? new Property("textures", profile.textureValue(), profile.textureSignature())
                : new Property("textures", profile.textureValue());
            final PropertyMap props =
                new PropertyMap(ImmutableMultimap.of("textures", prop));
            return new GameProfile(profile.profileUuid(), profile.displayName(), props);
        }
        return new GameProfile(profile.profileUuid(), profile.displayName());
    }

    private static ClientboundRotateHeadPacket createRotateHeadPacket(
        final int entityId, final float headYaw
    ) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(8));
        try {
            buf.writeVarInt(entityId);
            buf.writeByte(Mth.packDegrees(headYaw));
            return ClientboundRotateHeadPacket.STREAM_CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    private static ClientboundAnimatePacket createAnimatePacket(
        final int entityId, final int actionId
    ) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(8));
        try {
            buf.writeVarInt(entityId);
            buf.writeByte(actionId);
            return ClientboundAnimatePacket.STREAM_CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    private static ClientboundSetCameraPacket createSetCameraPacket(final int entityId) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(8));
        try {
            buf.writeVarInt(entityId);
            return ClientboundSetCameraPacket.STREAM_CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }
}
