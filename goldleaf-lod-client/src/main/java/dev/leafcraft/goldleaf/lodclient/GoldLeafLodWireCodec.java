package dev.leafcraft.goldleaf.lodclient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/**
 * Client-side wire codec mirroring {@code dev.leafcraft.goldleaf.lod.GoldLeafLodWireCodec}
 * for {@code goldleaf:lod_v1} ({@code goldleaf-ADR-052}).
 */
public final class GoldLeafLodWireCodec {

    public static final String CHANNEL_ID = "goldleaf:lod_v1";
    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_WIRE_PAYLOAD_BYTES = 1024 * 1024;
    public static final int MAX_REQUEST_BATCH_LIMIT = 128;
    public static final int MAX_SECTION_COUNT = 128;
    public static final int MAX_SECTION_PAYLOAD_BYTES = 128 * 1024;
    public static final int MAX_BIOME_KEYS = 256;
    public static final int MAX_STRING_BYTES = 256;
    public static final int LIGHT_NIBBLE_BYTES = 2048;

    public static final byte OP_HELLO = 0x01;
    public static final byte OP_SESSION_CONFIG = 0x02;
    public static final byte OP_CHUNK_REQUEST_BATCH = 0x03;
    public static final byte OP_CHUNK_DATA = 0x04;
    public static final byte OP_CHUNK_STATUS_BATCH = 0x05;
    public static final byte OP_CHUNK_INVALIDATE = 0x06;
    public static final byte OP_CANCEL_REQUESTS = 0x07;

    public static final int CAP_LCA_V3_RAW = 1 << 0;
    public static final int CAP_VANILLA_SECTIONS = 1 << 1;
    public static final int CAP_REALTIME_DELTA = 1 << 2;
    public static final int CAP_DISTANT_GEN = 1 << 3;
    public static final int CAP_SYNC_ON_LOAD = 1 << 4;
    public static final int CAP_CLIENT_VOXY = 1 << 8;
    public static final int CAP_CLIENT_DH = 1 << 9;

    public static final byte FORMAT_LCA_V3_RAW = 0x01;
    public static final byte FORMAT_VANILLA_SECTIONS = 0x02;

    public static final byte DATA_FLAG_SURFACE_ONLY = 1 << 0;
    public static final byte DATA_FLAG_DISTANT_GENERATED = 1 << 1;
    public static final byte DATA_FLAG_HAS_SKYLIGHT = 1 << 2;

    public static final byte BLOCK_KIND_EMPTY_AIR = 0x00;
    public static final byte BLOCK_KIND_UNIFORM_STATE = 0x01;
    public static final byte BLOCK_KIND_LCA_V3_FRAME = 0x02;
    public static final byte BLOCK_KIND_VANILLA_PALETTED = 0x03;

    public static final byte LIGHT_KIND_ABSENT = 0x00;
    public static final byte LIGHT_KIND_EMPTY_ZERO = 0x01;
    public static final byte LIGHT_KIND_FULL_15 = 0x02;
    public static final byte LIGHT_KIND_RAW_2048 = 0x03;

    public static final byte STATUS_UNCHANGED = 0x01;
    public static final byte STATUS_MISSING = 0x02;
    public static final byte STATUS_QUEUED_GEN = 0x03;
    public static final byte STATUS_OUT_OF_BOUNDS = 0x04;
    public static final byte STATUS_RATE_LIMITED = 0x05;
    public static final byte STATUS_UNLIT_SKIPPED = 0x06;

    private GoldLeafLodWireCodec() {
    }

    public record HelloPayload(
        int protocolVersion,
        int capabilities,
        int desiredRadiusChunks,
        int maxInflight,
        long blockStateRegistryHash64
    ) {
    }

    public record SessionConfigPayload(
        int protocolVersion,
        int negotiatedCapabilities,
        byte preferredFormat,
        String worldId,
        int minSectionY,
        int sectionCount,
        boolean hasSkyLight,
        int maxRadiusChunks,
        int maxInflightPerPlayer,
        int maxBatchSize,
        int maxRequestsPerSecond,
        boolean distantGenAllowed,
        boolean realtimeUpdatesEnabled,
        boolean surfaceOnly,
        long serverRegistryHash64,
        long sessionGen
    ) {
    }

    public record ChunkRequestEntry(int chunkX, int chunkZ, byte detailHint, long clientEpoch) {
    }

    public record ChunkRequestBatch(long sessionGen, List<ChunkRequestEntry> entries) {
    }

    public record SectionBiomePayload(int[] biomeKeyIndices, byte @Nullable [] cellIndices64) {
        public boolean isUniform() {
            return this.biomeKeyIndices.length <= 1 || this.cellIndices64 == null;
        }
    }

    public record SectionLodPayload(
        int sectionY,
        byte blockKind,
        int uniformStateId,
        byte @Nullable [] blockPayload,
        SectionBiomePayload biomes,
        byte skyLightKind,
        byte @Nullable [] skyLightBytes,
        byte blockLightKind,
        byte @Nullable [] blockLightBytes
    ) {
    }

    public record ChunkDataFrame(
        long sessionGen,
        int chunkX,
        int chunkZ,
        long epoch,
        byte format,
        byte flags,
        int minSectionY,
        List<String> biomeKeys,
        List<SectionLodPayload> sections
    ) {
    }

    public record ChunkStatusEntry(int chunkX, int chunkZ, byte status, long serverEpoch) {
    }

    public record ChunkStatusBatch(long sessionGen, List<ChunkStatusEntry> entries) {
    }

    public record ChunkInvalidateBatch(long sessionGen, List<ChunkStatusEntry> entries) {
    }

    public record CancelRequestsPayload(long newSessionGen) {
    }

    public static byte peekOpcode(final byte @Nullable [] payload) {
        return (payload == null || payload.length == 0) ? 0 : payload[0];
    }

    public static byte[] encodeHello(final HelloPayload hello) {
        Objects.requireNonNull(hello, "hello");
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(25);
            final DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(OP_HELLO);
            out.writeInt(hello.protocolVersion());
            out.writeInt(hello.capabilities());
            out.writeInt(hello.desiredRadiusChunks());
            out.writeInt(hello.maxInflight());
            out.writeLong(hello.blockStateRegistryHash64());
            return baos.toByteArray();
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static @Nullable SessionConfigPayload decodeSessionConfig(final byte @Nullable [] bytes) {
        if (bytes == null || bytes.length < 48 || bytes[0] != OP_SESSION_CONFIG) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes, 1, bytes.length - 1))) {
            final int version = in.readInt();
            final int caps = in.readInt();
            final byte format = in.readByte();
            final String worldId = readUtf8(in);
            if (worldId == null) {
                return null;
            }
            final int minSectionY = in.readInt();
            final int sectionCount = in.readInt();
            final boolean hasSkyLight = in.readBoolean();
            final int maxRadius = in.readInt();
            final int maxInflight = in.readInt();
            final int maxBatch = in.readInt();
            final int maxReqPerSec = in.readInt();
            final boolean distantGen = in.readBoolean();
            final boolean realtime = in.readBoolean();
            final boolean surfaceOnly = in.readBoolean();
            final long regHash = in.readLong();
            final long sessionGen = in.readLong();
            if (in.available() != 0 || version <= 0 || sectionCount < 1 || sectionCount > MAX_SECTION_COUNT
                || maxRadius < 1 || maxInflight < 1 || maxBatch < 1 || maxBatch > MAX_REQUEST_BATCH_LIMIT) {
                return null;
            }
            return new SessionConfigPayload(
                version, caps, format, worldId, minSectionY, sectionCount, hasSkyLight,
                maxRadius, maxInflight, maxBatch, maxReqPerSec, distantGen, realtime, surfaceOnly,
                regHash, sessionGen
            );
        } catch (final IOException ex) {
            return null;
        }
    }

    public static byte[] encodeChunkRequestBatch(final ChunkRequestBatch batch) {
        Objects.requireNonNull(batch, "batch");
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(11 + batch.entries().size() * 17);
            final DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(OP_CHUNK_REQUEST_BATCH);
            out.writeLong(batch.sessionGen());
            out.writeShort(batch.entries().size());
            for (final ChunkRequestEntry e : batch.entries()) {
                out.writeInt(e.chunkX());
                out.writeInt(e.chunkZ());
                out.writeByte(e.detailHint());
                out.writeLong(e.clientEpoch());
            }
            return baos.toByteArray();
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static @Nullable ChunkDataFrame decodeChunkData(final byte @Nullable [] bytes) {
        if (bytes == null || bytes.length < 35 || bytes.length > MAX_WIRE_PAYLOAD_BYTES || bytes[0] != OP_CHUNK_DATA) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes, 1, bytes.length - 1))) {
            final long sessionGen = in.readLong();
            final int cx = in.readInt();
            final int cz = in.readInt();
            final long epoch = in.readLong();
            final byte format = in.readByte();
            final byte flags = in.readByte();
            final int minSectionY = in.readInt();
            if (format != FORMAT_LCA_V3_RAW && format != FORMAT_VANILLA_SECTIONS) {
                return null;
            }
            final int biomeKeyCount = in.readUnsignedShort();
            if (biomeKeyCount > MAX_BIOME_KEYS) {
                return null;
            }
            final List<String> biomeKeys = new ArrayList<>(biomeKeyCount);
            for (int i = 0; i < biomeKeyCount; i++) {
                final String key = readUtf8(in);
                if (key == null) {
                    return null;
                }
                biomeKeys.add(key);
            }
            final int sectionCount = in.readUnsignedShort();
            if (sectionCount > MAX_SECTION_COUNT) {
                return null;
            }
            final List<SectionLodPayload> sections = new ArrayList<>(sectionCount);
            for (int i = 0; i < sectionCount; i++) {
                final int sectionY = in.readInt();
                final byte blockKind = in.readByte();
                int uniformStateId = 0;
                byte[] blockPayload = null;
                switch (blockKind) {
                    case BLOCK_KIND_EMPTY_AIR -> {
                    }
                    case BLOCK_KIND_UNIFORM_STATE -> uniformStateId = in.readInt();
                    case BLOCK_KIND_LCA_V3_FRAME, BLOCK_KIND_VANILLA_PALETTED -> {
                        final int len = in.readInt();
                        if (len <= 0 || len > MAX_SECTION_PAYLOAD_BYTES || len > in.available()) {
                            return null;
                        }
                        blockPayload = new byte[len];
                        in.readFully(blockPayload);
                    }
                    default -> {
                        return null;
                    }
                }
                final int bPalLen = in.readUnsignedByte();
                final SectionBiomePayload biomes;
                if (bPalLen == 0) {
                    biomes = new SectionBiomePayload(new int[0], null);
                } else if (bPalLen == 1) {
                    final int idx = in.readUnsignedShort();
                    if (biomeKeyCount > 0 && idx >= biomeKeyCount) {
                        return null;
                    }
                    biomes = new SectionBiomePayload(new int[] {idx}, null);
                } else {
                    if (bPalLen > 64) {
                        return null;
                    }
                    final int[] pal = new int[bPalLen];
                    for (int p = 0; p < bPalLen; p++) {
                        final int idx = in.readUnsignedShort();
                        if (biomeKeyCount > 0 && idx >= biomeKeyCount) {
                            return null;
                        }
                        pal[p] = idx;
                    }
                    if (in.available() < 64) {
                        return null;
                    }
                    final byte[] cells = new byte[64];
                    in.readFully(cells);
                    biomes = new SectionBiomePayload(pal, cells);
                }
                final byte skyKind = in.readByte();
                final byte[] skyBytes = readLight(in, skyKind);
                if ((skyKind == LIGHT_KIND_RAW_2048 && skyBytes == null)
                    || skyKind < LIGHT_KIND_ABSENT || skyKind > LIGHT_KIND_RAW_2048) {
                    return null;
                }
                final byte blkKind = in.readByte();
                final byte[] blkBytes = readLight(in, blkKind);
                if ((blkKind == LIGHT_KIND_RAW_2048 && blkBytes == null)
                    || blkKind < LIGHT_KIND_ABSENT || blkKind > LIGHT_KIND_RAW_2048) {
                    return null;
                }
                sections.add(new SectionLodPayload(
                    sectionY, blockKind, uniformStateId, blockPayload, biomes,
                    skyKind, skyBytes, blkKind, blkBytes
                ));
            }
            if (in.available() != 0) {
                return null;
            }
            return new ChunkDataFrame(sessionGen, cx, cz, epoch, format, flags, minSectionY, biomeKeys, sections);
        } catch (final IOException ex) {
            return null;
        }
    }

    public static @Nullable ChunkStatusBatch decodeStatusBatch(final byte @Nullable [] bytes) {
        final List<ChunkStatusEntry> list = decodeStatusLikeBatch(bytes, OP_CHUNK_STATUS_BATCH);
        return list == null ? null : new ChunkStatusBatch(readLongBE(bytes, 1), list);
    }

    public static @Nullable ChunkInvalidateBatch decodeInvalidateBatch(final byte @Nullable [] bytes) {
        final List<ChunkStatusEntry> list = decodeStatusLikeBatch(bytes, OP_CHUNK_INVALIDATE);
        return list == null ? null : new ChunkInvalidateBatch(readLongBE(bytes, 1), list);
    }

    public static byte[] encodeCancelRequests(final CancelRequestsPayload cancel) {
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(9);
            final DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(OP_CANCEL_REQUESTS);
            out.writeLong(cancel.newSessionGen());
            return baos.toByteArray();
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static long computeRegistryHash64(final Iterable<String> canonicalStateNames) {
        long hash = 0xCBF29CE484222325L;
        for (final String name : canonicalStateNames) {
            if (name != null) {
                for (int i = 0; i < name.length(); i++) {
                    hash ^= name.charAt(i);
                    hash *= 0x100000001B3L;
                }
            }
            hash ^= 0xFFL;
            hash *= 0x100000001B3L;
        }
        return hash;
    }

    private static @Nullable List<ChunkStatusEntry> decodeStatusLikeBatch(
        final byte @Nullable [] bytes,
        final byte expectedOpcode
    ) {
        if (bytes == null || bytes.length < 11 || bytes[0] != expectedOpcode) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes, 9, bytes.length - 9))) {
            final int count = in.readUnsignedShort();
            if (count == 0 || count > MAX_REQUEST_BATCH_LIMIT || in.available() != count * 17) {
                return null;
            }
            final List<ChunkStatusEntry> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                out.add(new ChunkStatusEntry(in.readInt(), in.readInt(), in.readByte(), in.readLong()));
            }
            return out;
        } catch (final IOException ex) {
            return null;
        }
    }

    private static byte @Nullable [] readLight(final DataInputStream in, final byte kind) throws IOException {
        if (kind != LIGHT_KIND_RAW_2048) {
            return null;
        }
        if (in.available() < LIGHT_NIBBLE_BYTES) {
            return null;
        }
        final byte[] buf = new byte[LIGHT_NIBBLE_BYTES];
        in.readFully(buf);
        return buf;
    }

    private static @Nullable String readUtf8(final DataInputStream in) throws IOException {
        final int len = in.readUnsignedShort();
        if (len > MAX_STRING_BYTES || len > in.available()) {
            return null;
        }
        final byte[] buf = new byte[len];
        in.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static long readLongBE(final byte[] b, final int off) {
        return (((long) b[off] & 0xFFL) << 56)
            | (((long) b[off + 1] & 0xFFL) << 48)
            | (((long) b[off + 2] & 0xFFL) << 40)
            | (((long) b[off + 3] & 0xFFL) << 32)
            | (((long) b[off + 4] & 0xFFL) << 24)
            | (((long) b[off + 5] & 0xFFL) << 16)
            | (((long) b[off + 6] & 0xFFL) << 8)
            | ((long) b[off + 7] & 0xFFL);
    }
}
