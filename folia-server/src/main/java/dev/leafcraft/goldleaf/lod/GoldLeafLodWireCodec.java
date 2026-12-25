package dev.leafcraft.goldleaf.lod;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Platform-neutral binary wire codec for GoldLeaf's unified zero-copy {@code .lca} LOD supply
 * channel ({@code goldleaf:lod_v1}), serving Voxy and Distant Horizons companion clients without
 * server-side LOD transcoding ({@code goldleaf-ADR-052}).
 *
 * <p>Every decode path validates lengths, array bounds, and version/opcode markers fail-closed
 * ({@code S-004}), returning {@code null} on malformed or truncated input.</p>
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-004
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

    // Opcodes
    public static final byte OP_HELLO = 0x01;
    public static final byte OP_SESSION_CONFIG = 0x02;
    public static final byte OP_CHUNK_REQUEST_BATCH = 0x03;
    public static final byte OP_CHUNK_DATA = 0x04;
    public static final byte OP_CHUNK_STATUS_BATCH = 0x05;
    public static final byte OP_CHUNK_INVALIDATE = 0x06;
    public static final byte OP_CANCEL_REQUESTS = 0x07;

    // Negotiated capability bits
    public static final int CAP_LCA_V3_RAW = 1 << 0;
    public static final int CAP_VANILLA_SECTIONS = 1 << 1;
    public static final int CAP_REALTIME_DELTA = 1 << 2;
    public static final int CAP_DISTANT_GEN = 1 << 3;
    public static final int CAP_SYNC_ON_LOAD = 1 << 4;
    public static final int CAP_CLIENT_VOXY = 1 << 8;
    public static final int CAP_CLIENT_DH = 1 << 9;

    // Payload formats inside OP_CHUNK_DATA
    public static final byte FORMAT_LCA_V3_RAW = 0x01;
    public static final byte FORMAT_VANILLA_SECTIONS = 0x02;

    // Chunk data flags
    public static final byte DATA_FLAG_SURFACE_ONLY = 1 << 0;
    public static final byte DATA_FLAG_DISTANT_GENERATED = 1 << 1;
    public static final byte DATA_FLAG_HAS_SKYLIGHT = 1 << 2;

    // Per-section block encoding kinds inside FORMAT_LCA_V3_RAW
    public static final byte BLOCK_KIND_EMPTY_AIR = 0x00;
    public static final byte BLOCK_KIND_UNIFORM_STATE = 0x01;
    public static final byte BLOCK_KIND_LCA_V3_FRAME = 0x02;
    public static final byte BLOCK_KIND_VANILLA_PALETTED = 0x03;

    // Per-section light encoding kinds
    public static final byte LIGHT_KIND_ABSENT = 0x00;
    public static final byte LIGHT_KIND_EMPTY_ZERO = 0x01;
    public static final byte LIGHT_KIND_FULL_15 = 0x02;
    public static final byte LIGHT_KIND_RAW_2048 = 0x03;

    // Chunk status codes inside OP_CHUNK_STATUS_BATCH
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
        public static SectionBiomePayload uniform(final int biomeKeyIndex) {
            return new SectionBiomePayload(new int[] {biomeKeyIndex}, null);
        }

        public boolean isUniform() {
            return this.biomeKeyIndices.length <= 1 || this.cellIndices64 == null;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof SectionBiomePayload other)) {
                return false;
            }
            return Arrays.equals(this.biomeKeyIndices, other.biomeKeyIndices)
                && Arrays.equals(this.cellIndices64, other.cellIndices64);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(this.biomeKeyIndices) + Arrays.hashCode(this.cellIndices64);
        }

        @Override
        public String toString() {
            return "SectionBiomePayload[biomeKeyIndices=" + Arrays.toString(this.biomeKeyIndices)
                + ", cellIndices64=" + Arrays.toString(this.cellIndices64) + "]";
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
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof SectionLodPayload other)) {
                return false;
            }
            return this.sectionY == other.sectionY
                && this.blockKind == other.blockKind
                && this.uniformStateId == other.uniformStateId
                && this.skyLightKind == other.skyLightKind
                && this.blockLightKind == other.blockLightKind
                && Arrays.equals(this.blockPayload, other.blockPayload)
                && Objects.equals(this.biomes, other.biomes)
                && Arrays.equals(this.skyLightBytes, other.skyLightBytes)
                && Arrays.equals(this.blockLightBytes, other.blockLightBytes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.sectionY, this.blockKind, this.uniformStateId,
                this.biomes, this.skyLightKind, this.blockLightKind
            );
            result = 31 * result + Arrays.hashCode(this.blockPayload);
            result = 31 * result + Arrays.hashCode(this.skyLightBytes);
            return 31 * result + Arrays.hashCode(this.blockLightBytes);
        }

        @Override
        public String toString() {
            return "SectionLodPayload[sectionY=" + this.sectionY
                + ", blockKind=" + this.blockKind
                + ", uniformStateId=" + this.uniformStateId
                + ", blockPayload=" + Arrays.toString(this.blockPayload)
                + ", biomes=" + this.biomes
                + ", skyLightKind=" + this.skyLightKind
                + ", skyLightBytes=" + Arrays.toString(this.skyLightBytes)
                + ", blockLightKind=" + this.blockLightKind
                + ", blockLightBytes=" + Arrays.toString(this.blockLightBytes) + "]";
        }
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
        if (payload == null || payload.length == 0) {
            return 0;
        }
        return payload[0];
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
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static @Nullable HelloPayload decodeHello(final byte @Nullable [] bytes) {
        if (bytes == null || bytes.length != 25 || bytes[0] != OP_HELLO) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes, 1, bytes.length - 1))) {
            final int version = in.readInt();
            final int caps = in.readInt();
            final int radius = in.readInt();
            final int maxInflight = in.readInt();
            final long regHash = in.readLong();
            if (version <= 0 || radius < 0 || maxInflight < 0) {
                return null;
            }
            return new HelloPayload(version, caps, radius, maxInflight, regHash);
        } catch (final IOException ex) {
            return null;
        }
    }

    public static byte[] encodeSessionConfig(final SessionConfigPayload cfg) {
        Objects.requireNonNull(cfg, "cfg");
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(96);
            final DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(OP_SESSION_CONFIG);
            out.writeInt(cfg.protocolVersion());
            out.writeInt(cfg.negotiatedCapabilities());
            out.writeByte(cfg.preferredFormat());
            writeUtf8(out, cfg.worldId());
            out.writeInt(cfg.minSectionY());
            out.writeInt(cfg.sectionCount());
            out.writeBoolean(cfg.hasSkyLight());
            out.writeInt(cfg.maxRadiusChunks());
            out.writeInt(cfg.maxInflightPerPlayer());
            out.writeInt(cfg.maxBatchSize());
            out.writeInt(cfg.maxRequestsPerSecond());
            out.writeBoolean(cfg.distantGenAllowed());
            out.writeBoolean(cfg.realtimeUpdatesEnabled());
            out.writeBoolean(cfg.surfaceOnly());
            out.writeLong(cfg.serverRegistryHash64());
            out.writeLong(cfg.sessionGen());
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
        if (batch.entries().size() > MAX_REQUEST_BATCH_LIMIT) {
            throw new IllegalArgumentException("Request batch exceeds cap: " + batch.entries().size());
        }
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

    public static @Nullable ChunkRequestBatch decodeChunkRequestBatch(
        final byte @Nullable [] bytes,
        final int maxBatchSize
    ) {
        if (bytes == null || bytes.length < 11 || bytes[0] != OP_CHUNK_REQUEST_BATCH) {
            return null;
        }
        final int effectiveCap = Math.min(Math.max(1, maxBatchSize), MAX_REQUEST_BATCH_LIMIT);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes, 1, bytes.length - 1))) {
            final long sessionGen = in.readLong();
            final int count = in.readUnsignedShort();
            if (count == 0 || count > effectiveCap) {
                return null;
            }
            if (in.available() != count * 17) {
                return null;
            }
            final List<ChunkRequestEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final int cx = in.readInt();
                final int cz = in.readInt();
                final byte detail = in.readByte();
                final long epoch = in.readLong();
                entries.add(new ChunkRequestEntry(cx, cz, detail, epoch));
            }
            return new ChunkRequestBatch(sessionGen, entries);
        } catch (final IOException ex) {
            return null;
        }
    }

    public static byte[] encodeChunkData(final ChunkDataFrame frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.sections().size() > MAX_SECTION_COUNT) {
            throw new IllegalArgumentException("Too many LOD sections: " + frame.sections().size());
        }
        if (frame.biomeKeys().size() > MAX_BIOME_KEYS) {
            throw new IllegalArgumentException("Too many biome keys: " + frame.biomeKeys().size());
        }
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
            final DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(OP_CHUNK_DATA);
            out.writeLong(frame.sessionGen());
            out.writeInt(frame.chunkX());
            out.writeInt(frame.chunkZ());
            out.writeLong(frame.epoch());
            out.writeByte(frame.format());
            out.writeByte(frame.flags());
            out.writeInt(frame.minSectionY());

            out.writeShort(frame.biomeKeys().size());
            for (final String key : frame.biomeKeys()) {
                writeUtf8(out, key);
            }

            out.writeShort(frame.sections().size());
            for (final SectionLodPayload sec : frame.sections()) {
                out.writeInt(sec.sectionY());
                out.writeByte(sec.blockKind());
                if (sec.blockKind() == BLOCK_KIND_UNIFORM_STATE) {
                    out.writeInt(sec.uniformStateId());
                } else if (sec.blockKind() == BLOCK_KIND_LCA_V3_FRAME || sec.blockKind() == BLOCK_KIND_VANILLA_PALETTED) {
                    final byte[] raw = sec.blockPayload();
                    if (raw == null || raw.length > MAX_SECTION_PAYLOAD_BYTES) {
                        throw new IllegalArgumentException("Invalid section blockPayload length");
                    }
                    out.writeInt(raw.length);
                    out.write(raw);
                }

                // Biomes
                final SectionBiomePayload biomes = sec.biomes();
                final int[] bPal = biomes.biomeKeyIndices();
                if (bPal.length == 0) {
                    out.writeByte(0);
                } else if (biomes.isUniform()) {
                    out.writeByte(1);
                    out.writeShort(bPal[0]);
                } else {
                    if (bPal.length > 64 || biomes.cellIndices64() == null || biomes.cellIndices64().length != 64) {
                        throw new IllegalArgumentException("Invalid non-uniform biome payload");
                    }
                    out.writeByte(bPal.length);
                    for (final int idx : bPal) {
                        out.writeShort(idx);
                    }
                    out.write(biomes.cellIndices64());
                }

                // Sky light & block light
                writeLight(out, sec.skyLightKind(), sec.skyLightBytes());
                writeLight(out, sec.blockLightKind(), sec.blockLightBytes());
            }

            final byte[] encoded = baos.toByteArray();
            if (encoded.length > MAX_WIRE_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("Encoded LOD chunk frame exceeds max wire cap: " + encoded.length);
            }
            return encoded;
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
                    biomes = SectionBiomePayload.uniform(idx);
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
                if (skyKind == LIGHT_KIND_RAW_2048 && skyBytes == null) {
                    return null;
                }
                if (skyKind < LIGHT_KIND_ABSENT || skyKind > LIGHT_KIND_RAW_2048) {
                    return null;
                }
                final byte blkKind = in.readByte();
                final byte[] blkBytes = readLight(in, blkKind);
                if (blkKind == LIGHT_KIND_RAW_2048 && blkBytes == null) {
                    return null;
                }
                if (blkKind < LIGHT_KIND_ABSENT || blkKind > LIGHT_KIND_RAW_2048) {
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

    public static byte[] encodeStatusBatch(final ChunkStatusBatch batch) {
        return encodeStatusLikeBatch(OP_CHUNK_STATUS_BATCH, batch.sessionGen(), batch.entries());
    }

    public static @Nullable ChunkStatusBatch decodeStatusBatch(final byte @Nullable [] bytes) {
        final List<ChunkStatusEntry> decoded = decodeStatusLikeBatch(bytes, OP_CHUNK_STATUS_BATCH);
        if (bytes == null || decoded == null) {
            return null;
        }
        final long sessionGen = readLongBE(bytes, 1);
        return new ChunkStatusBatch(sessionGen, decoded);
    }

    public static byte[] encodeInvalidateBatch(final ChunkInvalidateBatch batch) {
        return encodeStatusLikeBatch(OP_CHUNK_INVALIDATE, batch.sessionGen(), batch.entries());
    }

    public static @Nullable ChunkInvalidateBatch decodeInvalidateBatch(final byte @Nullable [] bytes) {
        final List<ChunkStatusEntry> decoded = decodeStatusLikeBatch(bytes, OP_CHUNK_INVALIDATE);
        if (bytes == null || decoded == null) {
            return null;
        }
        final long sessionGen = readLongBE(bytes, 1);
        return new ChunkInvalidateBatch(sessionGen, decoded);
    }

    public static byte[] encodeCancelRequests(final CancelRequestsPayload cancel) {
        Objects.requireNonNull(cancel, "cancel");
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

    public static @Nullable CancelRequestsPayload decodeCancelRequests(final byte @Nullable [] bytes) {
        if (bytes == null || bytes.length != 9 || bytes[0] != OP_CANCEL_REQUESTS) {
            return null;
        }
        return new CancelRequestsPayload(readLongBE(bytes, 1));
    }

    private static byte[] encodeStatusLikeBatch(
        final byte opcode,
        final long sessionGen,
        final List<ChunkStatusEntry> entries
    ) {
        if (entries.size() > MAX_REQUEST_BATCH_LIMIT) {
            throw new IllegalArgumentException("Status/invalidate batch exceeds cap: " + entries.size());
        }
        try {
            final ByteArrayOutputStream baos = new ByteArrayOutputStream(11 + entries.size() * 17);
            final DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(opcode);
            out.writeLong(sessionGen);
            out.writeShort(entries.size());
            for (final ChunkStatusEntry e : entries) {
                out.writeInt(e.chunkX());
                out.writeInt(e.chunkZ());
                out.writeByte(e.status());
                out.writeLong(e.serverEpoch());
            }
            return baos.toByteArray();
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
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
                final int cx = in.readInt();
                final int cz = in.readInt();
                final byte status = in.readByte();
                final long epoch = in.readLong();
                out.add(new ChunkStatusEntry(cx, cz, status, epoch));
            }
            return out;
        } catch (final IOException ex) {
            return null;
        }
    }

    private static void writeLight(
        final DataOutputStream out,
        final byte kind,
        final byte @Nullable [] raw
    ) throws IOException {
        out.writeByte(kind);
        if (kind == LIGHT_KIND_RAW_2048) {
            if (raw == null || raw.length != LIGHT_NIBBLE_BYTES) {
                throw new IllegalArgumentException("LIGHT_KIND_RAW_2048 requires 2048 bytes");
            }
            out.write(raw);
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

    private static void writeUtf8(final DataOutputStream out, final String value) throws IOException {
        final byte[] utf = value.getBytes(StandardCharsets.UTF_8);
        if (utf.length > MAX_STRING_BYTES) {
            throw new IllegalArgumentException("String exceeds max UTF-8 cap: " + utf.length);
        }
        out.writeShort(utf.length);
        out.write(utf);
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

    /**
     * Computes a deterministic FNV-1a 64-bit hash over an ordered sequence of canonical block-state
     * strings for fast client/server registry parity negotiation.
     */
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

    public static byte[] copyOfLight(final byte[] src) {
        return Arrays.copyOf(src, src.length);
    }
}
