package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32C;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

/**
 * Pure-Java {@code LSHD} v1 ({@code 0x4C534844}) {@code A.1.1} authenticated envelope and
 * {@code 0x27}/{@code 0x28} history RPC wire codec for {@code :GoldLeaf:storage-daemon}, matching
 * {@code folia-server}'s {@code LshdHistoryRpcCodec} and {@code GoldLeafShardPeerTransport}
 * byte-for-byte with zero NMS dependencies ({@code goldleaf-ADR-054} §5.4,
 * {@code goldleaf-ADR-055} §4.3, {@code S-002}, {@code S-004}).
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004
 */
public final class DaemonHistoryWireCodec {

    public static final int PEER_FRAME_MAGIC = 0x4C534844; // "LSHD"
    public static final byte PEER_FRAME_VERSION = 1;
    public static final int AUTH_HMAC_TAG_BYTES = 16;
    public static final int MAX_UDP_DATAGRAM_BYTES = 65_507;
    public static final int WIRE_VERSION = 1;

    public static final byte FRAME_HISTORY_QUERY_RPC = 0x27;
    public static final byte FRAME_HISTORY_APPLY_RPC = 0x28;

    public static final int MAX_NODE_ID_CHARS = 64;
    public static final int MAX_HISTORY_FRAGMENTS = 1_024;
    public static final int LAN_MAX_CHUNK_PAYLOAD_BYTES = 48_000;
    public static final int MAX_HISTORY_REASSEMBLED_BYTES = 8 * 1024 * 1024;
    public static final int MAX_INFLIGHT_STREAMS = 64;
    public static final long MAX_INFLIGHT_REASSEMBLY_BYTES = 32L * 1024L * 1024L;
    public static final long REASSEMBLY_TTL_MS = 15_000L;
    public static final int IDEMPOTENCY_MAX_ENTRIES = 4_096;
    public static final long IDEMPOTENCY_TTL_MS = 300_000L;
    public static final int MAX_VOXEL_OPS = 65_536;

    // Unified status codes (goldleaf-ADR-054 §5.4.3)
    public static final int STATUS_OK = 0x00;
    public static final int STATUS_NOT_FOUND = 0x01;
    public static final int STATUS_PARTIAL_COVERAGE = 0x02;
    public static final int STATUS_LEASE_FENCED = 0x03;
    public static final int STATUS_REGION_OFFLINE = 0x04;
    public static final int STATUS_PLAYER_IN_HANDOFF = 0x05;
    public static final int STATUS_CONFLICT_UNVERIFIED = 0x06;
    public static final int STATUS_POLICY_DISABLED = 0x07;
    public static final int STATUS_BUSY_BACKPRESSURE = 0x08;
    public static final int STATUS_REPLAY_OR_SKEW = 0x09;
    public static final int STATUS_DUPLICATE_TX_ALREADY_APPLIED = 0x0A;
    public static final int STATUS_CORRUPT_ARCHIVE = 0x0B;
    public static final int STATUS_INTERNAL_ERROR = 0xFF;

    // 0x27 Read-only Query RPC ops
    public static final int HQ_OP_STATUS = 0x01;
    public static final int HQ_OP_STATUS_RESP = 0x81;
    public static final int HQ_OP_SNAPSHOT_LIST = 0x02;
    public static final int HQ_OP_SNAPSHOT_LIST_RESP = 0x82;
    public static final int HQ_OP_SNAPSHOT_DIFF = 0x03;
    public static final int HQ_OP_SNAPSHOT_DIFF_RESP = 0x83;
    public static final int HQ_OP_ACTION_QUERY = 0x04;
    public static final int HQ_OP_ACTION_QUERY_RESP = 0x84;
    public static final int HQ_OP_CONFLICT_CHECK = 0x05;
    public static final int HQ_OP_CONFLICT_CHECK_RESP = 0x85;
    public static final int HQ_OP_PURGE_PREVIEW = 0x06;
    public static final int HQ_OP_PURGE_PREVIEW_RESP = 0x86;
    /** Loopback IPC health probe for {@code goldleaf-wake.py} and {@code folia-server} ({@code ADR-043}). */
    public static final int HQ_OP_HEALTH = 0x07;
    public static final int HQ_OP_HEALTH_RESP = 0x87;
    /** Read-only clip listing ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HQ_OP_CLIP_LIST = 0x09;
    public static final int HQ_OP_CLIP_LIST_RESP = 0x89;
    /** Read-only clip bytes fetch ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HQ_OP_CLIP_FETCH = 0x0A;
    public static final int HQ_OP_CLIP_FETCH_RESP = 0x8A;

    // 0x28 Mutating Apply & Maintenance RPC ops
    public static final int HA_OP_OFFLINE_PATCH = 0x04;
    public static final int HA_OP_OFFLINE_PATCH_RESP = 0x84;
    public static final int HA_OP_STORAGE_MAINT = 0x05;
    public static final int HA_OP_STORAGE_MAINT_RESP = 0x85;
    /** Loopback IPC op for compute JVM forwarding chunk/playerdata/audit records into {@code GWAL}. */
    public static final int HA_OP_WAL_APPEND = 0x06;
    public static final int HA_OP_WAL_APPEND_RESP = 0x86;
    /** Loopback IPC lock-fenced wake/lease-acquire promotion ({@code STORAGE-03}). */
    public static final int HA_OP_PROMOTE_REGION = 0x07;
    public static final int HA_OP_PROMOTE_REGION_RESP = 0x87;
    /** Loopback IPC lock-fenced quiesce/hibernate demotion ({@code STORAGE-03}). */
    public static final int HA_OP_DEMOTE_REGION = 0x08;
    public static final int HA_OP_DEMOTE_REGION_RESP = 0x88;
    /** Multi-shard clip GOP fragment shipping into {@code GWAL} {@code 0x04} ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HA_OP_CLIP_FRAGMENT_SHIP = 0x09;
    public static final int HA_OP_CLIP_FRAGMENT_SHIP_RESP = 0x89;
    /** Clip pin/unpin/purge/retention maintenance ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HA_OP_CLIP_MAINT = 0x0A;
    public static final int HA_OP_CLIP_MAINT_RESP = 0x8A;

    // Clip maintenance sub-ops
    public static final int CLIP_MAINT_PIN = 1;
    public static final int CLIP_MAINT_UNPIN = 2;
    public static final int CLIP_MAINT_PURGE = 3;
    public static final int CLIP_MAINT_SWEEP = 4;

    // Storage maintenance sub-ops
    public static final int MAINT_PURGE_EXECUTE = 1;
    public static final int MAINT_INDEX_REBUILD = 2;
    public static final int MAINT_INDEX_SET_MODE = 3;

    // Coverage flags
    public static final int COVERAGE_COMPLETE = 1 << 0;
    public static final int COVERAGE_PARTIAL_DEGRADED = 1 << 1;
    public static final int COVERAGE_SIDECAR_FALLBACK = 1 << 2;
    public static final int COVERAGE_HAS_MORE = 1 << 3;

    private DaemonHistoryWireCodec() {
    }

    public record RpcFragment(
        byte frameType,
        int wireVersion,
        int op,
        UUID requestId,
        String originNodeId,
        String targetNodeId,
        long frameSeq,
        long timestampMillis,
        int chunkIndex,
        int chunkCount,
        int status,
        int reassembledCrc32c,
        byte[] payload
    ) {
        public RpcFragment {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(originNodeId, "originNodeId");
            Objects.requireNonNull(targetNodeId, "targetNodeId");
            payload = payload != null ? Arrays.copyOf(payload, payload.length) : new byte[0];
        }

        @Override
        public byte[] payload() {
            return Arrays.copyOf(this.payload, this.payload.length);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RpcFragment other)) {
                return false;
            }
            return this.frameType == other.frameType
                && this.wireVersion == other.wireVersion
                && this.op == other.op
                && this.frameSeq == other.frameSeq
                && this.timestampMillis == other.timestampMillis
                && this.chunkIndex == other.chunkIndex
                && this.chunkCount == other.chunkCount
                && this.status == other.status
                && this.reassembledCrc32c == other.reassembledCrc32c
                && this.requestId.equals(other.requestId)
                && this.originNodeId.equals(other.originNodeId)
                && this.targetNodeId.equals(other.targetNodeId)
                && Arrays.equals(this.payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.frameType, this.wireVersion, this.op, this.requestId, this.originNodeId,
                this.targetNodeId, this.frameSeq, this.timestampMillis, this.chunkIndex,
                this.chunkCount, this.status, this.reassembledCrc32c
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "RpcFragment[frameType=" + this.frameType
                + ", wireVersion=" + this.wireVersion
                + ", op=" + this.op
                + ", requestId=" + this.requestId
                + ", originNodeId=" + this.originNodeId
                + ", targetNodeId=" + this.targetNodeId
                + ", frameSeq=" + this.frameSeq
                + ", timestampMillis=" + this.timestampMillis
                + ", chunkIndex=" + this.chunkIndex
                + ", chunkCount=" + this.chunkCount
                + ", status=" + this.status
                + ", reassembledCrc32c=" + this.reassembledCrc32c
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    public record ReassembledRpc(
        byte frameType,
        int op,
        UUID requestId,
        String originNodeId,
        String targetNodeId,
        long frameSeq,
        long timestampMillis,
        int status,
        byte[] payload
    ) {
        public ReassembledRpc {
            payload = payload != null ? Arrays.copyOf(payload, payload.length) : new byte[0];
        }

        @Override
        public byte[] payload() {
            return Arrays.copyOf(this.payload, this.payload.length);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ReassembledRpc other)) {
                return false;
            }
            return this.frameType == other.frameType
                && this.op == other.op
                && this.frameSeq == other.frameSeq
                && this.timestampMillis == other.timestampMillis
                && this.status == other.status
                && Objects.equals(this.requestId, other.requestId)
                && Objects.equals(this.originNodeId, other.originNodeId)
                && Objects.equals(this.targetNodeId, other.targetNodeId)
                && Arrays.equals(this.payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.frameType, this.op, this.requestId, this.originNodeId,
                this.targetNodeId, this.frameSeq, this.timestampMillis, this.status
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "ReassembledRpc[frameType=" + this.frameType
                + ", op=" + this.op
                + ", requestId=" + this.requestId
                + ", originNodeId=" + this.originNodeId
                + ", targetNodeId=" + this.targetNodeId
                + ", frameSeq=" + this.frameSeq
                + ", timestampMillis=" + this.timestampMillis
                + ", status=" + this.status
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    public record ConflictCheckCoord(
        int x,
        int y,
        int z,
        long lastTargetMs,
        long lastTargetLeaseEpoch,
        int lastTargetEventSeq
    ) {
    }

    public record ConflictCheckRequest(
        String worldId,
        int rx,
        int rz,
        long earliestTargetMs,
        long upperBoundMs,
        List<ConflictCheckCoord> coords
    ) {
        public ConflictCheckRequest {
            Objects.requireNonNull(worldId, "worldId");
            coords = List.copyOf(coords);
        }
    }

    public record ConflictEntry(
        int x,
        int y,
        int z,
        UUID laterActorUuid,
        String laterActorName,
        long laterTimeMs,
        int laterAction
    ) {
    }

    public record ConflictCheckResponse(
        int coverageFlags,
        int minCoveredEpochId,
        int maxCoveredEpochId,
        long maxCoveredTimeMs,
        List<ConflictEntry> conflicts
    ) {
        public ConflictCheckResponse {
            conflicts = List.copyOf(conflicts);
        }
    }

    public record StorageMaintRequest(
        UUID txId,
        UUID actorUuid,
        String actorName,
        int maintOp,
        int targetSubsystemMask,
        long cutoffTimeMs,
        int sidecarModeOrdinal,
        long confirmTokenHash64
    ) {
    }

    public record StorageMaintResponse(
        UUID txId,
        int maintOp,
        int purgedSegments,
        long reclaimedBytes,
        int rebuiltSidecars,
        int activeSidecarModeOrdinal,
        long durationMs,
        String diagnosticMessage
    ) {
    }

    public record WalAppendRequest(
        UUID txId,
        String worldId,
        String storageCategory,
        int rx,
        int rz,
        int chunkIndex,
        long contentHash64,
        byte[] payload,
        byte recordKind
    ) {
        public WalAppendRequest(
            final UUID txId,
            final String worldId,
            final String storageCategory,
            final int rx,
            final int rz,
            final int chunkIndex,
            final long contentHash64,
            final byte[] payload
        ) {
            this(
                txId,
                worldId,
                storageCategory,
                rx,
                rz,
                chunkIndex,
                contentHash64,
                payload,
                SingleSegmentChunkWal.inferRecordKind(storageCategory, payload)
            );
        }

        public WalAppendRequest {
            if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
                throw new IllegalArgumentException(
                    "Invalid GWAL recordKind: 0x" + Integer.toHexString(recordKind & 0xFF)
                );
            }
            payload = payload != null ? Arrays.copyOf(payload, payload.length) : new byte[0];
        }

        @Override
        public byte[] payload() {
            return Arrays.copyOf(this.payload, this.payload.length);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof WalAppendRequest other)) {
                return false;
            }
            return this.rx == other.rx
                && this.rz == other.rz
                && this.chunkIndex == other.chunkIndex
                && this.contentHash64 == other.contentHash64
                && this.recordKind == other.recordKind
                && Objects.equals(this.txId, other.txId)
                && Objects.equals(this.worldId, other.worldId)
                && Objects.equals(this.storageCategory, other.storageCategory)
                && Arrays.equals(this.payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.txId, this.worldId, this.storageCategory, this.rx, this.rz,
                this.chunkIndex, this.contentHash64, this.recordKind
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "WalAppendRequest[txId=" + this.txId
                + ", worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", rx=" + this.rx
                + ", rz=" + this.rz
                + ", chunkIndex=" + this.chunkIndex
                + ", contentHash64=" + this.contentHash64
                + ", payload=" + Arrays.toString(this.payload)
                + ", recordKind=" + this.recordKind + "]";
        }
    }

    /** Loopback IPC request for {@code HA_OP_PROMOTE_REGION} / {@code HA_OP_DEMOTE_REGION}. */
    public record RegionHandoffRequest(
        UUID txId,
        String worldId,
        String storageCategory,
        int rx,
        int rz,
        String localRegionPath
    ) {
        public RegionHandoffRequest {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
            Objects.requireNonNull(localRegionPath, "localRegionPath");
        }
    }

    /** Loopback IPC response for {@code HA_OP_PROMOTE_REGION} / {@code HA_OP_DEMOTE_REGION}. */
    public record RegionHandoffResponse(
        boolean success,
        int chunksProcessed,
        long bytesCopied,
        String diagnosticMessage
    ) {
        public RegionHandoffResponse {
            diagnosticMessage = diagnosticMessage == null ? "" : diagnosticMessage;
        }
    }

    public static byte[] encodeRegionHandoffRequest(final RegionHandoffRequest req) throws IOException {
        Objects.requireNonNull(req, "req");
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(req.txId().getMostSignificantBits());
            out.writeLong(req.txId().getLeastSignificantBits());
            out.writeUTF(req.worldId());
            out.writeUTF(req.storageCategory());
            out.writeInt(req.rx());
            out.writeInt(req.rz());
            out.writeUTF(req.localRegionPath());
        }
        return buf.toByteArray();
    }

    public static RegionHandoffRequest decodeRegionHandoffRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final String worldId = in.readUTF();
            final String cat = in.readUTF();
            final int rx = in.readInt();
            final int rz = in.readInt();
            final String path = in.readUTF();
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in RegionHandoffRequest (S-004)");
            }
            return new RegionHandoffRequest(txId, worldId, cat, rx, rz, path);
        }
    }

    public static byte[] encodeRegionHandoffResponse(final RegionHandoffResponse resp) throws IOException {
        Objects.requireNonNull(resp, "resp");
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeBoolean(resp.success());
            out.writeInt(resp.chunksProcessed());
            out.writeLong(resp.bytesCopied());
            out.writeUTF(resp.diagnosticMessage());
        }
        return buf.toByteArray();
    }

    public static RegionHandoffResponse decodeRegionHandoffResponse(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final boolean ok = in.readBoolean();
            final int chunks = in.readInt();
            final long copied = in.readLong();
            final String diag = in.readUTF();
            return new RegionHandoffResponse(ok, chunks, copied, diag);
        }
    }

    /** Wraps {@code bodyBytes} inside the exact 30-byte {@code A.1.1} authenticated envelope. */
    public static byte[] wrapAuthenticatedEnvelope(
        final byte frameType,
        final byte[] bodyBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(bodyBytes, "bodyBytes");
        if (bodyBytes.length <= 0 || bodyBytes.length > MAX_UDP_DATAGRAM_BYTES - 30) {
            throw new IOException("Invalid LSHD A.1.1 body length: " + bodyBytes.length);
        }
        final byte[] header = buildHeaderBytes(frameType);
        final int crc = crc32c(bodyBytes);
        final byte[] tag = computeTruncatedHmac(header, bodyBytes, clusterSecret);
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(30 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(outBuf)) {
            out.write(header);
            out.writeInt(crc);
            out.write(tag);
            out.writeInt(bodyBytes.length);
            out.write(bodyBytes);
        }
        return outBuf.toByteArray();
    }

    /** Verifies {@code A.1.1} header, {@code CRC-32C}, and constant-time {@code HMAC-SHA256}. */
    public static byte[] unwrapAuthenticatedEnvelope(
        final byte[] frameBytes,
        final byte expectedType,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(frameBytes, "frameBytes");
        final byte actualType = peekFrameType(frameBytes);
        if (actualType != expectedType) {
            throw new IOException(
                "Unexpected LSHD frame type: expected 0x" + Integer.toHexString(expectedType & 0xFF)
                    + ", got 0x" + Integer.toHexString(actualType & 0xFF)
            );
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(frameBytes, 6, frameBytes.length - 6))) {
            final int expectedCrc = in.readInt();
            final byte[] receivedTag = in.readNBytes(AUTH_HMAC_TAG_BYTES);
            if (receivedTag.length != AUTH_HMAC_TAG_BYTES) {
                throw new IOException("Truncated LSHD A.1.1 HMAC tag");
            }
            final int bodyLen = in.readInt();
            if (bodyLen <= 0 || bodyLen > MAX_UDP_DATAGRAM_BYTES - 30) {
                throw new IOException("Invalid LSHD A.1.1 body length: " + bodyLen);
            }
            final byte[] bodyBytes = in.readNBytes(bodyLen);
            if (bodyBytes.length != bodyLen || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in LSHD A.1.1 body (S-004)");
            }
            if (crc32c(bodyBytes) != expectedCrc) {
                throw new IOException("CRC-32C mismatch on LSHD frame (S-004)");
            }
            final byte[] header = buildHeaderBytes(expectedType);
            final byte[] expectedTag = computeTruncatedHmac(header, bodyBytes, clusterSecret);
            if (!MessageDigest.isEqual(expectedTag, receivedTag)) {
                throw new IOException("HMAC-SHA256 authentication failed on LSHD frame (S-004)");
            }
            return bodyBytes;
        }
    }

    public static byte peekFrameType(final byte[] frameBytes) throws IOException {
        if (frameBytes == null || frameBytes.length < 6) {
            throw new IOException("Truncated LSHD frame header");
        }
        final int magic = ((frameBytes[0] & 0xFF) << 24)
            | ((frameBytes[1] & 0xFF) << 16)
            | ((frameBytes[2] & 0xFF) << 8)
            | (frameBytes[3] & 0xFF);
        if (magic != PEER_FRAME_MAGIC) {
            throw new IOException("Invalid LSHD magic: 0x" + Integer.toHexString(magic));
        }
        if (frameBytes[4] != PEER_FRAME_VERSION) {
            throw new IOException("Unsupported LSHD version: " + frameBytes[4]);
        }
        return frameBytes[5];
    }

    public static List<byte[]> encodeFragmented(
        final byte frameType,
        final int op,
        final UUID requestId,
        final String originNodeId,
        final String targetNodeId,
        final long frameSeq,
        final long timestampMillis,
        final int status,
        final byte[] fullPayload,
        final int maxChunkPayloadBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        validateFrameType(frameType);
        final byte[] payload = fullPayload == null ? new byte[0] : fullPayload;
        if (payload.length > MAX_HISTORY_REASSEMBLED_BYTES) {
            throw new IOException("History RPC payload exceeds 8 MiB cap: " + payload.length);
        }
        if (maxChunkPayloadBytes < 1 || maxChunkPayloadBytes > LAN_MAX_CHUNK_PAYLOAD_BYTES) {
            throw new IOException("maxChunkPayloadBytes out of [1, 48000]: " + maxChunkPayloadBytes);
        }
        final int chunkCount = Math.max(1, (payload.length + maxChunkPayloadBytes - 1) / maxChunkPayloadBytes);
        if (chunkCount > MAX_HISTORY_FRAGMENTS) {
            throw new IOException("History RPC fragment count exceeds 1024");
        }
        final int reassembledCrc = crc32c(payload);
        final List<byte[]> frames = new ArrayList<>(chunkCount);
        for (int i = 0; i < chunkCount; i++) {
            final int start = i * maxChunkPayloadBytes;
            final int len = Math.min(maxChunkPayloadBytes, Math.max(0, payload.length - start));
            final byte[] slice = len == 0 ? new byte[0] : Arrays.copyOfRange(payload, start, start + len);
            frames.add(encodeSingleFragment(
                new RpcFragment(
                    frameType, WIRE_VERSION, op, requestId, originNodeId, targetNodeId,
                    frameSeq + i, timestampMillis, i, chunkCount, status, reassembledCrc, slice
                ),
                clusterSecret
            ));
        }
        return frames;
    }

    public static byte[] encodeSingleFragment(
        final RpcFragment fragment,
        final @Nullable String clusterSecret
    ) throws IOException {
        validateFrameType(fragment.frameType());
        validateNodeId("originNodeId", fragment.originNodeId());
        validateNodeId("targetNodeId", fragment.targetNodeId());
        final byte[] payload = fragment.payload();
        final ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream(96 + payload.length);
        try (DataOutputStream out = new DataOutputStream(bodyBuf)) {
            out.writeByte(fragment.wireVersion());
            out.writeByte(fragment.op());
            out.writeLong(fragment.requestId().getMostSignificantBits());
            out.writeLong(fragment.requestId().getLeastSignificantBits());
            out.writeUTF(fragment.originNodeId());
            out.writeUTF(fragment.targetNodeId());
            out.writeLong(fragment.frameSeq());
            out.writeLong(fragment.timestampMillis());
            out.writeShort(fragment.chunkIndex());
            out.writeShort(fragment.chunkCount());
            out.writeByte(fragment.status());
            out.writeInt(fragment.reassembledCrc32c());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return wrapAuthenticatedEnvelope(fragment.frameType(), bodyBuf.toByteArray(), clusterSecret);
    }

    public static RpcFragment decodeFragment(
        final byte[] frameBytes,
        final byte expectedFrameType,
        final @Nullable String expectedLocalNodeId,
        final @Nullable String clusterSecret
    ) throws IOException {
        validateFrameType(expectedFrameType);
        final byte[] bodyBytes = unwrapAuthenticatedEnvelope(frameBytes, expectedFrameType, clusterSecret);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bodyBytes))) {
            final int wireVersion = in.readUnsignedByte();
            if (wireVersion != WIRE_VERSION) {
                throw new IOException("Unsupported History RPC wireVersion: " + wireVersion + " (S-004)");
            }
            final int op = in.readUnsignedByte();
            final UUID requestId = new UUID(in.readLong(), in.readLong());
            final String originNodeId = in.readUTF();
            final String targetNodeId = in.readUTF();
            validateNodeId("originNodeId", originNodeId);
            validateNodeId("targetNodeId", targetNodeId);
            if (expectedLocalNodeId != null && !expectedLocalNodeId.equals(targetNodeId)) {
                throw new IOException("History RPC targetNodeId mismatch (S-004)");
            }
            final long frameSeq = in.readLong();
            if (frameSeq <= 0L) {
                throw new IOException("Invalid frameSeq <= 0");
            }
            final long timestampMillis = in.readLong();
            final int chunkIndex = in.readUnsignedShort();
            final int chunkCount = in.readUnsignedShort();
            if (chunkCount < 1 || chunkCount > MAX_HISTORY_FRAGMENTS || chunkIndex >= chunkCount) {
                throw new IOException("Invalid chunkIndex/chunkCount");
            }
            final int status = in.readUnsignedByte();
            final int reassembledCrc32c = in.readInt();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > LAN_MAX_CHUNK_PAYLOAD_BYTES) {
                throw new IOException("Invalid payloadLen: " + payloadLen);
            }
            final byte[] payload = in.readNBytes(payloadLen);
            if (payload.length != payloadLen || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in fragment");
            }
            return new RpcFragment(
                expectedFrameType, wireVersion, op, requestId, originNodeId, targetNodeId,
                frameSeq, timestampMillis, chunkIndex, chunkCount, status, reassembledCrc32c, payload
            );
        }
    }

    public static byte[] encodeConflictCheckRequest(final ConflictCheckRequest req) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + req.coords().size() * 32);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeUTF(req.worldId());
            out.writeInt(req.rx());
            out.writeInt(req.rz());
            out.writeLong(req.earliestTargetMs());
            out.writeLong(req.upperBoundMs());
            out.writeInt(req.coords().size());
            for (final ConflictCheckCoord c : req.coords()) {
                out.writeInt(c.x());
                out.writeInt(c.y());
                out.writeInt(c.z());
                out.writeLong(c.lastTargetMs());
                out.writeLong(c.lastTargetLeaseEpoch());
                out.writeInt(c.lastTargetEventSeq());
            }
        }
        return buf.toByteArray();
    }

    public static ConflictCheckRequest decodeConflictCheckRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final String worldId = in.readUTF();
            final int rx = in.readInt();
            final int rz = in.readInt();
            final long earliestMs = in.readLong();
            final long upperMs = in.readLong();
            final int count = in.readInt();
            if (count < 0 || count > MAX_VOXEL_OPS) {
                throw new IOException("ConflictCheckRequest coordCount out of bounds: " + count);
            }
            final List<ConflictCheckCoord> coords = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                coords.add(new ConflictCheckCoord(
                    in.readInt(), in.readInt(), in.readInt(), in.readLong(), in.readLong(), in.readInt()
                ));
            }
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in ConflictCheckRequest");
            }
            return new ConflictCheckRequest(worldId, rx, rz, earliestMs, upperMs, coords);
        }
    }

    public static byte[] encodeConflictCheckResponse(final ConflictCheckResponse resp) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + resp.conflicts().size() * 48);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(resp.coverageFlags());
            out.writeInt(resp.minCoveredEpochId());
            out.writeInt(resp.maxCoveredEpochId());
            out.writeLong(resp.maxCoveredTimeMs());
            out.writeInt(resp.conflicts().size());
            for (final ConflictEntry c : resp.conflicts()) {
                out.writeInt(c.x());
                out.writeInt(c.y());
                out.writeInt(c.z());
                out.writeLong(c.laterActorUuid().getMostSignificantBits());
                out.writeLong(c.laterActorUuid().getLeastSignificantBits());
                out.writeUTF(c.laterActorName());
                out.writeLong(c.laterTimeMs());
                out.writeByte(c.laterAction());
            }
        }
        return buf.toByteArray();
    }

    public static ConflictCheckResponse decodeConflictCheckResponse(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int flags = in.readUnsignedByte();
            final int minEp = in.readInt();
            final int maxEp = in.readInt();
            final long maxMs = in.readLong();
            final int count = in.readInt();
            if (count < 0 || count > MAX_VOXEL_OPS) {
                throw new IOException("ConflictCheckResponse conflictCount out of bounds: " + count);
            }
            final List<ConflictEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(new ConflictEntry(
                    in.readInt(), in.readInt(), in.readInt(),
                    new UUID(in.readLong(), in.readLong()),
                    in.readUTF(), in.readLong(), in.readUnsignedByte()
                ));
            }
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in ConflictCheckResponse");
            }
            return new ConflictCheckResponse(flags, minEp, maxEp, maxMs, entries);
        }
    }

    public static byte[] encodeStorageMaintRequest(final StorageMaintRequest req) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(req.txId().getMostSignificantBits());
            out.writeLong(req.txId().getLeastSignificantBits());
            out.writeLong(req.actorUuid().getMostSignificantBits());
            out.writeLong(req.actorUuid().getLeastSignificantBits());
            out.writeUTF(req.actorName());
            out.writeByte(req.maintOp());
            out.writeByte(req.targetSubsystemMask());
            out.writeLong(req.cutoffTimeMs());
            out.writeByte(req.sidecarModeOrdinal());
            out.writeLong(req.confirmTokenHash64());
        }
        return buf.toByteArray();
    }

    public static StorageMaintRequest decodeStorageMaintRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final UUID actorUuid = new UUID(in.readLong(), in.readLong());
            final String actorName = in.readUTF();
            final int maintOp = in.readUnsignedByte();
            final int mask = in.readUnsignedByte();
            final long cutoff = in.readLong();
            final int sidecarMode = in.readUnsignedByte();
            final long tokenHash = in.readLong();
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in StorageMaintRequest");
            }
            return new StorageMaintRequest(txId, actorUuid, actorName, maintOp, mask, cutoff, sidecarMode, tokenHash);
        }
    }

    public static byte[] encodeStorageMaintResponse(final StorageMaintResponse resp) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(resp.txId().getMostSignificantBits());
            out.writeLong(resp.txId().getLeastSignificantBits());
            out.writeByte(resp.maintOp());
            out.writeInt(resp.purgedSegments());
            out.writeLong(resp.reclaimedBytes());
            out.writeInt(resp.rebuiltSidecars());
            out.writeByte(resp.activeSidecarModeOrdinal());
            out.writeLong(resp.durationMs());
            out.writeUTF(resp.diagnosticMessage());
        }
        return buf.toByteArray();
    }

    public static StorageMaintResponse decodeStorageMaintResponse(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final int maintOp = in.readUnsignedByte();
            final int purged = in.readInt();
            final long reclaimed = in.readLong();
            final int rebuilt = in.readInt();
            final int scMode = in.readUnsignedByte();
            final long dur = in.readLong();
            final String diag = in.readUTF();
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in StorageMaintResponse");
            }
            return new StorageMaintResponse(txId, maintOp, purged, reclaimed, rebuilt, scMode, dur, diag);
        }
    }

    public static byte[] encodeWalAppendRequest(final WalAppendRequest req) throws IOException {
        final byte[] payload = req.payload();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(65 + payload.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(req.txId().getMostSignificantBits());
            out.writeLong(req.txId().getLeastSignificantBits());
            out.writeUTF(req.worldId());
            out.writeUTF(req.storageCategory());
            out.writeInt(req.rx());
            out.writeInt(req.rz());
            out.writeShort(req.chunkIndex());
            out.writeLong(req.contentHash64());
            out.writeInt(payload.length);
            out.write(payload);
            out.writeByte(req.recordKind());
        }
        return buf.toByteArray();
    }

    public static WalAppendRequest decodeWalAppendRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final String worldId = in.readUTF();
            final String category = in.readUTF();
            final int rx = in.readInt();
            final int rz = in.readInt();
            final int chunkIndex = in.readUnsignedShort();
            final long hash64 = in.readLong();
            final int len = in.readInt();
            if (len < 1 || len > MAX_HISTORY_REASSEMBLED_BYTES) {
                throw new IOException("Invalid WalAppendRequest payloadLen: " + len);
            }
            final byte[] payload = in.readNBytes(len);
            if (payload.length != len) {
                throw new IOException("Truncated WalAppendRequest payload");
            }
            final byte recordKind;
            final int remaining = in.available();
            if (remaining == 1) {
                recordKind = in.readByte();
                if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
                    throw new IOException(
                        "Invalid GWAL recordKind in WalAppendRequest: 0x" + Integer.toHexString(recordKind & 0xFF)
                    );
                }
            } else if (remaining == 0) {
                recordKind = SingleSegmentChunkWal.inferRecordKind(category, payload);
            } else {
                throw new IOException("Trailing bytes in WalAppendRequest: " + remaining);
            }
            return new WalAppendRequest(txId, worldId, category, rx, rz, chunkIndex, hash64, payload, recordKind);
        }
    }

    /** Writes a 4-byte Big-Endian length-prefixed frame over a loopback Unix socket stream. */
    public static void writeLengthPrefixedFrame(final WritableByteChannel ch, final byte[] frame) throws IOException {
        if (frame.length <= 0 || frame.length > MAX_UDP_DATAGRAM_BYTES) {
            throw new IOException("IPC frame length out of bounds: " + frame.length);
        }
        final ByteBuffer buf = ByteBuffer.allocate(4 + frame.length);
        buf.putInt(frame.length);
        buf.put(frame);
        buf.flip();
        while (buf.hasRemaining()) {
            final int n = ch.write(buf);
            if (n < 0) {
                throw new EOFException("IPC socket closed during write");
            }
        }
    }

    /** Reads a 4-byte Big-Endian length-prefixed frame from a loopback Unix socket stream, or {@code null} on EOF. */
    public static byte @Nullable [] readLengthPrefixedFrame(final ReadableByteChannel ch) throws IOException {
        final ByteBuffer lenBuf = ByteBuffer.allocate(4);
        while (lenBuf.hasRemaining()) {
            final int n = ch.read(lenBuf);
            if (n < 0) {
                if (lenBuf.position() == 0) {
                    return null;
                }
                throw new EOFException("Truncated IPC frame length prefix");
            }
        }
        lenBuf.flip();
        final int len = lenBuf.getInt();
        if (len <= 0 || len > MAX_UDP_DATAGRAM_BYTES) {
            throw new IOException("Invalid IPC frame length: " + len + " (S-004)");
        }
        final byte[] data = new byte[len];
        final ByteBuffer bodyBuf = ByteBuffer.wrap(data);
        while (bodyBuf.hasRemaining()) {
            final int n = ch.read(bodyBuf);
            if (n < 0) {
                throw new EOFException("Truncated IPC frame payload");
            }
        }
        return data;
    }

    /** Bounded fragment reassembler matching {@code LshdHistoryRpcCodec.FragmentReassembler}. */
    public static final class FragmentReassembler {

        private static final class StreamState {
            final byte frameType;
            final int op;
            final UUID requestId;
            final String originNodeId;
            final String targetNodeId;
            final long firstFrameSeq;
            final long timestampMillis;
            final int status;
            final int expectedCrc32c;
            final byte[][] chunks;
            int receivedCount;
            long totalBytes;
            long lastTouchMs;

            StreamState(final RpcFragment first, final long nowMs) {
                this.frameType = first.frameType();
                this.op = first.op();
                this.requestId = first.requestId();
                this.originNodeId = first.originNodeId();
                this.targetNodeId = first.targetNodeId();
                this.firstFrameSeq = first.frameSeq();
                this.timestampMillis = first.timestampMillis();
                this.status = first.status();
                this.expectedCrc32c = first.reassembledCrc32c();
                this.chunks = new byte[first.chunkCount()][];
                this.lastTouchMs = nowMs;
            }
        }

        public record OfferOutcome(int statusCode, @Nullable ReassembledRpc completed) {
        }

        private final Map<UUID, StreamState> streams = new LinkedHashMap<>();
        private long inflightBytes = 0L;

        public synchronized OfferOutcome offer(final RpcFragment fragment, final long nowMs) {
            evictExpiredLocked(nowMs);
            if (fragment.chunkCount() == 1 && fragment.chunkIndex() == 0) {
                final byte[] payload = fragment.payload();
                if (crc32c(payload) != fragment.reassembledCrc32c()) {
                    return new OfferOutcome(STATUS_CORRUPT_ARCHIVE, null);
                }
                return new OfferOutcome(
                    STATUS_OK,
                    new ReassembledRpc(
                        fragment.frameType(), fragment.op(), fragment.requestId(),
                        fragment.originNodeId(), fragment.targetNodeId(), fragment.frameSeq(),
                        fragment.timestampMillis(), fragment.status(), payload
                    )
                );
            }
            StreamState state = this.streams.get(fragment.requestId());
            if (state == null) {
                if (this.streams.size() >= MAX_INFLIGHT_STREAMS) {
                    return new OfferOutcome(STATUS_BUSY_BACKPRESSURE, null);
                }
                state = new StreamState(fragment, nowMs);
                this.streams.put(fragment.requestId(), state);
            } else if (state.chunks.length != fragment.chunkCount()
                || state.expectedCrc32c != fragment.reassembledCrc32c()
                || state.op != fragment.op()) {
                removeStreamLocked(fragment.requestId());
                return new OfferOutcome(STATUS_CORRUPT_ARCHIVE, null);
            }
            final byte[] slice = fragment.payload();
            if (state.chunks[fragment.chunkIndex()] == null) {
                if (state.totalBytes + slice.length > MAX_HISTORY_REASSEMBLED_BYTES
                    || this.inflightBytes + slice.length > MAX_INFLIGHT_REASSEMBLY_BYTES) {
                    removeStreamLocked(fragment.requestId());
                    return new OfferOutcome(STATUS_BUSY_BACKPRESSURE, null);
                }
                state.chunks[fragment.chunkIndex()] = slice;
                state.receivedCount++;
                state.totalBytes += slice.length;
                this.inflightBytes += slice.length;
            }
            state.lastTouchMs = nowMs;
            if (state.receivedCount < state.chunks.length) {
                return new OfferOutcome(STATUS_OK, null);
            }
            final byte[] full = new byte[(int) state.totalBytes];
            int pos = 0;
            for (final byte[] c : state.chunks) {
                System.arraycopy(c, 0, full, pos, c.length);
                pos += c.length;
            }
            removeStreamLocked(fragment.requestId());
            if (crc32c(full) != state.expectedCrc32c) {
                return new OfferOutcome(STATUS_CORRUPT_ARCHIVE, null);
            }
            return new OfferOutcome(
                STATUS_OK,
                new ReassembledRpc(
                    state.frameType, state.op, state.requestId, state.originNodeId,
                    state.targetNodeId, state.firstFrameSeq, state.timestampMillis, state.status, full
                )
            );
        }

        private void evictExpiredLocked(final long nowMs) {
            final Iterator<Map.Entry<UUID, StreamState>> it = this.streams.entrySet().iterator();
            while (it.hasNext()) {
                final Map.Entry<UUID, StreamState> e = it.next();
                if (nowMs - e.getValue().lastTouchMs > REASSEMBLY_TTL_MS) {
                    this.inflightBytes = Math.max(0L, this.inflightBytes - e.getValue().totalBytes);
                    it.remove();
                }
            }
        }

        private void removeStreamLocked(final UUID requestId) {
            final StreamState removed = this.streams.remove(requestId);
            if (removed != null) {
                this.inflightBytes = Math.max(0L, this.inflightBytes - removed.totalBytes);
            }
        }
    }

    /** Per-{@code (originNodeId, frameType)} monotonic {@code frameSeq} anti-replay and clock-skew guard. */
    public static final class ReplayAndClockGuard {
        private final long clockSkewMaxMs;
        private final ConcurrentHashMap<String, Long> highWaterSeq = new ConcurrentHashMap<>();

        public ReplayAndClockGuard(final long clockSkewMaxMs) {
            if (clockSkewMaxMs <= 0L) {
                throw new IllegalArgumentException("clockSkewMaxMs must be > 0");
            }
            this.clockSkewMaxMs = clockSkewMaxMs;
        }

        public boolean accept(
            final String originNodeId,
            final byte frameType,
            final long frameSeq,
            final long timestampMillis,
            final long nowMs
        ) {
            if (frameSeq <= 0L || Math.abs(nowMs - timestampMillis) > this.clockSkewMaxMs) {
                return false;
            }
            final String key = originNodeId + "#" + (frameType & 0xFF);
            final boolean[] accepted = new boolean[1];
            this.highWaterSeq.compute(key, (ignored, prev) -> {
                if (prev != null && frameSeq <= prev) {
                    accepted[0] = false;
                    return prev;
                }
                accepted[0] = true;
                return frameSeq;
            });
            return accepted[0];
        }
    }

    /** Bounded FIFO idempotency cache ({@code 4,096} entries, {@code 300 s} TTL) for {@code 0x28} mutations. */
    public static final class IdempotencyCache {
        private record CachedEntry(byte[] responsePayload, long storedAtMs) {
            @Override
            public boolean equals(final Object obj) {
                if (this == obj) {
                    return true;
                }
                if (!(obj instanceof CachedEntry other)) {
                    return false;
                }
                return this.storedAtMs == other.storedAtMs
                    && Arrays.equals(this.responsePayload, other.responsePayload);
            }

            @Override
            public int hashCode() {
                return 31 * Arrays.hashCode(this.responsePayload) + Long.hashCode(this.storedAtMs);
            }

            @Override
            public String toString() {
                return "CachedEntry[responsePayload=" + Arrays.toString(this.responsePayload)
                    + ", storedAtMs=" + this.storedAtMs + "]";
            }
        }

        private final Map<UUID, CachedEntry> cache = new LinkedHashMap<>();

        public synchronized byte @Nullable [] lookup(final UUID txKey, final long nowMs) {
            evictExpiredLocked(nowMs);
            final CachedEntry e = this.cache.get(txKey);
            return e != null ? Arrays.copyOf(e.responsePayload, e.responsePayload.length) : null;
        }

        public synchronized void record(final UUID txKey, final byte[] responsePayload, final long nowMs) {
            evictExpiredLocked(nowMs);
            if (this.cache.size() >= IDEMPOTENCY_MAX_ENTRIES && !this.cache.containsKey(txKey)) {
                final Iterator<UUID> it = this.cache.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            this.cache.put(txKey, new CachedEntry(Arrays.copyOf(responsePayload, responsePayload.length), nowMs));
        }

        private void evictExpiredLocked(final long nowMs) {
            final Iterator<Map.Entry<UUID, CachedEntry>> it = this.cache.entrySet().iterator();
            while (it.hasNext()) {
                if (nowMs - it.next().getValue().storedAtMs > IDEMPOTENCY_TTL_MS) {
                    it.remove();
                }
            }
        }
    }

    public static int crc32c(final byte[] bytes) {
        if (bytes.length == 0) {
            return 0;
        }
        final CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }

    private static byte[] buildHeaderBytes(final byte frameType) {
        return new byte[] {
            (byte) ((PEER_FRAME_MAGIC >>> 24) & 0xFF),
            (byte) ((PEER_FRAME_MAGIC >>> 16) & 0xFF),
            (byte) ((PEER_FRAME_MAGIC >>> 8) & 0xFF),
            (byte) (PEER_FRAME_MAGIC & 0xFF),
            PEER_FRAME_VERSION,
            frameType
        };
    }

    private static byte[] computeTruncatedHmac(
        final byte[] header,
        final byte[] bodyBytes,
        final @Nullable String clusterSecret
    ) throws IOException {
        if (clusterSecret == null || clusterSecret.isEmpty()) {
            return new byte[AUTH_HMAC_TAG_BYTES];
        }
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(clusterSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(header);
            mac.update(bodyBytes);
            return Arrays.copyOf(mac.doFinal(), AUTH_HMAC_TAG_BYTES);
        } catch (final GeneralSecurityException ex) {
            throw new IOException("Failed computing LSHD HMAC-SHA256 tag", ex);
        }
    }

    private static void validateFrameType(final byte frameType) throws IOException {
        if (frameType != FRAME_HISTORY_QUERY_RPC && frameType != FRAME_HISTORY_APPLY_RPC) {
            throw new IOException("Expected 0x27 or 0x28 frameType, got 0x" + Integer.toHexString(frameType & 0xFF));
        }
    }

    private static void validateNodeId(final String label, final String value) throws IOException {
        if (value == null || value.isBlank() || value.length() > MAX_NODE_ID_CHARS) {
            throw new IOException(label + " must be 1..64 non-blank chars");
        }
    }
}
