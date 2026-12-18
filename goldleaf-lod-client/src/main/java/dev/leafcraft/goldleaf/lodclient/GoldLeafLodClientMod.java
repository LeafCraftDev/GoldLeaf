package dev.leafcraft.goldleaf.lodclient;

import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin Fabric {@code 26.3} client companion mod bridging GoldLeaf's zero-copy {@code goldleaf:lod_v1}
 * channel directly into unmodified Voxy and/or unmodified Distant Horizons ({@code goldleaf-ADR-052}).
 */
public final class GoldLeafLodClientMod implements ClientModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafLodClientMod.class);

    public record RawLodPayload(byte[] data) implements CustomPacketPayload {
        public static final Type<RawLodPayload> TYPE =
            new Type<>(Identifier.parse(GoldLeafLodWireCodec.CHANNEL_ID));

        public static final StreamCodec<FriendlyByteBuf, RawLodPayload> CODEC =
            StreamCodec.of(
                (buf, payload) -> buf.writeBytes(payload.data()),
                buf -> {
                    final int readable = buf.readableBytes();
                    if (readable <= 0 || readable > GoldLeafLodWireCodec.MAX_WIRE_PAYLOAD_BYTES) {
                        buf.skipBytes(readable);
                        return new RawLodPayload(new byte[0]);
                    }
                    final byte[] bytes = new byte[readable];
                    buf.readBytes(bytes);
                    return new RawLodPayload(bytes);
                }
            );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    private GoldLeafLodClientSession session;
    private volatile boolean handshakeDispatched;
    private int joinTicksWaited;

    @Override
    public void onInitializeClient() {
        PayloadTypeRegistry.serverboundPlay().register(RawLodPayload.TYPE, RawLodPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(RawLodPayload.TYPE, RawLodPayload.CODEC);

        final List<LodChunkSink> sinks = List.of(new VoxyLodSink(), new DistantHorizonsLodSink());
        this.session = new GoldLeafLodClientSession(sinks, bytes -> {
            final Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getConnection() != null) {
                try {
                    ClientPlayNetworking.send(new RawLodPayload(bytes));
                } catch (final Throwable t) {
                    LOGGER.warn("[GoldLeaf-Lod] Failed to send payload on '{}'", GoldLeafLodWireCodec.CHANNEL_ID, t);
                }
            }
        });

        ClientPlayNetworking.registerGlobalReceiver(RawLodPayload.TYPE, (payload, context) -> {
            if (payload.data().length == 0) {
                return;
            }
            this.session.onServerPayload(context.client().level, payload.data());
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            // Do not read player.chunkPosition() inside JOIN: ClientboundPlayerPositionPacket
            // has not updated the client player away from (0, 0, 0) yet. Dispatch on tick instead.
            this.handshakeDispatched = false;
            this.joinTicksWaited = 0;
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            this.handshakeDispatched = false;
            this.joinTicksWaited = 0;
            this.session.onDisconnect();
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onEndClientTick);
        LOGGER.info("[GoldLeaf-Lod] Companion client initialized on channel '{}'", GoldLeafLodWireCodec.CHANNEL_ID);
    }

    private void onEndClientTick(final Minecraft client) {
        if (client.player == null || client.level == null) {
            return;
        }
        final int px = client.player.chunkPosition().x();
        final int pz = client.player.chunkPosition().z();
        if (!this.handshakeDispatched && client.getConnection() != null) {
            if (px != 0 || pz != 0 || this.joinTicksWaited >= 2) {
                this.handshakeDispatched = true;
                this.session.startHandshake(px, pz);
            } else {
                this.joinTicksWaited++;
                return;
            }
        }
        final int viewDist = client.options.getEffectiveRenderDistance();
        this.session.onClientTick(
            client.level,
            px,
            pz,
            viewDist,
            client.player.getYRot()
        );
    }
}
