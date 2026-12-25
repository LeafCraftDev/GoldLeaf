package dev.leafcraft.goldleaf.netclient.fabric;

import dev.leafcraft.goldleaf.netclient.GlEntV4ClientReceiver;
import dev.leafcraft.goldleaf.netclient.GlEntV4ClientReceiver.ClientWireConfig;
import dev.leafcraft.goldleaf.netclient.GoldLeafRawPayload;
import dev.leafcraft.goldleaf.netclient.MinecraftGlEntV4Applier;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Fabric client entrypoint for {@code goldleaf-net}, registering {@code goldleaf:ent_v4} on
 * {@link PayloadTypeRegistry} and dispatching {@code OP_HELLO} v4 on server join
 * ({@code goldleaf-ADR-063}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * @governedBy goldleaf-ADR-063, ADR-115
 * @trace S-002, S-004, S-005
 */
public final class FabricGoldLeafNetClientMod implements ClientModInitializer {

    private static final Logger LOGGER = Logger.getLogger(FabricGoldLeafNetClientMod.class.getName());

    private final ClientWireConfig config = ClientWireConfig.loadDefault();
    private final GlEntV4ClientReceiver receiver = new GlEntV4ClientReceiver();
    private final MinecraftGlEntV4Applier applier = new MinecraftGlEntV4Applier(receiver);

    @Override
    public void onInitializeClient() {
        registerPayloadTypes();
        ClientPlayNetworking.registerGlobalReceiver(
                GoldLeafRawPayload.ENT_V4_TYPE,
                (payload, context) -> {
                    if (config.enabled() && payload != null && payload.data() != null) {
                        applier.enqueueInboundFrame(payload.data(), this::sendPayloadToServer);
                    }
                }
        );
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (config.enabled()) {
                try {
                    sender.sendPacket(new GoldLeafRawPayload(
                            GoldLeafRawPayload.ENT_V4_TYPE,
                            GlEntV4ClientReceiver.buildHelloBytes()
                    ));
                } catch (RuntimeException e) {
                    LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] Failed sending OP_HELLO on join: " + e.getMessage(), e);
                }
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> applier.onDisconnect());
        LOGGER.info("[GoldLeaf-Net] Fabric client initialized (channel=" + GlEntV4ClientReceiver.CHANNEL
                + ", enabled=" + config.enabled() + ").");
    }

    private static void registerPayloadTypes() {
        try {
            PayloadTypeRegistry.serverboundPlay().register(GoldLeafRawPayload.ENT_V4_TYPE, GoldLeafRawPayload.ENT_V4_CODEC);
        } catch (IllegalArgumentException alreadyRegistered) {
            LOGGER.log(Level.FINE, "[GoldLeaf-Net] Serverbound payload already registered", alreadyRegistered);
        }
        try {
            PayloadTypeRegistry.clientboundPlay().register(GoldLeafRawPayload.ENT_V4_TYPE, GoldLeafRawPayload.ENT_V4_CODEC);
        } catch (IllegalArgumentException alreadyRegistered) {
            LOGGER.log(Level.FINE, "[GoldLeaf-Net] Clientbound payload already registered", alreadyRegistered);
        }
    }

    private void sendPayloadToServer(byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        try {
            ClientPlayNetworking.send(new GoldLeafRawPayload(GoldLeafRawPayload.ENT_V4_TYPE, data));
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] Failed sending payload on "
                    + GlEntV4ClientReceiver.CHANNEL + ": " + e.getMessage(), e);
        }
    }
}
