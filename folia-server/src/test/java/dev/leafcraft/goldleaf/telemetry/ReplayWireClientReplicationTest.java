package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.authlib.properties.Property;
import io.github.dailystruggle.anvil.kinematics.CombatExchange80B;
import io.github.dailystruggle.anvil.kinematics.KinematicFrameCursor;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkPlaybackCursor;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.papermc.paper.configuration.GlobalConfiguration;
import io.papermc.paper.configuration.PaperConfigurations;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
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
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.Material;
import org.bukkit.support.RegistryHelper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

/**
 * Headless MC {@code 26.3} packet-level virtual client replication tests ({@code goldleaf-ADR-057}
 * {@code LCTK-07}, {@code REQ-GL-STOR-012}, {@code S-001}, {@code S-002}).
 *
 * <p>Serializes every server-emitted replay packet through MC {@code 26.3}'s real
 * {@link GameProtocols#CLIENTBOUND_TEMPLATE} Netty {@link ByteBuf} wire codec, decodes the raw
 * bytes back into clientbound packet instances (asserting zero trailing bytes), and feeds them
 * into a headless {@link VirtualMinecraftClient} state machine to validate packet-level
 * replication without requiring a human player or GUI client.</p>
 */
final class ReplayWireClientReplicationTest {

    private static StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> clientboundWireCodec;

    @BeforeAll
    static void initMinecraftWireProtocol(@TempDir final Path cfgRoot) throws Exception {
        try {
            RegistryHelper.registryAccess();
        } catch (final IllegalStateException notSetup) {
            RegistryHelper.setup(FeatureFlags.VANILLA_SET);
        }
        final RegistryAccess.Frozen registryAccess = (RegistryAccess.Frozen) RegistryHelper.registryAccess();
        if (GlobalConfiguration.get() == null) {
            final Field serverField = MinecraftServer.class.getDeclaredField("SERVER");
            serverField.setAccessible(true);
            final Object previousServer = serverField.get(null);
            final MinecraftServer stubServer = Mockito.mock(MinecraftServer.class, Mockito.withSettings().stubOnly());
            Mockito.when(stubServer.registryAccess()).thenReturn(registryAccess);
            serverField.set(null, stubServer);
            try {
                final PaperConfigurations configs = PaperConfigurations.setup(
                    cfgRoot.resolve("paper.yml"),
                    cfgRoot.resolve("config"),
                    cfgRoot.resolve("worlds"),
                    cfgRoot.resolve("spigot.yml").toFile()
                );
                configs.initializeGlobalConfiguration(registryAccess);
            } finally {
                serverField.set(null, previousServer);
            }
        }
        final ProtocolInfo<ClientGamePacketListener> protocol =
            GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registryAccess));
        clientboundWireCodec = protocol.codec();
    }

    @Test
    void replicatesLctkCombatReplayOverMc263WireIntoHeadlessVirtualClient(@TempDir final Path tmp) throws Exception {
        final UUID viewerUuid = UUID.randomUUID();
        final int viewerRealEntityId = 77;
        final UUID attackerUuid = UUID.randomUUID();
        final UUID victimUuid = UUID.randomUUID();
        final Path clipPath = tmp.resolve("combat-wire-replay.lctk");

        writeCombatClip(clipPath, attackerUuid, victimUuid);

        final VirtualMinecraftClient client = new VirtualMinecraftClient(viewerRealEntityId);
        final GoldLeafVirtualActorPacketService virtualActors =
            new GoldLeafVirtualActorPacketService(client.wireTransport(viewerUuid));

        final int attackerVid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN;
        final int victimVid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN + 1;
        final var attackerProfile =
            new VirtualActorPacketService.VirtualPlayerProfile(attackerUuid, "SuspectA", "eyJ0ZXh0dXJlcyI6e319", "sig123");
        final var victimProfile =
            new VirtualActorPacketService.VirtualPlayerProfile(victimUuid, "VictimB", null, null);

        try (LctkClipReader reader = LctkClipReader.open(clipPath)) {
            final LctkPlaybackCursor cursor = new LctkPlaybackCursor(reader);
            final KinematicFrameCursor aFrame = new KinematicFrameCursor();
            final KinematicFrameCursor vFrame = new KinematicFrameCursor();

            assertTrue(cursor.seekTick(100L));
            cursor.readActorFrame(0, aFrame);
            cursor.readActorFrame(1, vFrame);

            // Spawn both virtual actors over real MC 26.3 wire packets.
            assertTrue(
                virtualActors.spawnVirtualPlayer(
                    viewerUuid, attackerVid, attackerProfile,
                    aFrame.x, aFrame.y, aFrame.z,
                    aFrame.yaw, aFrame.pitch, aFrame.yaw + aFrame.headYawDelta8 * (180.0f / 127.0f)));
            assertTrue(
                virtualActors.spawnVirtualPlayer(
                    viewerUuid, victimVid, victimProfile,
                    vFrame.x, vFrame.y, vFrame.z,
                    vFrame.yaw, vFrame.pitch, vFrame.yaw + vFrame.headYawDelta8 * (180.0f / 127.0f)));

            // Verify headless client received unlisted tab profiles + PLAYER entities with exact spawn coords/skin.
            assertEquals(2, client.tabEntries.size());
            final VirtualTabEntry attackerTab = client.tabEntries.get(attackerUuid);
            assertNotNull(attackerTab);
            assertFalse(attackerTab.listed, "Virtual actor must stay unlisted in tab");
            assertEquals("SuspectA", attackerTab.name);
            assertEquals("eyJ0ZXh0dXJlcyI6e319", attackerTab.textureValue);
            assertEquals("sig123", attackerTab.textureSignature);

            final VirtualEntityState clientAttacker = client.entities.get(attackerVid);
            final VirtualEntityState clientVictim = client.entities.get(victimVid);
            assertNotNull(clientAttacker);
            assertNotNull(clientVictim);
            assertEquals(EntityTypes.PLAYER, clientAttacker.entityType);
            assertEquals(EntityTypes.PLAYER, clientVictim.entityType);
            assertEquals(aFrame.x, clientAttacker.x, 1e-6);
            assertEquals(aFrame.y, clientAttacker.y, 1e-6);
            assertEquals(aFrame.z, clientAttacker.z, 1e-6);

            // Replay all 16 ticks from .lctk over wire; at tick 105 trigger crouch+glow, swing, crit, magic crit, POV.
            for (long tick = 100L; tick <= 115L; tick++) {
                assertTrue(cursor.seekTick(tick));
                cursor.readActorFrame(0, aFrame);
                cursor.readActorFrame(1, vFrame);

                final float expectedHeadYaw = aFrame.yaw + aFrame.headYawDelta8 * (180.0f / 127.0f);
                assertTrue(
                    virtualActors.moveAndLook(
                        viewerUuid, attackerVid,
                        aFrame.x, aFrame.y, aFrame.z,
                        aFrame.yaw, aFrame.pitch, expectedHeadYaw, true));
                assertTrue(
                    virtualActors.moveAndLook(
                        viewerUuid, victimVid,
                        vFrame.x, vFrame.y, vFrame.z,
                        vFrame.yaw, vFrame.pitch, vFrame.yaw, true));

                assertEquals(aFrame.x, clientAttacker.x, 1e-6);
                assertEquals(aFrame.y, clientAttacker.y, 1e-6);
                assertEquals(aFrame.z, clientAttacker.z, 1e-6);
                assertEquals(aFrame.yaw, clientAttacker.yaw, 1e-4f);
                assertEquals(aFrame.pitch, clientAttacker.pitch, 1e-4f);
                assertAngleClose(expectedHeadYaw, clientAttacker.headYaw, 1.5f);

                if (tick == 105L) {
                    assertTrue(
                        virtualActors.setPoseFlags(
                            viewerUuid, attackerVid,
                            VirtualActorPacketService.POSE_FLAG_SNEAKING
                                | VirtualActorPacketService.POSE_FLAG_GLOWING));
                    assertTrue(
                        virtualActors.setEquipmentMaterials(
                            viewerUuid, attackerVid,
                            Map.of(
                                org.bukkit.inventory.EquipmentSlot.HAND, Material.IRON_SWORD,
                                org.bukkit.inventory.EquipmentSlot.HEAD, Material.DIAMOND_HELMET
                            )));
                    assertTrue(
                        virtualActors.animate(
                            viewerUuid, attackerVid, VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND));
                    assertTrue(
                        virtualActors.animate(
                            viewerUuid, attackerVid, VirtualActorPacketService.AnimationAction.SWING_OFF_HAND));
                    assertTrue(virtualActors.hurtAnimation(viewerUuid, victimVid, 61.25f));
                    assertTrue(
                        virtualActors.animate(
                            viewerUuid, victimVid, VirtualActorPacketService.AnimationAction.CRITICAL_HIT));
                    assertTrue(
                        virtualActors.animate(
                            viewerUuid, victimVid, VirtualActorPacketService.AnimationAction.MAGIC_CRITICAL_HIT));
                    assertTrue(virtualActors.setCameraTarget(viewerUuid, attackerVid));
                }
            }

            // Validate pose metadata replicated accurately in headless client.
            assertEquals(Pose.CROUCHING, clientAttacker.pose);
            assertEquals((byte) ((1 << 1) | (1 << 6)), clientAttacker.sharedFlags);

            // Validate MC 26.3 wire animation, hurt-flash, and equipment fidelity:
            // - Swings MUST arrive as ClientboundSwingAnimationPacket(MAIN_HAND/OFF_HAND, DEFAULT), NOT WAKE_UP(0).
            // - Hurt flash MUST arrive as ClientboundHurtAnimationPacket with exact yaw.
            // - Equipment MUST arrive as ClientboundSetEquipmentPacket with exact MC items.
            // - Crit / magic crit MUST arrive as ClientboundAnimatePacket(1) and (2).
            assertEquals(List.of(InteractionHand.MAIN_HAND, InteractionHand.OFF_HAND), clientAttacker.swingHands);
            assertEquals(List.of(SwingAnimation.DEFAULT, SwingAnimation.DEFAULT), clientAttacker.swingAnimations);
            assertEquals(Items.IRON_SWORD, clientAttacker.equipment.get(EquipmentSlot.MAINHAND));
            assertEquals(Items.DIAMOND_HELMET, clientAttacker.equipment.get(EquipmentSlot.HEAD));
            assertTrue(
                clientAttacker.animateActions.isEmpty(),
                "Main-hand swing must not emit ClientboundAnimatePacket WAKE_UP in MC 26.3");
            assertEquals(List.of(61.25f), clientVictim.hurtYaws);
            assertEquals(
                List.of(ClientboundAnimatePacket.CRITICAL_HIT, ClientboundAnimatePacket.MAGIC_CRITICAL_HIT),
                clientVictim.animateActions);

            // Spawn and wire-verify a non-player virtual entity (projectile arrow) alongside players.
            final int arrowVid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN + 2;
            assertTrue(
                virtualActors.spawnVirtualEntity(
                    viewerUuid, arrowVid, UUID.randomUUID(), org.bukkit.entity.EntityType.ARROW,
                    11.5, 65.0, -1.75, 45.0f, 0.0f, 45.0f));
            assertEquals(EntityTypes.ARROW, client.entities.get(arrowVid).entityType);
            assertEquals(2, client.tabEntries.size(), "Non-player virtual entities must not add tab entries");

            // Validate POV camera locked onto virtual attacker entity ID.
            assertEquals(attackerVid, client.cameraEntityId);

            // Teardown resets camera to moderator's real entity ID and removes all virtual actors & tab profiles.
            assertEquals(3, virtualActors.despawnAllForViewer(viewerUuid));
            assertEquals(viewerRealEntityId, client.cameraEntityId);
            assertTrue(client.entities.isEmpty(), "All virtual actors must be removed on stop (S-002)");
            assertTrue(client.tabEntries.isEmpty(), "All virtual tab profiles must be removed on stop (S-002)");
            assertTrue(client.decodedWirePacketCount > 70);
        }
    }

    @Test
    void replicatesXrayTunnelBlockDeltaReplayOverMc263WireIntoHeadlessVirtualClient() {
        final UUID viewerUuid = UUID.randomUUID();
        final UUID minerUuid = UUID.randomUUID();
        final VirtualMinecraftClient client = new VirtualMinecraftClient(99);
        final GoldLeafVirtualActorPacketService virtualActors =
            new GoldLeafVirtualActorPacketService(client.wireTransport(viewerUuid));

        final BlockPos stonePos = new BlockPos(100, -58, 200);
        final BlockPos diamondPos = new BlockPos(101, -58, 200);
        final BlockState stone = Blocks.DEEPSLATE.defaultBlockState();
        final BlockState diamondOre = Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();

        // Step 1: Pre-break tunnel restore sent to moderator client over real MC 26.3 block update wire packets.
        client.receiveViaWire(new ClientboundBlockUpdatePacket(stonePos, stone));
        client.receiveViaWire(new ClientboundBlockUpdatePacket(diamondPos, diamondOre));
        assertEquals(stone, client.blocks.get(stonePos));
        assertEquals(diamondOre, client.blocks.get(diamondPos));

        // Step 2: Spawn virtual miner actor, move along tunnel, swing pickaxe, carve stone then diamond ore.
        final int minerVid = VirtualActorPacketService.VIRTUAL_ENTITY_ID_MIN;
        assertTrue(
            virtualActors.spawnVirtualPlayer(
                viewerUuid, minerVid,
                new VirtualActorPacketService.VirtualPlayerProfile(minerUuid, "XrayBot", null, null),
                99.5, -58.0, 200.5, -90.0f, 12.0f, -90.0f));
        assertTrue(
            virtualActors.animate(viewerUuid, minerVid, VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND));
        client.receiveViaWire(new ClientboundBlockUpdatePacket(stonePos, air));
        assertEquals(air, client.blocks.get(stonePos));
        assertEquals(diamondOre, client.blocks.get(diamondPos));

        assertTrue(
            virtualActors.moveAndLook(viewerUuid, minerVid, 100.5, -58.0, 200.5, -90.0f, 8.0f, -90.0f, true));
        assertTrue(
            virtualActors.animate(viewerUuid, minerVid, VirtualActorPacketService.AnimationAction.SWING_MAIN_HAND));
        client.receiveViaWire(new ClientboundBlockUpdatePacket(diamondPos, air));
        assertEquals(air, client.blocks.get(diamondPos));

        final VirtualEntityState clientMiner = client.entities.get(minerVid);
        assertNotNull(clientMiner);
        assertEquals(100.5, clientMiner.x, 1e-6);
        assertEquals(2, clientMiner.swingHands.size());

        // Step 3: Stop replay => restore live blocks (air in current world) + despawn virtual miner cleanly (S-002).
        assertEquals(1, virtualActors.despawnAllForViewer(viewerUuid));
        client.receiveViaWire(new ClientboundBlockUpdatePacket(stonePos, air));
        client.receiveViaWire(new ClientboundBlockUpdatePacket(diamondPos, air));
        assertTrue(client.entities.isEmpty());
        assertTrue(client.tabEntries.isEmpty());
    }

    private static void writeCombatClip(final Path clipPath, final UUID attackerUuid, final UUID victimUuid)
        throws Exception {
        final List<LctkOffHeapGopView.ActorTickInput> aTicks = new ArrayList<>();
        final List<LctkOffHeapGopView.ActorTickInput> vTicks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            final long ns = 1_000_000_000L + i * 50_000_000L;
            final float yaw = 45.0f + i * 3.25f;
            final float pitch = -4.0f + i * 0.75f;
            final byte headDelta = (byte) Math.round(5.0f * (127.0f / 180.0f));
            aTicks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    ns, 0, 0, 10.0 + i * 0.125, 64.0, -2.0 + i * 0.05, yaw, pitch, i, 15_000, 200, 1L, headDelta, 0L));
            vTicks.add(
                new LctkOffHeapGopView.ActorTickInput(
                    ns, 0, 0, 13.0, 64.0, -1.5, -135.0f, 2.0f, i, 18_000, 300, 1L, (byte) 0, 0L));
        }

        final ByteBuffer combatBuf = ByteBuffer.allocate(CombatExchange80B.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        CombatExchange80B.writeTo(
            combatBuf, 0, 1_250_000_000L, 105L, 1, 2,
            (int) (10.625 * 4096), (int) (65.62 * 4096), (int) (-1.75 * 4096), 0L, 61.25f, -0.25f,
            (int) (2.375 * 4096), 0, 0, (int) (0.3 * 4096), (int) (1.8 * 4096),
            255, (int) (2.1 * 4096), 500, 20_000, CombatExchange80B.FLAG_CRIT,
            10, (short) 200, (short) 400, (short) 0, 0);
        final byte[] combatRaw = new byte[CombatExchange80B.BYTES];
        combatBuf.get(0, combatRaw);

        final ByteBuffer gop0 = LctkOffHeapGopView.encodeGopDirect(
            0, 100L, 32, LctkFormat.FidelityMode.LOSSLESS_FORENSIC, 10.0, 64.0, -2.0,
            List.of(
                new LctkOffHeapGopView.ActorGopInput(1, 0.15f, aTicks),
                new LctkOffHeapGopView.ActorGopInput(2, 0.15f, vTicks)),
            List.of(new LctkOffHeapGopView.CombatEventInput(5, combatRaw)),
            List.of(), List.of(), List.of());

        final List<LctkClipWriter.ActorManifestEntry> actors = List.of(
            new LctkClipWriter.ActorManifestEntry(1, attackerUuid, 0, "SuspectA", 770, 0, 0.15f),
            new LctkClipWriter.ActorManifestEntry(2, victimUuid, 0, "VictimB", 770, 0, 0.15f));
        final LctkClipWriter.WorldLinkDescriptor link =
            new LctkClipWriter.WorldLinkDescriptor("minecraft:overworld", 0, -1, 1, 0, 1L, 100L, 131L, 0L, 0L);

        try (LctkClipWriter writer = LctkClipWriter.create(
            clipPath, UUID.randomUUID(), 1, 1L, 1_700_000_000_000L, LctkFormat.FidelityMode.LOSSLESS_FORENSIC,
            32,
            LctkFormat.trackBit(LctkFormat.TRACK_POSE_3D)
                | LctkFormat.trackBit(LctkFormat.TRACK_COMBAT_EXCHANGE),
            actors, link, null)) {
            writer.appendGop(gop0);
            writer.finish(1_700_000_001_600L, false);
        }
    }

    private static void assertAngleClose(final float expectedDeg, final float actualDeg, final float toleranceDeg) {
        float diff = (actualDeg - expectedDeg) % 360.0f;
        if (diff > 180.0f) {
            diff -= 360.0f;
        } else if (diff < -180.0f) {
            diff += 360.0f;
        }
        assertTrue(
            Math.abs(diff) <= toleranceDeg,
            "Angle mismatch: expected=" + expectedDeg + " actual=" + actualDeg + " diff=" + diff);
    }

    private static final class VirtualTabEntry {
        final String name;
        final boolean listed;
        final String textureValue;
        final String textureSignature;

        VirtualTabEntry(
            final String name, final boolean listed, final String textureValue, final String textureSignature
        ) {
            this.name = name;
            this.listed = listed;
            this.textureValue = textureValue;
            this.textureSignature = textureSignature;
        }
    }

    private static final class VirtualEntityState {
        final UUID uuid;
        final EntityType<?> entityType;
        double x;
        double y;
        double z;
        float yaw;
        float pitch;
        float headYaw;
        boolean onGround;
        byte sharedFlags;
        Pose pose = Pose.STANDING;
        final List<InteractionHand> swingHands = new ArrayList<>();
        final List<SwingAnimation> swingAnimations = new ArrayList<>();
        final List<Integer> animateActions = new ArrayList<>();
        final List<Float> hurtYaws = new ArrayList<>();
        final Map<EquipmentSlot, Item> equipment = new HashMap<>();

        VirtualEntityState(
            final UUID uuid, final EntityType<?> entityType,
            final double x, final double y, final double z,
            final float yaw, final float pitch, final float headYaw
        ) {
            this.uuid = uuid;
            this.entityType = entityType;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
            this.headYaw = headYaw;
        }
    }

    /**
     * Headless MC {@code 26.3} client state machine consuming strictly wire-serialized and
     * wire-decoded packets via {@link GameProtocols#CLIENTBOUND_TEMPLATE}.
     */
    private static final class VirtualMinecraftClient {
        final Map<UUID, VirtualTabEntry> tabEntries = new HashMap<>();
        final Map<Integer, VirtualEntityState> entities = new HashMap<>();
        final Map<BlockPos, BlockState> blocks = new HashMap<>();
        int cameraEntityId;
        int decodedWirePacketCount;
        private final ClientGamePacketListener listenerProxy;

        VirtualMinecraftClient(final int selfEntityId) {
            this.cameraEntityId = selfEntityId;
            this.listenerProxy = (ClientGamePacketListener) Proxy.newProxyInstance(
                ClientGamePacketListener.class.getClassLoader(),
                new Class<?>[] {ClientGamePacketListener.class},
                (proxy, method, args) -> {
                    if (args != null && args.length == 1 && args[0] instanceof Packet<?> pkt) {
                        applyDecodedPacket(pkt);
                        return null;
                    }
                    throw new UnsupportedOperationException("Unexpected ClientGamePacketListener call: " + method);
                }
            );
        }

        GoldLeafVirtualActorPacketService.ViewerPacketTransport wireTransport(final UUID expectedViewer) {
            return new GoldLeafVirtualActorPacketService.ViewerPacketTransport() {
                @Override
                public boolean send(final UUID viewerUuid, final Packet<?> packet) {
                    if (!expectedViewer.equals(viewerUuid)) {
                        return false;
                    }
                    receiveViaWire(packet);
                    return true;
                }

                @Override
                public int viewerEntityId(final UUID viewerUuid) {
                    return expectedViewer.equals(viewerUuid) ? cameraEntityIdAtStart() : -1;
                }
            };
        }

        private int initialSelfEntityId = -1;

        private int cameraEntityIdAtStart() {
            if (this.initialSelfEntityId < 0) {
                this.initialSelfEntityId = this.cameraEntityId;
            }
            return this.initialSelfEntityId;
        }

        @SuppressWarnings("unchecked")
        void receiveViaWire(final Packet<?> rawPacket) {
            if (this.initialSelfEntityId < 0) {
                this.initialSelfEntityId = this.cameraEntityId;
            }
            final ByteBuf wireBuf = Unpooled.buffer();
            try {
                clientboundWireCodec.encode(wireBuf, (Packet<? super ClientGamePacketListener>) rawPacket);
                final Packet<? super ClientGamePacketListener> decoded = clientboundWireCodec.decode(wireBuf);
                assertEquals(
                    0,
                    wireBuf.readableBytes(),
                    "Wire codec left unread trailing bytes for " + rawPacket.getClass().getSimpleName());
                this.decodedWirePacketCount++;
                decoded.handle(this.listenerProxy);
            } finally {
                wireBuf.release();
            }
        }

        private void applyDecodedPacket(final Packet<?> pkt) {
            if (pkt instanceof ClientboundPlayerInfoUpdatePacket info) {
                for (final ClientboundPlayerInfoUpdatePacket.Entry e : info.entries()) {
                    String texVal = null;
                    String texSig = null;
                    if (e.profile() != null) {
                        final var texProps = e.profile().properties().get("textures");
                        if (!texProps.isEmpty()) {
                            final Property p = texProps.iterator().next();
                            texVal = p.value();
                            texSig = p.signature();
                        }
                    }
                    this.tabEntries.put(
                        e.profileId(),
                        new VirtualTabEntry(
                            e.profile() != null ? e.profile().name() : "",
                            e.listed(),
                            texVal,
                            texSig
                        ));
                }
            } else if (pkt instanceof ClientboundPlayerInfoRemovePacket removeInfo) {
                for (final UUID id : removeInfo.profileIds()) {
                    this.tabEntries.remove(id);
                }
            } else if (pkt instanceof ClientboundAddEntityPacket add) {
                this.entities.put(
                    add.getId(),
                    new VirtualEntityState(
                        add.getUUID(), add.getType(),
                        add.getX(), add.getY(), add.getZ(),
                        add.getYRot(), add.getXRot(), add.getYHeadRot()));
            } else if (pkt instanceof ClientboundTeleportEntityPacket tp) {
                final VirtualEntityState st = this.entities.get(tp.id());
                assertNotNull(st, "Teleport packet arrived for unknown virtual entity " + tp.id());
                st.x = tp.change().position().x;
                st.y = tp.change().position().y;
                st.z = tp.change().position().z;
                st.yaw = tp.change().yRot();
                st.pitch = tp.change().xRot();
                st.onGround = tp.onGround();
            } else if (pkt instanceof ClientboundRotateHeadPacket rot) {
                final int entityId = readVarIntFromPacket(rot, ClientboundRotateHeadPacket.STREAM_CODEC);
                final VirtualEntityState st = this.entities.get(entityId);
                assertNotNull(st, "RotateHead packet arrived for unknown virtual entity " + entityId);
                st.headYaw = rot.getYHeadRot();
            } else if (pkt instanceof ClientboundSetEntityDataPacket data) {
                final VirtualEntityState st = this.entities.get(data.id());
                assertNotNull(st, "EntityData packet arrived for unknown virtual entity " + data.id());
                for (final SynchedEntityData.DataValue<?> dv : data.packedItems()) {
                    if (dv.id() == 0 && dv.value() instanceof Byte b) {
                        st.sharedFlags = b;
                    } else if (dv.id() == 6 && dv.value() instanceof Pose p) {
                        st.pose = p;
                    }
                }
            } else if (pkt instanceof ClientboundSwingAnimationPacket swing) {
                final VirtualEntityState st = this.entities.get(swing.entityId());
                assertNotNull(st, "Swing packet arrived for unknown virtual entity " + swing.entityId());
                st.swingHands.add(swing.hand());
                st.swingAnimations.add(swing.animation());
            } else if (pkt instanceof ClientboundAnimatePacket anim) {
                final VirtualEntityState st = this.entities.get(anim.getId());
                assertNotNull(st, "Animate packet arrived for unknown virtual entity " + anim.getId());
                st.animateActions.add(anim.getAction());
            } else if (pkt instanceof ClientboundHurtAnimationPacket hurt) {
                final VirtualEntityState st = this.entities.get(hurt.id());
                assertNotNull(st, "HurtAnimation packet arrived for unknown virtual entity " + hurt.id());
                st.hurtYaws.add(hurt.yaw());
            } else if (pkt instanceof ClientboundSetEquipmentPacket equip) {
                final VirtualEntityState st = this.entities.get(equip.getEntity());
                assertNotNull(st, "SetEquipment packet arrived for unknown virtual entity " + equip.getEntity());
                for (final var pair : equip.getSlots()) {
                    st.equipment.put(pair.getFirst(), pair.getSecond().getItem());
                }
            } else if (pkt instanceof ClientboundSetCameraPacket cam) {
                this.cameraEntityId = readVarIntFromPacket(cam, ClientboundSetCameraPacket.STREAM_CODEC);
            } else if (pkt instanceof ClientboundRemoveEntitiesPacket rem) {
                for (final int id : rem.entityIds()) {
                    this.entities.remove(id);
                }
            } else if (pkt instanceof ClientboundBlockUpdatePacket blk) {
                this.blocks.put(blk.getPos(), blk.getBlockState());
            } else {
                throw new AssertionError("Unhandled clientbound packet type: " + pkt.getClass().getName());
            }
        }

        private static <P> int readVarIntFromPacket(final P pkt, final StreamCodec<FriendlyByteBuf, P> codec) {
            final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(16));
            try {
                codec.encode(buf, pkt);
                return buf.readVarInt();
            } finally {
                buf.release();
            }
        }
    }
}
