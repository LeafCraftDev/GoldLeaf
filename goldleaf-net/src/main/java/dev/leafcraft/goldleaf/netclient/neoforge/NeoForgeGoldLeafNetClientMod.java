package dev.leafcraft.goldleaf.netclient.neoforge;

import dev.leafcraft.goldleaf.netclient.GlEntV4ClientReceiver;
import dev.leafcraft.goldleaf.netclient.GlEntV4ClientReceiver.ClientWireConfig;
import dev.leafcraft.goldleaf.netclient.GoldLeafRawPayload;
import dev.leafcraft.goldleaf.netclient.MinecraftGlEntV4Applier;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.neoforged.bus.api.Event;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.handling.IPayloadHandler;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * NeoForge client entrypoint for {@code goldleaf-net}, registering optional bidirectional
 * {@code goldleaf:ent_v4} payloads and dispatching {@code OP_HELLO} v4 on server login
 * ({@code goldleaf-ADR-063}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * @governedBy goldleaf-ADR-063, ADR-115
 * @trace S-002, S-004, S-005
 */
@Mod("goldleaf_net")
public final class NeoForgeGoldLeafNetClientMod {

    private static final Logger LOGGER = Logger.getLogger(NeoForgeGoldLeafNetClientMod.class.getName());

    private final ClientWireConfig config = ClientWireConfig.loadDefault();
    private final GlEntV4ClientReceiver receiver = new GlEntV4ClientReceiver();
    private final MinecraftGlEntV4Applier applier = new MinecraftGlEntV4Applier(receiver);

    public NeoForgeGoldLeafNetClientMod() {
        registerPlayPayload();
        registerConnectionListeners();
        LOGGER.info("[GoldLeaf-Net] NeoForge client initialized (channel=" + GlEntV4ClientReceiver.CHANNEL
                + ", enabled=" + config.enabled() + ").");
    }

    private void registerPlayPayload() {
        IPayloadHandler<GoldLeafRawPayload> handler = (msg, context) -> {
            if (!config.enabled() || msg == null || msg.data() == null) {
                return;
            }
            if (context != null && context.player() instanceof net.minecraft.server.level.ServerPlayer) {
                return;
            }
            applier.enqueueInboundFrame(msg.data(), this::sendPayloadToServer);
        };
        try {
            synchronized (PayloadRegistrar.class) {
                new PayloadRegistrar("1")
                        .optional()
                        .playBidirectional(
                                GoldLeafRawPayload.ENT_V4_TYPE,
                                GoldLeafRawPayload.ENT_V4_CODEC,
                                handler,
                                handler
                        );
            }
        } catch (RuntimeException t) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] NeoForge PayloadRegistrar failed: " + t.getMessage(), t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void registerConnectionListeners() {
        try {
            Class<? extends Event> loginCls = (Class<? extends Event>) Class.forName(
                    "net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent$LoggingIn"
            );
            Consumer loginListener = this::sendHelloOnJoin;
            NeoForge.EVENT_BUS.addListener(loginCls, loginListener);

            Class<? extends Event> logoutCls = (Class<? extends Event>) Class.forName(
                    "net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent$LoggingOut"
            );
            Consumer logoutListener = event -> applier.onDisconnect();
            NeoForge.EVENT_BUS.addListener(logoutCls, logoutListener);
        } catch (ReflectiveOperationException | RuntimeException t) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] NeoForge ClientPlayerNetworkEvent registration failed: " + t.getMessage(), t);
        }
    }

    @SuppressWarnings("unchecked")
    private static void registerAdHocChannel(Object connection) {
        if (connection == null) {
            return;
        }
        try {
            Class<?> attrCls = Class.forName("net.neoforged.neoforge.network.registration.ChannelAttributes");
            for (Method m : attrCls.getMethods()) {
                if ("getOrCreateAdHocChannels".equals(m.getName()) && m.getParameterCount() == 1) {
                    Object setObj = m.invoke(null, connection);
                    if (setObj instanceof Collection<?> col) {
                        ((Collection<Object>) col).add(GoldLeafRawPayload.ENT_V4_TYPE.id());
                    }
                    break;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException t) {
            LOGGER.log(Level.FINE, "[GoldLeaf-Net] Optional ChannelAttributes ad-hoc setup skipped", t);
        }
    }

    private void sendHelloOnJoin(Object loginEvent) {
        if (!config.enabled() || loginEvent == null) {
            return;
        }
        try {
            Method getConn = loginEvent.getClass().getMethod("getConnection");
            Object connection = getConn.invoke(loginEvent);
            if (connection != null) {
                registerAdHocChannel(connection);
                ServerboundCustomPayloadPacket helloPkt = new ServerboundCustomPayloadPacket(
                        new GoldLeafRawPayload(GoldLeafRawPayload.ENT_V4_TYPE, GlEntV4ClientReceiver.buildHelloBytes())
                );
                for (Method m : connection.getClass().getMethods()) {
                    if ("send".equals(m.getName()) && m.getParameterCount() == 1) {
                        m.invoke(connection, helloPkt);
                        break;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException t) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] Failed sending NeoForge OP_HELLO on join: " + t.getMessage(), t);
        }
    }

    private void sendPayloadToServer(byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getConnection() != null) {
                mc.getConnection().send(
                        new ServerboundCustomPayloadPacket(new GoldLeafRawPayload(GoldLeafRawPayload.ENT_V4_TYPE, data))
                );
            }
        } catch (RuntimeException t) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-Net S-004] Failed sending NeoForge payload on "
                    + GlEntV4ClientReceiver.CHANNEL + ": " + t.getMessage(), t);
        }
    }
}
