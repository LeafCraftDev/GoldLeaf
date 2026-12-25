package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.SharedConstants;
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
import net.minecraft.server.Bootstrap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.component.SwingAnimation;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.support.RegistryHelper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link GoldLeafVirtualActorPacketService} ({@code goldleaf-ADR-057}
 * {@code LCTK-07}, {@code REQ-GL-STOR-012}, {@code S-001}, {@code S-002}, {@code S-004}).
 */
final class GoldLeafVirtualActorPacketServiceTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        try {
            RegistryHelper.registryAccess();
        } catch (final IllegalStateException notSetup) {
            RegistryHelper.setup(FeatureFlags.VANILLA_SET);
        }
    }

    @Test
    void rejectsOutOfRangeVirtualEntityIdsAndNonFiniteCoordinatesFailClosed() {
        final List<Packet<?>> sent = new ArrayList<>();
        final GoldLeafVirtualActorPacketService service =
            new GoldLeafVirtualActorPacketService(
                new GoldLeafVirtualActorPacketService.ViewerPacketTransport() {
                    @Override
                    public boolean send(final UUID viewerUuid, final Packet<?> packet) {
                        sent.add(packet);
                        return true;
                    }

                    @Override
                    public int viewerEntityId(final UUID viewerUuid) {
                        return 42;
                    }
                });
        final UUID viewer = UUID.randomUUID();
        final var profile =
            new VirtualActorPacketService.VirtualPlayerProfile(UUID.randomUUID(), "Suspect", null, null);

        // Out of [0x7000_0000, 0x7FFF_FFFE] => fail closed (S-001, S-004).
        assertThrows(
            IllegalArgumentException.class,
            () -> service.spawnVirtualPlayer(viewer, 100, profile, 0, 64, 0, 0f, 0f, 0f));
        assertThrows(
            IllegalArgumentException.class,
            () -> service.spawnVirtualPlayer(viewer, 0x6FFF_FFFF, profile, 0, 64, 0, 0f, 0f, 0f));
        assertThrows(
            IllegalArgumentException.class,
            () -> service.spawnVirtualPlayer(viewer, 0x7FFF_FFFF, profile, 0, 64, 0, 0f, 0f, 0f));

        // Non-finite coordinates => fail closed (S-004).
        assertThrows(
            IllegalArgumentException.class,
            () -> service.spawnVirtualPlayer(
                viewer, VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN, profile, Double.NaN, 64, 0, 0f, 0f, 0f));
        assertTrue(sent.isEmpty());
    }

    @Test
    void emitsUnlistedVirtualPlayerMovePoseAnimateCameraAndDeterministicTeardownPackets() {
        final List<Packet<?>> sent = new ArrayList<>();
        final GoldLeafVirtualActorPacketService service =
            new GoldLeafVirtualActorPacketService(
                new GoldLeafVirtualActorPacketService.ViewerPacketTransport() {
                    @Override
                    public boolean send(final UUID viewerUuid, final Packet<?> packet) {
                        sent.add(packet);
                        return true;
                    }

                    @Override
                    public int viewerEntityId(final UUID viewerUuid) {
                        return 77;
                    }
                });

        final UUID viewer = UUID.randomUUID();
        final int vid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN;
        final var profile =
            new VirtualActorPacketService.VirtualPlayerProfile(UUID.randomUUID(), "KillauraSuspect", null, null);

        assertTrue(service.spawnVirtualPlayer(viewer, vid, profile, 10.5, 64.0, -3.5, 90.0f, 15.0f, 92.0f));
        assertEquals(2, sent.size());
        final var infoPkt = assertInstanceOf(ClientboundPlayerInfoUpdatePacket.class, sent.get(0));
        assertFalse(infoPkt.entries().get(0).listed(), "Virtual replay actors must remain unlisted in tab");
        assertInstanceOf(ClientboundAddEntityPacket.class, sent.get(1));
        assertEquals(1, service.trackedEntityCountFor(viewer));

        sent.clear();
        assertTrue(service.moveAndLook(viewer, vid, 11.0, 64.0, -3.5, 95.0f, 10.0f, 96.0f, true));
        assertEquals(2, sent.size());
        assertInstanceOf(ClientboundTeleportEntityPacket.class, sent.get(0));
        assertInstanceOf(ClientboundRotateHeadPacket.class, sent.get(1));

        sent.clear();
        assertTrue(
            service.setPoseFlags(
                viewer,
                vid,
                VirtualActorPacketService.POSE_FLAG_SNEAKING | VirtualActorPacketService.POSE_FLAG_GLOWING));
        assertEquals(1, sent.size());
        assertInstanceOf(ClientboundSetEntityDataPacket.class, sent.get(0));

        sent.clear();
        assertTrue(service.animate(viewer, vid, VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND));
        assertTrue(service.animate(viewer, vid, VirtualActorPacketService.AnimationAction.SWING_OFF_HAND));
        assertTrue(service.animate(viewer, vid, VirtualActorPacketService.AnimationAction.CRITICAL_HIT));
        assertTrue(service.animate(viewer, vid, VirtualActorPacketService.AnimationAction.MAGIC_CRITICAL_HIT));
        assertTrue(service.hurtAnimation(viewer, vid, 45.0f));
        assertTrue(
            service.setEquipmentMaterials(
                viewer,
                vid,
                Map.of(EquipmentSlot.HAND, Material.IRON_SWORD, EquipmentSlot.HEAD, Material.DIAMOND_HELMET)
            ));
        assertEquals(6, sent.size());
        final var swingPkt = assertInstanceOf(ClientboundSwingAnimationPacket.class, sent.get(0));
        assertEquals(vid, swingPkt.entityId());
        assertEquals(InteractionHand.MAIN_HAND, swingPkt.hand());
        assertEquals(SwingAnimation.DEFAULT, swingPkt.animation());
        final var offHandPkt = assertInstanceOf(ClientboundSwingAnimationPacket.class, sent.get(1));
        assertEquals(InteractionHand.OFF_HAND, offHandPkt.hand());
        assertEquals(ClientboundAnimatePacket.CRITICAL_HIT, assertInstanceOf(ClientboundAnimatePacket.class, sent.get(2)).getAction());
        assertEquals(ClientboundAnimatePacket.MAGIC_CRITICAL_HIT, assertInstanceOf(ClientboundAnimatePacket.class, sent.get(3)).getAction());
        final var hurtPkt = assertInstanceOf(ClientboundHurtAnimationPacket.class, sent.get(4));
        assertEquals(vid, hurtPkt.id());
        assertEquals(45.0f, hurtPkt.yaw(), 1e-4f);
        assertInstanceOf(ClientboundSetEquipmentPacket.class, sent.get(5));

        // Non-player virtual entity spawns without tab entry and despawns cleanly with zero PlayerInfoRemove (S-002).
        sent.clear();
        final int nonPlayerVid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN + 5;
        assertThrows(
            IllegalArgumentException.class,
            () -> service.spawnVirtualEntity(viewer, nonPlayerVid, UUID.randomUUID(), EntityType.PLAYER, 0, 64, 0, 0f, 0f, 0f));
        assertTrue(service.spawnVirtualEntity(viewer, nonPlayerVid, UUID.randomUUID(), EntityType.ZOMBIE, 1, 64, 2, 10f, 0f, 10f));
        assertEquals(1, sent.size());
        assertInstanceOf(ClientboundAddEntityPacket.class, sent.get(0));
        sent.clear();
        assertEquals(1, service.despawnVirtualActors(viewer, nonPlayerVid));
        assertEquals(1, sent.size());
        assertInstanceOf(ClientboundRemoveEntitiesPacket.class, sent.get(0));

        sent.clear();
        assertTrue(service.setCameraTarget(viewer, vid));
        assertEquals(1, sent.size());
        assertInstanceOf(ClientboundSetCameraPacket.class, sent.get(0));

        // despawnAllForViewer resets camera, removes entities, and removes unlisted profiles (S-002).
        sent.clear();
        assertEquals(1, service.despawnAllForViewer(viewer));
        assertEquals(3, sent.size());
        assertInstanceOf(ClientboundSetCameraPacket.class, sent.get(0));
        assertInstanceOf(ClientboundRemoveEntitiesPacket.class, sent.get(1));
        assertInstanceOf(ClientboundPlayerInfoRemovePacket.class, sent.get(2));
        assertEquals(0, service.trackedViewerCount());

        // Disconnect cleanup releases map state with zero packets on closed channel (S-002).
        sent.clear();
        assertTrue(service.spawnVirtualPlayer(viewer, vid, profile, 0.0, 64.0, 0.0, 0f, 0f, 0f));
        sent.clear();
        service.onViewerDisconnect(viewer);
        assertEquals(0, service.trackedViewerCount());
        assertTrue(sent.isEmpty());
    }
}
