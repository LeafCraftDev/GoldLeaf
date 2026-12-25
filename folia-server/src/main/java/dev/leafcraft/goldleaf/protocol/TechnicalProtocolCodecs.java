package dev.leafcraft.goldleaf.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 wire-format codecs and dirty-checked state helpers for opt-in technical client protocols
 * ({@code goldleaf-ADR-010} §2): {@code AppleSkin}, {@code Map World-ID} (Xaero/JourneyMap),
 * {@code Servux}, {@code Syncmatica}, and {@code Jade}.
 *
 * <p>All decoders are fail-closed: truncated, negative-length, or out-of-bounds payloads return
 * {@code null} rather than throwing uncaught exceptions or allocating unbounded buffers
 * ({@code S-004}, {@code ADR-102}).</p>
 *
 * @governedBy goldleaf-ADR-010, ADR-102
 * @trace REQ-RTP-S-004
 */
public final class TechnicalProtocolCodecs {

    public static final String CHANNEL_SERVUX_STRUCTURES = "servux:structures";
    public static final String CHANNEL_SYNCMATICA_MAIN = "syncmatica:main";
    public static final String CHANNEL_JADE_REQUEST = "jade:request_tile";
    public static final String CHANNEL_APPLESKIN_SATURATION = "appleskin:saturation_sync";
    public static final String CHANNEL_APPLESKIN_EXHAUSTION = "appleskin:exhaustion_sync";
    public static final String CHANNEL_XAERO_WORLD_ID = "xaerominimap:main";

    // Servux structure protocol packet types (VarInt + unnamed root CompoundTag)
    public static final int SERVUX_PACKET_C2S_METADATA_REQUEST = 1;
    public static final int SERVUX_PACKET_S2C_METADATA = 2;
    public static final int SERVUX_PACKET_C2S_STRUCTURE_DATA_REQUEST = 3;
    public static final int SERVUX_PACKET_S2C_STRUCTURE_DATA = 4;

    private static final int MAX_STRING_BYTES = 1024;
    private static final int MAX_SERVUX_STRUCTURES = 256;
    private static final int MAX_SERVUX_PIECES_PER_STRUCTURE = 64;
    private static final int MAX_JADE_METRICS = 32;
    private static final int MAX_SHORT_STRING_BYTES = 256;
    private static final long DEFAULT_MAX_NBT_BYTES = 262_144L;

    private TechnicalProtocolCodecs() {
    }

    // ---- AppleSkin (dirty-checked delta, zero allocations when unchanged) ----

    public static final class AppleSkinTracker {
        private float lastSaturation = Float.NaN;
        private float lastExhaustion = Float.NaN;

        public byte @Nullable [] encodeSaturationDelta(final float saturation) {
            if (!Float.isFinite(saturation) || Float.floatToRawIntBits(saturation) == Float.floatToRawIntBits(this.lastSaturation)) {
                return null;
            }
            this.lastSaturation = saturation;
            return encodeFloat(saturation);
        }

        public byte @Nullable [] encodeExhaustionDelta(final float exhaustion) {
            if (!Float.isFinite(exhaustion) || Float.floatToRawIntBits(exhaustion) == Float.floatToRawIntBits(this.lastExhaustion)) {
                return null;
            }
            this.lastExhaustion = exhaustion;
            return encodeFloat(exhaustion);
        }

        public void reset() {
            this.lastSaturation = Float.NaN;
            this.lastExhaustion = Float.NaN;
        }
    }

    public static byte[] encodeFloat(final float value) {
        return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putFloat(value).array();
    }

    public static @Nullable Float decodeFloat(final byte @Nullable [] payload) {
        if (payload == null || payload.length != 4) {
            return null;
        }
        final float val = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).getFloat();
        return Float.isFinite(val) ? val : null;
    }

    // ---- Map World-ID (Xaero / JourneyMap deterministic world/shard ID) ----

    public static int deterministicWorldId(final UUID worldUuid, final @Nullable String shardId) {
        Objects.requireNonNull(worldUuid, "worldUuid");
        final long hi = worldUuid.getMostSignificantBits();
        final long lo = worldUuid.getLeastSignificantBits();
        int hash = (int) (hi ^ (hi >>> 32) ^ lo ^ (lo >>> 32));
        if (shardId != null && !shardId.isEmpty()) {
            hash = 31 * hash + shardId.hashCode();
        }
        return hash;
    }

    public static byte[] encodeXaeroWorldId(final int worldId) {
        return ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
            .put((byte) 0) // Xaero level-id packet discriminator
            .putInt(worldId)
            .array();
    }

    public static @Nullable Integer decodeXaeroWorldId(final byte @Nullable [] payload) {
        if (payload == null || payload.length != 5 || payload[0] != 0) {
            return null;
        }
        return ByteBuffer.wrap(payload, 1, 4).order(ByteOrder.BIG_ENDIAN).getInt();
    }

    // ---- Servux Structure Query (bounded radius) ----

    public record ServuxStructureQuery(int protocolVersion, int centerChunkX, int centerChunkZ, int radiusChunks) {
    }

    public static byte[] encodeServuxStructureQuery(final ServuxStructureQuery query) {
        Objects.requireNonNull(query, "query");
        return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(query.protocolVersion())
            .putInt(query.centerChunkX())
            .putInt(query.centerChunkZ())
            .putInt(query.radiusChunks())
            .array();
    }

    public static @Nullable ServuxStructureQuery decodeServuxStructureQuery(
        final byte @Nullable [] payload,
        final int maxAllowedRadius
    ) {
        if (payload == null || payload.length != 16 || maxAllowedRadius < 1) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        final int version = buf.getInt();
        final int cx = buf.getInt();
        final int cz = buf.getInt();
        final int radius = buf.getInt();
        if (version < 1 || radius < 1 || radius > maxAllowedRadius) {
            return null;
        }
        return new ServuxStructureQuery(version, cx, cz, radius);
    }

    // ---- Jade Block/Entity Inspection Request (reach-bounded) ----

    public record JadeInspectRequest(int blockX, int blockY, int blockZ, int entityId) {
    }

    public static byte[] encodeJadeInspectRequest(final JadeInspectRequest request) {
        Objects.requireNonNull(request, "request");
        return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(request.blockX())
            .putInt(request.blockY())
            .putInt(request.blockZ())
            .putInt(request.entityId())
            .array();
    }

    public static @Nullable JadeInspectRequest decodeJadeInspectRequest(final byte @Nullable [] payload) {
        if (payload == null || payload.length != 16) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        return new JadeInspectRequest(buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt());
    }

    // ---- Syncmatica Placement Header (size-capped) ----

    public record SyncmaticaPlacementHeader(UUID placementId, String name, int fileBytes) {
    }

    public static byte[] encodeSyncmaticaHeader(final SyncmaticaPlacementHeader header) {
        Objects.requireNonNull(header, "header");
        final byte[] nameBytes = header.name().getBytes(StandardCharsets.UTF_8);
        if (nameBytes.length > MAX_STRING_BYTES) {
            throw new IllegalArgumentException("Syncmatica placement name exceeds " + MAX_STRING_BYTES + " UTF-8 bytes");
        }
        return ByteBuffer.allocate(16 + 4 + 4 + nameBytes.length).order(ByteOrder.BIG_ENDIAN)
            .putLong(header.placementId().getMostSignificantBits())
            .putLong(header.placementId().getLeastSignificantBits())
            .putInt(header.fileBytes())
            .putInt(nameBytes.length)
            .put(nameBytes)
            .array();
    }

    public static @Nullable SyncmaticaPlacementHeader decodeSyncmaticaHeader(
        final byte @Nullable [] payload,
        final int maxFileBytes
    ) {
        if (payload == null || payload.length < 24 || maxFileBytes < 1) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        final long msb = buf.getLong();
        final long lsb = buf.getLong();
        final int fileBytes = buf.getInt();
        final int nameLen = buf.getInt();
        if (fileBytes < 1 || fileBytes > maxFileBytes || nameLen < 1 || nameLen > MAX_STRING_BYTES || buf.remaining() != nameLen) {
            return null;
        }
        final byte[] nameBytes = new byte[nameLen];
        buf.get(nameBytes);
        return new SyncmaticaPlacementHeader(new UUID(msb, lsb), new String(nameBytes, StandardCharsets.UTF_8), fileBytes);
    }

    /**
     * Validates a Syncmatica schematic name against path traversal and control-character exploits
     * ({@code ADR-102}, {@code S-004}).
     */
    public static boolean isSafeSyncmaticaName(final @Nullable String name) {
        if (name == null || name.isBlank() || name.length() > MAX_SHORT_STRING_BYTES) {
            return false;
        }
        if (name.contains("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            final char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return false;
            }
        }
        return true;
    }

    // ---- Servux Structure Response & Real VarInt+NBT Framing ----

    public record ServuxStructureEntry(
        String structureId,
        int chunkX,
        int chunkZ,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        List<int[]> pieceBoxes
    ) {
        public ServuxStructureEntry {
            Objects.requireNonNull(structureId, "structureId");
            Objects.requireNonNull(pieceBoxes, "pieceBoxes");
        }
    }

    public record ServuxStructureResponse(
        int protocolVersion,
        int centerChunkX,
        int centerChunkZ,
        int radiusChunks,
        List<ServuxStructureEntry> structures
    ) {
        public ServuxStructureResponse {
            Objects.requireNonNull(structures, "structures");
        }
    }

    public static byte[] encodeServuxStructureResponse(final ServuxStructureResponse response) {
        Objects.requireNonNull(response, "response");
        final int count = Math.min(response.structures().size(), MAX_SERVUX_STRUCTURES);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + count * 48);
             DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(response.protocolVersion());
            out.writeInt(response.centerChunkX());
            out.writeInt(response.centerChunkZ());
            out.writeInt(response.radiusChunks());
            out.writeInt(count);
            for (int i = 0; i < count; i++) {
                final ServuxStructureEntry entry = response.structures().get(i);
                final byte[] idBytes = entry.structureId().getBytes(StandardCharsets.UTF_8);
                if (idBytes.length > MAX_SHORT_STRING_BYTES) {
                    throw new IllegalArgumentException("Structure ID exceeds " + MAX_SHORT_STRING_BYTES + " bytes");
                }
                out.writeShort(idBytes.length);
                out.write(idBytes);
                out.writeInt(entry.chunkX());
                out.writeInt(entry.chunkZ());
                out.writeInt(entry.minX());
                out.writeInt(entry.minY());
                out.writeInt(entry.minZ());
                out.writeInt(entry.maxX());
                out.writeInt(entry.maxY());
                out.writeInt(entry.maxZ());
                final int pieceCount = Math.min(entry.pieceBoxes().size(), MAX_SERVUX_PIECES_PER_STRUCTURE);
                out.writeShort(pieceCount);
                for (int p = 0; p < pieceCount; p++) {
                    final int[] box = entry.pieceBoxes().get(p);
                    if (box == null || box.length != 6) {
                        throw new IllegalArgumentException("Piece bounding box must contain 6 ints");
                    }
                    for (int coord : box) {
                        out.writeInt(coord);
                    }
                }
            }
            out.flush();
            return baos.toByteArray();
        } catch (final IOException e) {
            throw new IllegalStateException("Unexpected ByteArrayOutputStream error", e);
        }
    }

    public static @Nullable ServuxStructureResponse decodeServuxStructureResponse(final byte @Nullable [] payload) {
        if (payload == null || payload.length < 20) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        final int version = buf.getInt();
        final int cx = buf.getInt();
        final int cz = buf.getInt();
        final int radius = buf.getInt();
        final int count = buf.getInt();
        if (version < 1 || radius < 1 || count < 0 || count > MAX_SERVUX_STRUCTURES) {
            return null;
        }
        final List<ServuxStructureEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (buf.remaining() < 2) {
                return null;
            }
            final int idLen = Short.toUnsignedInt(buf.getShort());
            if (idLen < 1 || idLen > MAX_SHORT_STRING_BYTES || buf.remaining() < idLen + 34) {
                return null;
            }
            final byte[] idBytes = new byte[idLen];
            buf.get(idBytes);
            final int scx = buf.getInt();
            final int scz = buf.getInt();
            final int minX = buf.getInt();
            final int minY = buf.getInt();
            final int minZ = buf.getInt();
            final int maxX = buf.getInt();
            final int maxY = buf.getInt();
            final int maxZ = buf.getInt();
            final int pieceCount = Short.toUnsignedInt(buf.getShort());
            if (pieceCount > MAX_SERVUX_PIECES_PER_STRUCTURE || buf.remaining() < pieceCount * 24) {
                return null;
            }
            final List<int[]> pieces = new ArrayList<>(pieceCount);
            for (int p = 0; p < pieceCount; p++) {
                pieces.add(new int[] {
                    buf.getInt(), buf.getInt(), buf.getInt(),
                    buf.getInt(), buf.getInt(), buf.getInt()
                });
            }
            entries.add(new ServuxStructureEntry(
                new String(idBytes, StandardCharsets.UTF_8),
                scx, scz, minX, minY, minZ, maxX, maxY, maxZ,
                List.copyOf(pieces)
            ));
        }
        if (buf.hasRemaining()) {
            return null;
        }
        return new ServuxStructureResponse(version, cx, cz, radius, List.copyOf(entries));
    }

    /**
     * Real Servux VarInt packet-type + root {@link CompoundTag} wire frame used by MiniHUD / Servux
     * clients on {@code servux:structures}.
     */
    public record ServuxNbtPacket(int packetType, CompoundTag payload) {
        public ServuxNbtPacket {
            Objects.requireNonNull(payload, "payload");
        }
    }

    public static byte[] encodeServuxNbtPacket(final ServuxNbtPacket packet) {
        Objects.requireNonNull(packet, "packet");
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
             DataOutputStream out = new DataOutputStream(baos)) {
            writeVarInt(out, packet.packetType());
            NbtIo.writeAnyTag(packet.payload(), out);
            out.flush();
            return baos.toByteArray();
        } catch (final IOException e) {
            throw new IllegalStateException("Failed encoding Servux NBT packet", e);
        }
    }

    public static @Nullable ServuxNbtPacket decodeServuxNbtPacket(final byte @Nullable [] payload) {
        return decodeServuxNbtPacket(payload, DEFAULT_MAX_NBT_BYTES);
    }

    public static @Nullable ServuxNbtPacket decodeServuxNbtPacket(
        final byte @Nullable [] payload,
        final long maxNbtBytes
    ) {
        if (payload == null || payload.length < 2 || maxNbtBytes < 16L) {
            return null;
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(payload);
             DataInputStream in = new DataInputStream(bais)) {
            final Integer packetType = readVarIntSafe(in);
            if (packetType == null || packetType < 1 || packetType > 16 || bais.available() <= 0) {
                return null;
            }
            final Tag tag = NbtIo.readAnyTag(in, NbtAccounter.create(maxNbtBytes));
            if (tag == null || tag == EndTag.INSTANCE || !(tag instanceof CompoundTag compound)) {
                return null;
            }
            if (bais.available() != 0) {
                return null;
            }
            return new ServuxNbtPacket(packetType, compound);
        } catch (final Exception ignored) {
            // Fail-closed on truncated, corrupted, or oversized NBT payloads (S-004, ADR-102).
            return null;
        }
    }

    // ---- Jade Inspection Response ----

    public record JadeInspectResponse(
        int blockX,
        int blockY,
        int blockZ,
        int entityId,
        String targetId,
        boolean locked,
        Map<String, Integer> metrics
    ) {
        public JadeInspectResponse {
            Objects.requireNonNull(targetId, "targetId");
            Objects.requireNonNull(metrics, "metrics");
        }
    }

    public static byte[] encodeJadeInspectResponse(final JadeInspectResponse response) {
        Objects.requireNonNull(response, "response");
        final byte[] targetBytes = response.targetId().getBytes(StandardCharsets.UTF_8);
        if (targetBytes.length > MAX_SHORT_STRING_BYTES) {
            throw new IllegalArgumentException("Jade targetId exceeds " + MAX_SHORT_STRING_BYTES + " bytes");
        }
        final int metricCount = Math.min(response.metrics().size(), MAX_JADE_METRICS);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + targetBytes.length + metricCount * 24);
             DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(response.blockX());
            out.writeInt(response.blockY());
            out.writeInt(response.blockZ());
            out.writeInt(response.entityId());
            out.writeBoolean(response.locked());
            out.writeShort(targetBytes.length);
            out.write(targetBytes);
            out.writeByte(metricCount);
            int written = 0;
            for (final Map.Entry<String, Integer> entry : response.metrics().entrySet()) {
                if (written >= metricCount) {
                    break;
                }
                final byte[] keyBytes = entry.getKey().getBytes(StandardCharsets.UTF_8);
                if (keyBytes.length == 0 || keyBytes.length > MAX_SHORT_STRING_BYTES) {
                    throw new IllegalArgumentException("Invalid Jade metric key length");
                }
                out.writeShort(keyBytes.length);
                out.write(keyBytes);
                out.writeInt(entry.getValue() != null ? entry.getValue() : 0);
                written++;
            }
            out.flush();
            return baos.toByteArray();
        } catch (final IOException e) {
            throw new IllegalStateException("Unexpected ByteArrayOutputStream error", e);
        }
    }

    public static @Nullable JadeInspectResponse decodeJadeInspectResponse(final byte @Nullable [] payload) {
        if (payload == null || payload.length < 20) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        final int bx = buf.getInt();
        final int by = buf.getInt();
        final int bz = buf.getInt();
        final int entityId = buf.getInt();
        final byte lockedByte = buf.get();
        if (lockedByte != 0 && lockedByte != 1) {
            return null;
        }
        final int targetLen = Short.toUnsignedInt(buf.getShort());
        if (targetLen < 1 || targetLen > MAX_SHORT_STRING_BYTES || buf.remaining() < targetLen + 1) {
            return null;
        }
        final byte[] targetBytes = new byte[targetLen];
        buf.get(targetBytes);
        final int metricCount = Byte.toUnsignedInt(buf.get());
        if (metricCount > MAX_JADE_METRICS) {
            return null;
        }
        final Map<String, Integer> metrics = new LinkedHashMap<>(metricCount);
        for (int i = 0; i < metricCount; i++) {
            if (buf.remaining() < 2) {
                return null;
            }
            final int keyLen = Short.toUnsignedInt(buf.getShort());
            if (keyLen < 1 || keyLen > MAX_SHORT_STRING_BYTES || buf.remaining() < keyLen + 4) {
                return null;
            }
            final byte[] keyBytes = new byte[keyLen];
            buf.get(keyBytes);
            final int val = buf.getInt();
            metrics.put(new String(keyBytes, StandardCharsets.UTF_8), val);
        }
        if (buf.hasRemaining()) {
            return null;
        }
        return new JadeInspectResponse(
            bx, by, bz, entityId,
            new String(targetBytes, StandardCharsets.UTF_8),
            lockedByte == 1,
            Map.copyOf(metrics)
        );
    }

    // ---- Syncmatica Placement Ack ----

    public record SyncmaticaPlacementAck(
        UUID placementId,
        boolean accepted,
        int storedCount,
        String status
    ) {
        public SyncmaticaPlacementAck {
            Objects.requireNonNull(placementId, "placementId");
            Objects.requireNonNull(status, "status");
        }
    }

    public static byte[] encodeSyncmaticaAck(final SyncmaticaPlacementAck ack) {
        Objects.requireNonNull(ack, "ack");
        final byte[] statusBytes = ack.status().getBytes(StandardCharsets.UTF_8);
        if (statusBytes.length > MAX_SHORT_STRING_BYTES) {
            throw new IllegalArgumentException("Syncmatica status exceeds " + MAX_SHORT_STRING_BYTES + " bytes");
        }
        return ByteBuffer.allocate(16 + 1 + 4 + 2 + statusBytes.length).order(ByteOrder.BIG_ENDIAN)
            .putLong(ack.placementId().getMostSignificantBits())
            .putLong(ack.placementId().getLeastSignificantBits())
            .put((byte) (ack.accepted() ? 1 : 0))
            .putInt(ack.storedCount())
            .putShort((short) statusBytes.length)
            .put(statusBytes)
            .array();
    }

    public static @Nullable SyncmaticaPlacementAck decodeSyncmaticaAck(final byte @Nullable [] payload) {
        if (payload == null || payload.length < 23) {
            return null;
        }
        final ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        final long msb = buf.getLong();
        final long lsb = buf.getLong();
        final byte acceptedByte = buf.get();
        if (acceptedByte != 0 && acceptedByte != 1) {
            return null;
        }
        final int storedCount = buf.getInt();
        final int statusLen = Short.toUnsignedInt(buf.getShort());
        if (storedCount < 0 || statusLen < 1 || statusLen > MAX_SHORT_STRING_BYTES || buf.remaining() != statusLen) {
            return null;
        }
        final byte[] statusBytes = new byte[statusLen];
        buf.get(statusBytes);
        return new SyncmaticaPlacementAck(
            new UUID(msb, lsb),
            acceptedByte == 1,
            storedCount,
            new String(statusBytes, StandardCharsets.UTF_8)
        );
    }

    private static void writeVarInt(final DataOutputStream out, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            out.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte(value);
    }

    private static @Nullable Integer readVarIntSafe(final DataInputStream in) throws IOException {
        int numRead = 0;
        int result = 0;
        int read;
        do {
            read = in.read();
            if (read < 0) {
                return null;
            }
            result |= (read & 0x7F) << (7 * numRead);
            numRead++;
            if (numRead > 5) {
                return null;
            }
        } while ((read & 0x80) != 0);
        return result;
    }
}
