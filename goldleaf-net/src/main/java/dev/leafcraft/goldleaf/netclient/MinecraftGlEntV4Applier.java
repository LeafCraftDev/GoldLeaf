package dev.leafcraft.goldleaf.netclient;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.Waypoint;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared client-thread {@link GlEntV4ClientReceiver.EntitySink} for both Fabric and NeoForge
 * ({@code MC 26.1.2-26.3}), applying decoded {@code GL_ENT_V4} entity, body-dictionary, and
 * waypoint waves directly into {@link ClientLevel} and {@link ClientPacketListener} with zero
 * decompression ({@code goldleaf-ADR-063}, {@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * @governedBy goldleaf-ADR-063, ADR-115
 * @trace S-001, S-002, S-004, S-005
 */
public final class MinecraftGlEntV4Applier implements GlEntV4ClientReceiver.EntitySink {

    private static final Logger LOGGER = Logger.getLogger(MinecraftGlEntV4Applier.class.getName());
    private static final int MAX_RETAINED_SCRATCH_BYTES = 4096;
    private static final MethodHandle SWING_HANDLE = resolveSwingHandle();

    private static MethodHandle resolveSwingHandle() {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        try {
            Class<?> swingAnimCls = Class.forName("net.minecraft.world.item.component.SwingAnimation");
            Object defaultAnim = swingAnimCls.getField("DEFAULT").get(null);
            MethodHandle mh = lookup.findVirtual(
                    LivingEntity.class,
                    "swing",
                    MethodType.methodType(boolean.class, InteractionHand.class, swingAnimCls, boolean.class)
            );
            return MethodHandles.insertArguments(mh, 2, defaultAnim, Boolean.FALSE)
                    .asType(MethodType.methodType(void.class, LivingEntity.class, InteractionHand.class));
        } catch (ReflectiveOperationException fallback) {
            LOGGER.log(Level.FINE, "[GoldLeaf-Net] MC 26.3 swing(SwingAnimation) unavailable; falling back to 1-arg swing", fallback);
        }
        try {
            return lookup.findVirtual(
                    LivingEntity.class,
                    "swing",
                    MethodType.methodType(void.class, InteractionHand.class)
            );
        } catch (ReflectiveOperationException e) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net] Unable to bind LivingEntity#swing: " + e.getMessage(), e);
            return null;
        }
    }

    private final GlEntV4ClientReceiver receiver;
    private ByteBuf bodyScratch = Unpooled.buffer(256);
    private boolean loggedBodyDecodeMismatch;
    private ClientLevel activeLevel;
    private ClientPacketListener activeConnection;
    private Entity localPlayer;

    public MinecraftGlEntV4Applier(GlEntV4ClientReceiver receiver) {
        this.receiver = receiver;
    }

    /**
     * Marshals an inbound {@code goldleaf:ent_v4} frame onto the Minecraft client main thread
     * and applies all records in arrival order ({@code S-005}).
     */
    public void enqueueInboundFrame(byte[] frame, Consumer<byte[]> syncReqSender) {
        if (frame == null || frame.length < 2) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        Runnable apply = () -> applyOnClientThread(mc, frame, syncReqSender);
        if (mc.isSameThread()) {
            apply.run();
        } else {
            mc.execute(apply);
        }
    }

    private void applyOnClientThread(Minecraft mc, byte[] frame, Consumer<byte[]> syncReqSender) {
        this.activeLevel = mc.level;
        this.activeConnection = mc.getConnection();
        this.localPlayer = mc.player;
        try {
            receiver.onPayloadReceived(frame, this, syncReqSender);
        } catch (RuntimeException t) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] Failed applying inbound wave frame: " + t.getMessage(), t);
        } finally {
            this.activeLevel = null;
            this.activeConnection = null;
            this.localPlayer = null;
            if (bodyScratch.capacity() > MAX_RETAINED_SCRATCH_BYTES) {
                bodyScratch = Unpooled.buffer(256);
            }
        }
    }

    public void onDisconnect() {
        loggedBodyDecodeMismatch = false;
        receiver.onDisconnect();
    }

    @Override
    public void onCellAbsPos(int entityId, double x, double y, double z, boolean onGround, boolean swingMain, boolean hurt) {
        Entity entity = resolveRemoteEntity(entityId);
        if (entity == null) {
            return;
        }
        entity.syncPacketPositionCodec(x, y, z);
        entity.moveOrInterpolateTo(new Vec3(x, y, z), entity.getYRot(), entity.getXRot());
        entity.setOnGround(onGround);
        applyActions(entity, swingMain, false, hurt);
    }

    @Override
    public void onPosDelta(
            int entityId,
            short dx,
            short dy,
            short dz,
            boolean hasRot,
            byte packedYaw,
            byte packedPitch,
            boolean hasHeadYaw,
            byte packedHeadYaw,
            boolean onGround,
            boolean swingMain,
            boolean swingOff,
            boolean hurt
    ) {
        Entity entity = resolveRemoteEntity(entityId);
        if (entity == null) {
            return;
        }
        Vec3 pos = entity.getPositionCodec().decode(dx, dy, dz);
        entity.getPositionCodec().setBase(pos);
        if (hasRot) {
            entity.moveOrInterpolateTo(pos, Mth.unpackDegrees(packedYaw), Mth.unpackDegrees(packedPitch));
        } else {
            entity.moveOrInterpolateTo(pos, entity.getYRot(), entity.getXRot());
        }
        if (hasHeadYaw) {
            entity.lerpHeadTo(Mth.unpackDegrees(packedHeadYaw), 3);
        }
        entity.setOnGround(onGround);
        applyActions(entity, swingMain, swingOff, hurt);
    }

    @Override
    public void onRotAct(int entityId, boolean hasHeadYaw, byte packedHeadYaw, boolean swingMain, boolean swingOff, boolean hurt) {
        Entity entity = resolveRemoteEntity(entityId);
        if (entity == null) {
            return;
        }
        if (hasHeadYaw) {
            entity.lerpHeadTo(Mth.unpackDegrees(packedHeadYaw), 3);
        }
        applyActions(entity, swingMain, swingOff, hurt);
    }

    @Override
    public void onVelocity(int entityId, double vx, double vy, double vz) {
        Entity entity = resolveRemoteEntity(entityId);
        if (entity == null) {
            return;
        }
        entity.lerpMotion(new Vec3(vx, vy, vz));
    }

    @Override
    public void onBodyPacket(int entityId, int bodyKind, byte[] bodyBytes) {
        ClientLevel level = this.activeLevel;
        ClientPacketListener conn = this.activeConnection;
        if (level == null || conn == null || bodyBytes == null || bodyBytes.length == 0) {
            return;
        }
        bodyScratch.clear();
        try {
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(bodyScratch, level.registryAccess());
            buf.writeVarInt(entityId);
            buf.writeBytes(bodyBytes);
            switch (bodyKind) {
                case GlEntV4ClientReceiver.BODY_KIND_ATTRIBUTES ->
                        conn.handleUpdateAttributes(ClientboundUpdateAttributesPacket.STREAM_CODEC.decode(buf));
                case GlEntV4ClientReceiver.BODY_KIND_EQUIPMENT ->
                        conn.handleSetEquipment(ClientboundSetEquipmentPacket.STREAM_CODEC.decode(buf));
                case GlEntV4ClientReceiver.BODY_KIND_ENTITY_DATA ->
                        conn.handleSetEntityData(ClientboundSetEntityDataPacket.STREAM_CODEC.decode(buf));
                default -> {
                    // Ignore unknown body kinds fail-closed
                }
            }
        } catch (RuntimeException t) {
            if (!loggedBodyDecodeMismatch) {
                loggedBodyDecodeMismatch = true;
                LOGGER.log(
                        Level.WARNING,
                        "[GoldLeaf-Net S-004] Body-dict packet decode mismatch (kind=" + bodyKind
                                + ", len=" + bodyBytes.length + "); skipping mismatched body records: " + t.getMessage(),
                        t
                );
            }
        } finally {
            bodyScratch.clear();
        }
    }

    @Override
    public void onWaypoint(long uuidMsb, long uuidLsb, int blockX, int blockZ) {
        ClientPacketListener conn = this.activeConnection;
        if (conn == null) {
            return;
        }
        conn.handleWaypoint(
                ClientboundTrackedWaypointPacket.addWaypointPosition(
                        new UUID(uuidMsb, uuidLsb),
                        Waypoint.Icon.NULL,
                        new BlockPos(blockX, 64, blockZ)
                )
        );
    }

    private Entity resolveRemoteEntity(int entityId) {
        ClientLevel level = this.activeLevel;
        if (level == null) {
            return null;
        }
        Entity entity = level.getEntity(entityId);
        return (entity != null && entity != this.localPlayer) ? entity : null;
    }

    private static void applyActions(Entity entity, boolean swingMain, boolean swingOff, boolean hurt) {
        if (hurt) {
            entity.animateHurt(0.0F);
        }
        if ((swingMain || swingOff) && entity instanceof LivingEntity living && SWING_HANDLE != null) {
            try {
                if (swingMain) {
                    SWING_HANDLE.invokeExact(living, InteractionHand.MAIN_HAND);
                }
                if (swingOff) {
                    SWING_HANDLE.invokeExact(living, InteractionHand.OFF_HAND);
                }
            } catch (RuntimeException t) {
                LOGGER.log(Level.FINE, "[GoldLeaf-Net] Swing invocation failed: " + t.getMessage(), t);
            } catch (Throwable t) {
                if (t instanceof Error err) {
                    throw err;
                }
                LOGGER.log(Level.FINE, "[GoldLeaf-Net] Swing invocation failed: " + t.getMessage(), t);
            }
        }
    }
}
