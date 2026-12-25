package dev.leafcraft.goldleaf.storagedaemon;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.CRC32C;
import org.jspecify.annotations.Nullable;

/**
 * Pure-Java {@code LSHD} v1 ({@code 0x4C534844}) storage replication wire codec for
 * {@code :GoldLeaf:storage-daemon} matching {@code GoldLeafShardPeerTransport} byte-for-byte
 * ({@code goldleaf-ADR-036} A.1.1, {@code goldleaf-ADR-043} §4.2, {@code STORAGE-01},
 * {@code STORAGE-07}, {@code S-004}).
 *
 * <p>Covers authenticated LAN frames: {@code 0x19} {@code FRAME_LCA_MANIFEST_SYNC} and {@code 0x1A}
 * {@code FRAME_LCA_CHUNK_DELTA} (wrapped inside {@code 0x24} {@code FRAME_AUTHENTICATED_ENVELOPE}),
 * {@code 0x21} {@code FRAME_EC_BLOB_OP}, {@code 0x22} {@code FRAME_PLAYER_DATA_BACKUP}, and
 * {@code 0x26} {@code FRAME_STORAGE_HEARTBEAT}.</p>
 *
 * @governedBy goldleaf-ADR-036, goldleaf-ADR-043
 * @trace REQ-GL-SHARD-004, REQ-GL-SHARD-008, S-004
 */
public final class DaemonStorageWireCodec {

    public static final int PEER_FRAME_MAGIC = DaemonHistoryWireCodec.PEER_FRAME_MAGIC;
    public static final byte PEER_FRAME_VERSION = DaemonHistoryWireCodec.PEER_FRAME_VERSION;

    public static final byte FRAME_LCA_MANIFEST_SYNC = 0x19;
    public static final byte FRAME_LCA_CHUNK_DELTA = 0x1A;
    public static final byte FRAME_EC_BLOB_OP = 0x21;
    public static final byte FRAME_PLAYER_DATA_BACKUP = 0x22;
    public static final byte FRAME_AUTHENTICATED_ENVELOPE = 0x24;
    public static final byte FRAME_STORAGE_HEARTBEAT = 0x26;

    public static final int MAX_LCA_MANIFEST_ENTRIES = 1_024;
    public static final int MAX_LCA_CHUNK_DELTA_BYTES = 60_000;
    public static final int MAX_PLAYER_DATA_BACKUP_BYTES = 58_000;
    public static final int MAX_EC_CHUNK_PAYLOAD_BYTES = 48_000;
    public static final int MAX_EC_CHUNK_COUNT = 8_192;
    public static final int WARM_REGION_BLOOM_BYTES = 64;

    public static final int PLAYER_DATA_OP_PUT = 0x01;
    public static final int PLAYER_DATA_OP_GET = 0x02;
    public static final int PLAYER_DATA_OP_GET_RESP = 0x03;

    public static final int EC_OP_PUT_CHUNK = 0x01;
    public static final int EC_OP_PUT_ACK = 0x02;
    public static final int EC_OP_GET_REQ = 0x03;
    public static final int EC_OP_GET_CHUNK = 0x04;
    public static final int EC_OP_PROBE_REQ = 0x05;
    public static final int EC_OP_PROBE_RESP = 0x06;

    public static final int EC_STATUS_OK = 0;
    public static final int EC_STATUS_NOT_FOUND = 1;
    public static final int EC_STATUS_ERROR = 2;

    private DaemonStorageWireCodec() {
    }

    /** {@code 0x19} compact region chunk-hash manifest for peer-first delta reconciliation. */
    public record LcaManifestSync(
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        String requesterShardId,
        int[] chunkIndices,
        long[] contentHashes
    ) {
        public LcaManifestSync {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
            Objects.requireNonNull(requesterShardId, "requesterShardId");
            chunkIndices = chunkIndices == null ? new int[0] : chunkIndices.clone();
            contentHashes = contentHashes == null ? new long[0] : contentHashes.clone();
        }

        @Override
        public int[] chunkIndices() {
            return this.chunkIndices.clone();
        }

        @Override
        public long[] contentHashes() {
            return this.contentHashes.clone();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof final LcaManifestSync that)) {
                return false;
            }
            return this.regionX == that.regionX
                && this.regionZ == that.regionZ
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.storageCategory, that.storageCategory)
                && Objects.equals(this.requesterShardId, that.requesterShardId)
                && Arrays.equals(this.chunkIndices, that.chunkIndices)
                && Arrays.equals(this.contentHashes, that.contentHashes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.worldId, this.storageCategory, this.regionX, this.regionZ, this.requesterShardId
            );
            result = 31 * result + Arrays.hashCode(this.chunkIndices);
            return 31 * result + Arrays.hashCode(this.contentHashes);
        }

        @Override
        public String toString() {
            return "LcaManifestSync[worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", requesterShardId=" + this.requesterShardId
                + ", chunkIndices=" + Arrays.toString(this.chunkIndices)
                + ", contentHashes=" + Arrays.toString(this.contentHashes) + "]";
        }
    }

    /** {@code 0x1A} deduplicated chunk delta payload with hardware CRC-32C and 64-bit content hash. */
    public record LcaChunkDelta(
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        int chunkIndex,
        long contentHash,
        int crc32c,
        byte[] chunkPayload
    ) {
        public LcaChunkDelta {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
            chunkPayload = chunkPayload == null ? new byte[0] : chunkPayload.clone();
        }

        @Override
        public byte[] chunkPayload() {
            return this.chunkPayload.clone();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof final LcaChunkDelta that)) {
                return false;
            }
            return this.regionX == that.regionX
                && this.regionZ == that.regionZ
                && this.chunkIndex == that.chunkIndex
                && this.contentHash == that.contentHash
                && this.crc32c == that.crc32c
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.storageCategory, that.storageCategory)
                && Arrays.equals(this.chunkPayload, that.chunkPayload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.worldId, this.storageCategory, this.regionX, this.regionZ,
                this.chunkIndex, this.contentHash, this.crc32c
            );
            return 31 * result + Arrays.hashCode(this.chunkPayload);
        }

        @Override
        public String toString() {
            return "LcaChunkDelta[worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", chunkIndex=" + this.chunkIndex
                + ", contentHash=" + this.contentHash
                + ", crc32c=" + this.crc32c
                + ", chunkPayload=" + Arrays.toString(this.chunkPayload) + "]";
        }
    }

    /** {@code 0x21} authenticated Reed-Solomon cold-blob fragment RPC payload. */
    public record EcBlobOp(
        int op,
        UUID requestId,
        String originShardId,
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        int shardIndex,
        int dataShards,
        int parityShards,
        long generation,
        int originalLength,
        int originalCrc32c,
        int shardCrc32c,
        int chunkIndex,
        int chunkCount,
        int status,
        long timestampMillis,
        byte[] payload
    ) {
        public EcBlobOp {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(originShardId, "originShardId");
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public byte[] payload() {
            return this.payload.clone();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof final EcBlobOp that)) {
                return false;
            }
            return this.op == that.op
                && this.regionX == that.regionX
                && this.regionZ == that.regionZ
                && this.shardIndex == that.shardIndex
                && this.dataShards == that.dataShards
                && this.parityShards == that.parityShards
                && this.generation == that.generation
                && this.originalLength == that.originalLength
                && this.originalCrc32c == that.originalCrc32c
                && this.shardCrc32c == that.shardCrc32c
                && this.chunkIndex == that.chunkIndex
                && this.chunkCount == that.chunkCount
                && this.status == that.status
                && this.timestampMillis == that.timestampMillis
                && Objects.equals(this.requestId, that.requestId)
                && Objects.equals(this.originShardId, that.originShardId)
                && Objects.equals(this.worldId, that.worldId)
                && Objects.equals(this.storageCategory, that.storageCategory)
                && Arrays.equals(this.payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.op, this.requestId, this.originShardId, this.worldId, this.storageCategory,
                this.regionX, this.regionZ, this.shardIndex, this.dataShards, this.parityShards,
                this.generation, this.originalLength, this.originalCrc32c, this.shardCrc32c,
                this.chunkIndex, this.chunkCount, this.status, this.timestampMillis
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "EcBlobOp[op=" + this.op
                + ", requestId=" + this.requestId
                + ", originShardId=" + this.originShardId
                + ", worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", shardIndex=" + this.shardIndex
                + ", dataShards=" + this.dataShards
                + ", parityShards=" + this.parityShards
                + ", generation=" + this.generation
                + ", originalLength=" + this.originalLength
                + ", originalCrc32c=" + this.originalCrc32c
                + ", shardCrc32c=" + this.shardCrc32c
                + ", chunkIndex=" + this.chunkIndex
                + ", chunkCount=" + this.chunkCount
                + ", status=" + this.status
                + ", timestampMillis=" + this.timestampMillis
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    /** {@code 0x22} authenticated peer playerdata mirror PUT/GET/RESP payload. */
    public record PlayerDataBackupOp(
        int op,
        UUID requestId,
        String originShardId,
        UUID playerId,
        long savedAtMillis,
        boolean found,
        long timestampMillis,
        byte[] payload
    ) {
        public PlayerDataBackupOp {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(originShardId, "originShardId");
            Objects.requireNonNull(playerId, "playerId");
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public byte[] payload() {
            return this.payload.clone();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof final PlayerDataBackupOp that)) {
                return false;
            }
            return this.op == that.op
                && this.savedAtMillis == that.savedAtMillis
                && this.found == that.found
                && this.timestampMillis == that.timestampMillis
                && Objects.equals(this.requestId, that.requestId)
                && Objects.equals(this.originShardId, that.originShardId)
                && Objects.equals(this.playerId, that.playerId)
                && Arrays.equals(this.payload, that.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.op, this.requestId, this.originShardId, this.playerId,
                this.savedAtMillis, this.found, this.timestampMillis
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "PlayerDataBackupOp[op=" + this.op
                + ", requestId=" + this.requestId
                + ", originShardId=" + this.originShardId
                + ", playerId=" + this.playerId
                + ", savedAtMillis=" + this.savedAtMillis
                + ", found=" + this.found
                + ", timestampMillis=" + this.timestampMillis
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    /** {@code 0x26} authenticated {@code S_storage} membership heartbeat ({@code goldleaf-ADR-043} §4.2, {@code goldleaf-ADR-059} {@code BAL-08}). */
    public record StorageHeartbeat(
        String storageNodeId,
        String localeGroup,
        String storageHost,
        int storagePort,
        long storageEpoch,
        long frameSeq,
        int storageState,
        long nvmeFreeMb,
        long walBacklogBytes,
        int replicaRegionCount,
        int ecFragmentCount,
        long timestampMillis,
        byte[] warmRegionBloom,
        long nvmeTotalMb,
        int storageWeightMilli
    ) {
        /** Backward-compatible 13-arg constructor deriving fallback {@code storageWeightMilli} from {@code nvmeFreeMb}. */
        public StorageHeartbeat(
            final String storageNodeId,
            final String localeGroup,
            final String storageHost,
            final int storagePort,
            final long storageEpoch,
            final long frameSeq,
            final int storageState,
            final long nvmeFreeMb,
            final long walBacklogBytes,
            final int replicaRegionCount,
            final int ecFragmentCount,
            final long timestampMillis,
            final byte[] warmRegionBloom
        ) {
            this(
                storageNodeId,
                localeGroup,
                storageHost,
                storagePort,
                storageEpoch,
                frameSeq,
                storageState,
                nvmeFreeMb,
                walBacklogBytes,
                replicaRegionCount,
                ecFragmentCount,
                timestampMillis,
                warmRegionBloom,
                0L,
                DaemonStoragePlacement.computeStorageWeightMilli(nvmeFreeMb, 0L)
            );
        }

        public StorageHeartbeat {
            Objects.requireNonNull(storageNodeId, "storageNodeId");
            Objects.requireNonNull(localeGroup, "localeGroup");
            Objects.requireNonNull(storageHost, "storageHost");
            warmRegionBloom = warmRegionBloom == null
                ? new byte[WARM_REGION_BLOOM_BYTES]
                : Arrays.copyOf(warmRegionBloom, warmRegionBloom.length);
            storageWeightMilli = storageWeightMilli <= 0
                ? DaemonStoragePlacement.computeStorageWeightMilli(nvmeFreeMb, nvmeTotalMb)
                : DaemonStoragePlacement.clampWeightMilli(storageWeightMilli);
        }

        @Override
        public byte[] warmRegionBloom() {
            return this.warmRegionBloom.clone();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof final StorageHeartbeat that)) {
                return false;
            }
            return this.storagePort == that.storagePort
                && this.storageEpoch == that.storageEpoch
                && this.frameSeq == that.frameSeq
                && this.storageState == that.storageState
                && this.nvmeFreeMb == that.nvmeFreeMb
                && this.walBacklogBytes == that.walBacklogBytes
                && this.replicaRegionCount == that.replicaRegionCount
                && this.ecFragmentCount == that.ecFragmentCount
                && this.timestampMillis == that.timestampMillis
                && this.nvmeTotalMb == that.nvmeTotalMb
                && this.storageWeightMilli == that.storageWeightMilli
                && Objects.equals(this.storageNodeId, that.storageNodeId)
                && Objects.equals(this.localeGroup, that.localeGroup)
                && Objects.equals(this.storageHost, that.storageHost)
                && Arrays.equals(this.warmRegionBloom, that.warmRegionBloom);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.storageNodeId, this.localeGroup, this.storageHost, this.storagePort,
                this.storageEpoch, this.frameSeq, this.storageState, this.nvmeFreeMb,
                this.walBacklogBytes, this.replicaRegionCount, this.ecFragmentCount, this.timestampMillis,
                this.nvmeTotalMb, this.storageWeightMilli
            );
            return 31 * result + Arrays.hashCode(this.warmRegionBloom);
        }

        @Override
        public String toString() {
            return "StorageHeartbeat[storageNodeId=" + this.storageNodeId
                + ", localeGroup=" + this.localeGroup
                + ", storageHost=" + this.storageHost
                + ", storagePort=" + this.storagePort
                + ", storageEpoch=" + this.storageEpoch
                + ", frameSeq=" + this.frameSeq
                + ", storageState=" + this.storageState
                + ", nvmeFreeMb=" + this.nvmeFreeMb
                + ", walBacklogBytes=" + this.walBacklogBytes
                + ", replicaRegionCount=" + this.replicaRegionCount
                + ", ecFragmentCount=" + this.ecFragmentCount
                + ", timestampMillis=" + this.timestampMillis
                + ", warmRegionBloom=" + Arrays.toString(this.warmRegionBloom)
                + ", nvmeTotalMb=" + this.nvmeTotalMb
                + ", storageWeightMilli=" + this.storageWeightMilli + "]";
        }
    }

    /** Matches {@code GoldLeafShardPeerTransport#computeContentHash64} bit-for-bit. */
    public static long computeContentHash64(final byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        long h = 0xcbf29ce484222325L;
        for (final byte b : bytes) {
            h ^= (b & 0xFFL);
            h *= 0x100000001b3L;
        }
        h ^= (h >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= (h >>> 33);
        return h;
    }

    public static int computeCrc32c(final byte[] bytes) {
        final CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }

    /** Sets 3 Bloom bits in a 64-byte ({@code 512}-bit) warm-region summary for {@code 0x26} beacons. */
    public static void addWarmRegionToBloom(
        final byte[] bloom64,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        Objects.requireNonNull(bloom64, "bloom64");
        if (bloom64.length != WARM_REGION_BLOOM_BYTES) {
            throw new IllegalArgumentException("bloom64 must be " + WARM_REGION_BLOOM_BYTES + " bytes");
        }
        final long h = computeRegionBloomHash(worldId, storageCategory, regionX, regionZ);
        final int bitCount = WARM_REGION_BLOOM_BYTES * 8;
        final int b1 = (int) (Long.remainderUnsigned(h, bitCount));
        final int b2 = (int) (Long.remainderUnsigned(Long.rotateLeft(h, 21) ^ 0x9E3779B97F4A7C15L, bitCount));
        final int b3 = (int) (Long.remainderUnsigned(Long.rotateLeft(h, 43) ^ 0xBF58476D1CE4E5B9L, bitCount));
        bloom64[b1 >>> 3] |= (byte) (1 << (b1 & 7));
        bloom64[b2 >>> 3] |= (byte) (1 << (b2 & 7));
        bloom64[b3 >>> 3] |= (byte) (1 << (b3 & 7));
    }

    /** Tests whether {@code bloom64} may contain {@code (worldId, storageCategory, regionX, regionZ)}. */
    public static boolean mayContainWarmRegion(
        final byte[] bloom64,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        if (bloom64 == null || bloom64.length != WARM_REGION_BLOOM_BYTES) {
            return false;
        }
        final long h = computeRegionBloomHash(worldId, storageCategory, regionX, regionZ);
        final int bitCount = WARM_REGION_BLOOM_BYTES * 8;
        final int b1 = (int) (Long.remainderUnsigned(h, bitCount));
        final int b2 = (int) (Long.remainderUnsigned(Long.rotateLeft(h, 21) ^ 0x9E3779B97F4A7C15L, bitCount));
        final int b3 = (int) (Long.remainderUnsigned(Long.rotateLeft(h, 43) ^ 0xBF58476D1CE4E5B9L, bitCount));
        return (((bloom64[b1 >>> 3] & 0xFF) & (1 << (b1 & 7))) != 0)
            && (((bloom64[b2 >>> 3] & 0xFF) & (1 << (b2 & 7))) != 0)
            && (((bloom64[b3 >>> 3] & 0xFF) & (1 << (b3 & 7))) != 0);
    }

    private static long computeRegionBloomHash(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final byte[] key = (worldId + "|" + storageCategory + "|" + regionX + "," + regionZ)
            .getBytes(StandardCharsets.UTF_8);
        return computeContentHash64(key);
    }

    /** Wraps an inner {@code 0x19}/{@code 0x1A} frame inside {@code 0x24} {@code A.1.1} envelope. */
    public static byte[] wrapPeerFrame(
        final byte[] innerFrameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte innerType = DaemonHistoryWireCodec.peekFrameType(innerFrameBytes);
        if (innerType == FRAME_AUTHENTICATED_ENVELOPE) {
            throw new IOException("Nested 0x24 authenticated LSHD envelope rejected (S-004)");
        }
        return DaemonHistoryWireCodec.wrapAuthenticatedEnvelope(
            FRAME_AUTHENTICATED_ENVELOPE,
            innerFrameBytes,
            clusterSecret
        );
    }

    /** Verifies and unwraps a {@code 0x24} authenticated outer envelope fail-closed ({@code S-004}). */
    public static byte[] unwrapPeerFrame(
        final byte[] envelopeBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] inner = DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
            envelopeBytes,
            FRAME_AUTHENTICATED_ENVELOPE,
            clusterSecret
        );
        final byte innerType = DaemonHistoryWireCodec.peekFrameType(inner);
        if (innerType == FRAME_AUTHENTICATED_ENVELOPE) {
            throw new IOException("Nested 0x24 authenticated LSHD envelope rejected (S-004)");
        }
        return inner;
    }

    public static byte[] encodeLcaManifestSync(final LcaManifestSync manifest) throws IOException {
        Objects.requireNonNull(manifest, "manifest");
        if (manifest.worldId().isBlank() || manifest.storageCategory().isBlank()
            || manifest.requesterShardId().isBlank()) {
            throw new IOException("LcaManifestSync worldId, storageCategory, and requesterShardId must not be blank");
        }
        final int[] indices = manifest.chunkIndices();
        final long[] hashes = manifest.contentHashes();
        if (indices.length != hashes.length || indices.length > MAX_LCA_MANIFEST_ENTRIES) {
            throw new IOException("Invalid 0x19 manifest entry count: " + indices.length + " vs " + hashes.length);
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + indices.length * 10);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeLegacyHeader(out, FRAME_LCA_MANIFEST_SYNC);
            out.writeUTF(manifest.worldId());
            out.writeUTF(manifest.storageCategory());
            out.writeInt(manifest.regionX());
            out.writeInt(manifest.regionZ());
            out.writeUTF(manifest.requesterShardId());
            out.writeShort(indices.length);
            for (int i = 0; i < indices.length; i++) {
                final int idx = indices[i];
                if (idx < 0 || idx >= MAX_LCA_MANIFEST_ENTRIES) {
                    throw new IOException("0x19 chunkIndex out of range [0, 1023]: " + idx);
                }
                out.writeShort(idx);
                out.writeLong(hashes[i]);
            }
        }
        return baos.toByteArray();
    }

    public static LcaManifestSync decodeLcaManifestSync(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedLegacyStream(frameBytes, FRAME_LCA_MANIFEST_SYNC)) {
            final String worldId = in.readUTF();
            final String storageCategory = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final String requesterShardId = in.readUTF();
            final int count = in.readUnsignedShort();
            if (worldId.isBlank() || storageCategory.isBlank() || requesterShardId.isBlank()
                || count > MAX_LCA_MANIFEST_ENTRIES) {
                throw new IOException("Invalid 0x19 manifest header: count=" + count);
            }
            final int[] indices = new int[count];
            final long[] hashes = new long[count];
            for (int i = 0; i < count; i++) {
                final int idx = in.readUnsignedShort();
                if (idx >= MAX_LCA_MANIFEST_ENTRIES) {
                    throw new IOException("0x19 chunkIndex out of range [0, 1023]: " + idx);
                }
                indices[i] = idx;
                hashes[i] = in.readLong();
            }
            if (in.available() != 0) {
                throw new IOException("Unexpected trailing bytes in 0x19 manifest frame: " + in.available());
            }
            return new LcaManifestSync(worldId, storageCategory, regionX, regionZ, requesterShardId, indices, hashes);
        }
    }

    public static byte[] encodeLcaChunkDelta(final LcaChunkDelta delta) throws IOException {
        Objects.requireNonNull(delta, "delta");
        final byte[] payload = delta.chunkPayload();
        if (delta.worldId().isBlank() || delta.storageCategory().isBlank()) {
            throw new IOException("LcaChunkDelta worldId and storageCategory must not be blank");
        }
        if (delta.chunkIndex() < 0 || delta.chunkIndex() >= MAX_LCA_MANIFEST_ENTRIES) {
            throw new IOException("0x1A chunkIndex out of range [0, 1023]: " + delta.chunkIndex());
        }
        if (payload.length == 0 || payload.length > MAX_LCA_CHUNK_DELTA_BYTES) {
            throw new IOException(
                "0x1A chunkPayload size out of bounds (1.." + MAX_LCA_CHUNK_DELTA_BYTES + "): " + payload.length
            );
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + payload.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            writeLegacyHeader(out, FRAME_LCA_CHUNK_DELTA);
            out.writeUTF(delta.worldId());
            out.writeUTF(delta.storageCategory());
            out.writeInt(delta.regionX());
            out.writeInt(delta.regionZ());
            out.writeShort(delta.chunkIndex());
            out.writeLong(delta.contentHash());
            out.writeInt(delta.crc32c());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return baos.toByteArray();
    }

    public static LcaChunkDelta decodeLcaChunkDelta(final byte[] frameBytes) throws IOException {
        try (DataInputStream in = openValidatedLegacyStream(frameBytes, FRAME_LCA_CHUNK_DELTA)) {
            final String worldId = in.readUTF();
            final String storageCategory = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final int chunkIndex = in.readUnsignedShort();
            final long expectedHash = in.readLong();
            final int expectedCrc = in.readInt();
            final int len = in.readInt();
            if (worldId.isBlank() || storageCategory.isBlank()
                || chunkIndex >= MAX_LCA_MANIFEST_ENTRIES
                || len <= 0 || len > MAX_LCA_CHUNK_DELTA_BYTES) {
                throw new IOException("Invalid 0x1A chunk delta header: chunkIndex=" + chunkIndex + ", len=" + len);
            }
            final byte[] payload = in.readNBytes(len);
            if (payload.length != len || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in 0x1A chunk delta (S-004)");
            }
            final int actualCrc = computeCrc32c(payload);
            if (actualCrc != expectedCrc) {
                throw new IOException("CRC-32C mismatch on 0x1A chunk delta (S-004)");
            }
            final long actualHash = computeContentHash64(payload);
            if (actualHash != expectedHash) {
                throw new IOException("Content hash mismatch on 0x1A chunk delta (S-004)");
            }
            return new LcaChunkDelta(
                worldId, storageCategory, regionX, regionZ, chunkIndex, expectedHash, expectedCrc, payload
            );
        }
    }

    public static byte[] encodeEcBlobOp(
        final EcBlobOp op,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(op, "op");
        validateEcBlobOp(op);
        final byte[] payload = op.payload();
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(128 + payload.length);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeByte(op.op());
            body.writeLong(op.requestId().getMostSignificantBits());
            body.writeLong(op.requestId().getLeastSignificantBits());
            body.writeUTF(op.originShardId());
            body.writeUTF(op.worldId());
            body.writeUTF(op.storageCategory());
            body.writeInt(op.regionX());
            body.writeInt(op.regionZ());
            body.writeShort(op.shardIndex());
            body.writeByte(op.dataShards());
            body.writeByte(op.parityShards());
            body.writeLong(op.generation());
            body.writeInt(op.originalLength());
            body.writeInt(op.originalCrc32c());
            body.writeInt(op.shardCrc32c());
            body.writeInt(op.chunkIndex());
            body.writeInt(op.chunkCount());
            body.writeByte(op.status());
            body.writeLong(op.timestampMillis());
            body.writeInt(payload.length);
            if (payload.length > 0) {
                body.write(payload);
            }
        }
        return DaemonHistoryWireCodec.wrapAuthenticatedEnvelope(FRAME_EC_BLOB_OP, bodyBuf.toByteArray(), clusterSecret);
    }

    public static EcBlobOp decodeEcBlobOp(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
            frameBytes,
            FRAME_EC_BLOB_OP,
            clusterSecret
        );
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final int opCode = in.readUnsignedByte();
            final UUID requestId = new UUID(in.readLong(), in.readLong());
            final String originShardId = in.readUTF();
            final String worldId = in.readUTF();
            final String storageCategory = in.readUTF();
            final int regionX = in.readInt();
            final int regionZ = in.readInt();
            final int shardIndex = in.readShort();
            final int dataShards = in.readUnsignedByte();
            final int parityShards = in.readUnsignedByte();
            final long generation = in.readLong();
            final int originalLength = in.readInt();
            final int originalCrc32c = in.readInt();
            final int shardCrc32c = in.readInt();
            final int chunkIndex = in.readInt();
            final int chunkCount = in.readInt();
            final int status = in.readUnsignedByte();
            final long timestampMillis = in.readLong();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > MAX_EC_CHUNK_PAYLOAD_BYTES) {
                throw new IOException("0x21 payloadLen out of bounds: " + payloadLen);
            }
            final byte[] payload = payloadLen == 0 ? new byte[0] : in.readNBytes(payloadLen);
            if (payload.length != payloadLen || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in 0x21 body (S-004)");
            }
            final EcBlobOp decoded = new EcBlobOp(
                opCode, requestId, originShardId, worldId, storageCategory, regionX, regionZ,
                shardIndex, dataShards, parityShards, generation, originalLength, originalCrc32c,
                shardCrc32c, chunkIndex, chunkCount, status, timestampMillis, payload
            );
            validateEcBlobOp(decoded);
            return decoded;
        }
    }

    public static byte[] encodePlayerDataBackupOp(
        final PlayerDataBackupOp op,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(op, "op");
        validatePlayerDataBackupOp(op);
        final byte[] payload = op.payload();
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(96 + payload.length);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeByte(op.op());
            body.writeLong(op.requestId().getMostSignificantBits());
            body.writeLong(op.requestId().getLeastSignificantBits());
            body.writeUTF(op.originShardId());
            body.writeLong(op.playerId().getMostSignificantBits());
            body.writeLong(op.playerId().getLeastSignificantBits());
            body.writeLong(op.savedAtMillis());
            body.writeBoolean(op.found());
            body.writeLong(op.timestampMillis());
            body.writeInt(payload.length);
            if (payload.length > 0) {
                body.write(payload);
            }
        }
        return DaemonHistoryWireCodec.wrapAuthenticatedEnvelope(
            FRAME_PLAYER_DATA_BACKUP,
            bodyBuf.toByteArray(),
            clusterSecret
        );
    }

    public static PlayerDataBackupOp decodePlayerDataBackupOp(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
            frameBytes,
            FRAME_PLAYER_DATA_BACKUP,
            clusterSecret
        );
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final int opType = in.readUnsignedByte();
            final UUID requestId = new UUID(in.readLong(), in.readLong());
            final String originShardId = in.readUTF();
            final UUID playerId = new UUID(in.readLong(), in.readLong());
            final long savedAtMillis = in.readLong();
            final boolean found = in.readBoolean();
            final long timestampMillis = in.readLong();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > MAX_PLAYER_DATA_BACKUP_BYTES) {
                throw new IOException("0x22 payload length out of bounds: " + payloadLen);
            }
            final byte[] payload = payloadLen == 0 ? new byte[0] : in.readNBytes(payloadLen);
            if (payload.length != payloadLen || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in 0x22 frame (S-004)");
            }
            final PlayerDataBackupOp decoded = new PlayerDataBackupOp(
                opType, requestId, originShardId, playerId, savedAtMillis, found, timestampMillis, payload
            );
            validatePlayerDataBackupOp(decoded);
            return decoded;
        }
    }

    public static byte[] encodeStorageHeartbeat(
        final StorageHeartbeat hb,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(hb, "hb");
        validateStorageHeartbeat(hb);
        final byte[] bloom = hb.warmRegionBloom();
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(160 + bloom.length);
        try (DataOutputStream body = new DataOutputStream(bodyBuf)) {
            body.writeUTF(hb.storageNodeId());
            body.writeUTF(hb.localeGroup());
            body.writeUTF(hb.storageHost());
            body.writeInt(hb.storagePort());
            body.writeLong(hb.storageEpoch());
            body.writeLong(hb.frameSeq());
            body.writeByte(hb.storageState());
            body.writeLong(hb.nvmeFreeMb());
            body.writeLong(hb.walBacklogBytes());
            body.writeInt(hb.replicaRegionCount());
            body.writeInt(hb.ecFragmentCount());
            body.writeLong(hb.timestampMillis());
            body.writeShort(bloom.length);
            body.write(bloom);
            // BAL-08 trailing capacity extension (12 bytes): int64 nvmeTotalMb + int32 storageWeightMilli.
            body.writeLong(hb.nvmeTotalMb());
            body.writeInt(hb.storageWeightMilli());
        }
        return DaemonHistoryWireCodec.wrapAuthenticatedEnvelope(
            FRAME_STORAGE_HEARTBEAT,
            bodyBuf.toByteArray(),
            clusterSecret
        );
    }

    public static StorageHeartbeat decodeStorageHeartbeat(
        final byte[] frameBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        final byte[] bodyBytes = DaemonHistoryWireCodec.unwrapAuthenticatedEnvelope(
            frameBytes,
            FRAME_STORAGE_HEARTBEAT,
            clusterSecret
        );
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final String nodeId = in.readUTF();
            final String locale = in.readUTF();
            final String host = in.readUTF();
            final int port = in.readInt();
            final long epoch = in.readLong();
            final long seq = in.readLong();
            final int state = in.readUnsignedByte();
            final long nvmeFreeMb = in.readLong();
            final long walBacklog = in.readLong();
            final int replicaRegions = in.readInt();
            final int ecFragments = in.readInt();
            final long ts = in.readLong();
            final int bloomLen = in.readUnsignedShort();
            if (bloomLen != WARM_REGION_BLOOM_BYTES) {
                throw new IOException("0x26 warmRegionBloom length must be " + WARM_REGION_BLOOM_BYTES);
            }
            final byte[] bloom = in.readNBytes(bloomLen);
            if (bloom.length != bloomLen) {
                throw new IOException("Truncated warmRegionBloom in 0x26 StorageHeartbeat (S-004)");
            }
            final int remaining = in.available();
            final long nvmeTotalMb;
            final int storageWeightMilli;
            if (remaining == 0) {
                // Legacy 0x26 frame without BAL-08 12-byte trailer: derive fallback weight from nvmeFreeMb.
                nvmeTotalMb = 0L;
                storageWeightMilli = DaemonStoragePlacement.computeStorageWeightMilli(nvmeFreeMb, 0L);
            } else if (remaining == 12) {
                nvmeTotalMb = in.readLong();
                storageWeightMilli = in.readInt();
                if (nvmeTotalMb < 0L
                    || storageWeightMilli < DaemonStoragePlacement.MIN_CAPACITY_WEIGHT_MILLI
                    || storageWeightMilli > DaemonStoragePlacement.MAX_CAPACITY_WEIGHT_MILLI) {
                    throw new IOException(
                        "Invalid 0x26 BAL-08 capacity trailer: nvmeTotalMb="
                            + nvmeTotalMb + ", storageWeightMilli=" + storageWeightMilli + " (S-004)"
                    );
                }
            } else {
                throw new IOException(
                    "Truncated or invalid trailing bytes (" + remaining + ") in 0x26 StorageHeartbeat (S-004)"
                );
            }
            final StorageHeartbeat decoded = new StorageHeartbeat(
                nodeId, locale, host, port, epoch, seq, state, nvmeFreeMb,
                walBacklog, replicaRegions, ecFragments, ts, bloom,
                nvmeTotalMb, storageWeightMilli
            );
            validateStorageHeartbeat(decoded);
            return decoded;
        }
    }

    private static void writeLegacyHeader(final DataOutputStream out, final byte frameType) throws IOException {
        out.writeInt(PEER_FRAME_MAGIC);
        out.writeByte(PEER_FRAME_VERSION);
        out.writeByte(frameType);
    }

    private static DataInputStream openValidatedLegacyStream(
        final byte[] frameBytes,
        final byte expectedType
    ) throws IOException {
        final byte actual = DaemonHistoryWireCodec.peekFrameType(frameBytes);
        if (actual != expectedType) {
            throw new IOException(
                "Unexpected LSHD frame type: expected 0x" + Integer.toHexString(expectedType & 0xFF)
                    + ", got 0x" + Integer.toHexString(actual & 0xFF)
            );
        }
        return new DataInputStream(new ByteArrayInputStream(frameBytes, 6, frameBytes.length - 6));
    }

    private static void validateEcBlobOp(final EcBlobOp op) throws IOException {
        if (op.op() < EC_OP_PUT_CHUNK || op.op() > EC_OP_PROBE_RESP) {
            throw new IOException("0x21 unknown op: " + op.op());
        }
        if (op.originShardId().isBlank() || op.originShardId().length() > DaemonHistoryWireCodec.MAX_NODE_ID_CHARS) {
            throw new IOException("0x21 invalid originShardId");
        }
        if (op.worldId().isBlank() || op.storageCategory().isBlank()) {
            throw new IOException("0x21 worldId and storageCategory must not be blank");
        }
        if (op.shardIndex() < -1 || op.shardIndex() > 255) {
            throw new IOException("0x21 shardIndex out of range [-1, 255]: " + op.shardIndex());
        }
        if (op.originalLength() < 0) {
            throw new IOException("0x21 originalLength must be >= 0: " + op.originalLength());
        }
        if (op.chunkIndex() < 0 || op.chunkCount() < 0 || op.chunkCount() > MAX_EC_CHUNK_COUNT) {
            throw new IOException("0x21 invalid chunk bounds: index=" + op.chunkIndex() + ", count=" + op.chunkCount());
        }
        if (op.chunkCount() > 0 && op.chunkIndex() >= op.chunkCount()) {
            throw new IOException("0x21 chunkIndex >= chunkCount");
        }
        if (op.status() < EC_STATUS_OK || op.status() > EC_STATUS_ERROR) {
            throw new IOException("0x21 invalid status: " + op.status());
        }
        if (op.payload().length > MAX_EC_CHUNK_PAYLOAD_BYTES) {
            throw new IOException("0x21 payload exceeds MAX_EC_CHUNK_PAYLOAD_BYTES");
        }
    }

    private static void validatePlayerDataBackupOp(final PlayerDataBackupOp op) throws IOException {
        if (op.op() < PLAYER_DATA_OP_PUT || op.op() > PLAYER_DATA_OP_GET_RESP) {
            throw new IOException("0x22 unknown op: " + op.op());
        }
        if (op.originShardId().isBlank() || op.originShardId().length() > DaemonHistoryWireCodec.MAX_NODE_ID_CHARS) {
            throw new IOException("0x22 invalid originShardId");
        }
        if (op.payload().length > MAX_PLAYER_DATA_BACKUP_BYTES) {
            throw new IOException("0x22 payload exceeds MAX_PLAYER_DATA_BACKUP_BYTES");
        }
    }

    private static void validateStorageHeartbeat(final StorageHeartbeat hb) throws IOException {
        if (hb.storageNodeId().isBlank() || hb.storageNodeId().length() > DaemonHistoryWireCodec.MAX_NODE_ID_CHARS) {
            throw new IOException("0x26 invalid storageNodeId");
        }
        if (hb.localeGroup().isBlank() || hb.storageHost().isBlank()) {
            throw new IOException("0x26 localeGroup and storageHost must not be blank");
        }
        if (hb.storagePort() < 1024 || hb.storagePort() > 65535) {
            throw new IOException("0x26 storagePort out of range [1024, 65535]: " + hb.storagePort());
        }
        if (hb.storageState() < DaemonStoragePlacement.STORAGE_STATE_ONLINE
            || hb.storageState() > DaemonStoragePlacement.STORAGE_STATE_OFFLINE) {
            throw new IOException("0x26 storageState out of range [1, 3]: " + hb.storageState());
        }
        if (hb.nvmeFreeMb() < 0L || hb.walBacklogBytes() < 0L
            || hb.replicaRegionCount() < 0 || hb.ecFragmentCount() < 0) {
            throw new IOException("0x26 negative storage telemetry counters rejected (S-004)");
        }
        if (hb.warmRegionBloom().length != WARM_REGION_BLOOM_BYTES) {
            throw new IOException("0x26 warmRegionBloom must be " + WARM_REGION_BLOOM_BYTES + " bytes");
        }
    }
}
