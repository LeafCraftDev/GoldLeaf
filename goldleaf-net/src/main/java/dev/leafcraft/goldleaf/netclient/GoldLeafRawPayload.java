package dev.leafcraft.goldleaf.netclient;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.Arrays;
import java.util.Objects;

/**
 * Raw byte-array {@link CustomPacketPayload} carrier for {@code goldleaf:ent_v4} shared across
 * Fabric and NeoForge client entrypoints ({@code goldleaf-ADR-063}).
 *
 * @governedBy goldleaf-ADR-063, ADR-115
 * @trace S-004
 */
public record GoldLeafRawPayload(
        CustomPacketPayload.Type<GoldLeafRawPayload> type,
        byte[] data
) implements CustomPacketPayload {

    private static final int MAX_PAYLOAD_BYTES = 8 * 1024 * 1024;
    public static final CustomPacketPayload.Type<GoldLeafRawPayload> ENT_V4_TYPE =
            new CustomPacketPayload.Type<>(Identifier.parse(GlEntV4ClientReceiver.CHANNEL));

    public static final StreamCodec<RegistryFriendlyByteBuf, GoldLeafRawPayload> ENT_V4_CODEC =
            StreamCodec.of(
                    (buf, msg) -> {
                        if (msg != null && msg.data() != null) {
                            buf.writeBytes(msg.data());
                        }
                    },
                    buf -> {
                        int readable = Math.max(0, Math.min(buf.readableBytes(), MAX_PAYLOAD_BYTES));
                        byte[] bytes = new byte[readable];
                        buf.readBytes(bytes);
                        if (buf.readableBytes() > 0) {
                            buf.skipBytes(buf.readableBytes());
                        }
                        return new GoldLeafRawPayload(ENT_V4_TYPE, bytes);
                    }
            );

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof GoldLeafRawPayload other)) {
            return false;
        }
        return Objects.equals(this.type, other.type) && Arrays.equals(this.data, other.data);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hashCode(this.type) + Arrays.hashCode(this.data);
    }

    @Override
    public String toString() {
        return "GoldLeafRawPayload[type=" + this.type + ", len=" + (this.data == null ? 0 : this.data.length) + "]";
    }
}
