package dev.leafcraft.goldleaf.sharding;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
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
import org.jspecify.annotations.Nullable;

/**
 * Authenticated {@code LSHD} v1 wire codec and bounded reassembler for {@code 0x27}
 * ({@link GoldLeafShardPeerTransport#FRAME_HISTORY_QUERY_RPC}) and {@code 0x28}
 * ({@link GoldLeafShardPeerTransport#FRAME_HISTORY_APPLY_RPC}) ({@code goldleaf-ADR-054} §5.4,
 * {@code goldleaf-ADR-055} §4.3, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Wraps every UDP datagram in the {@code A.1.1} 30-byte authenticated envelope
 * ({@code CRC-32C} + constant-time 16-byte {@code HMAC-SHA256}), enforces zero outer Zstd/Zlib/LZ4
 * compression, supports MTU-safe fragmentation ({@code 960 B} WAN / {@code 48,000 B} LAN ceiling)
 * with {@code 8 MiB} reassembly cap, bounded inflight streams ({@code 64} / {@code 32 MiB} /
 * {@code 15 s} TTL), monotonic replay + clock-skew fencing, and {@code 4,096}-entry idempotency
 * deduplication for {@code 0x28} mutating transactions.</p>
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-055, goldleaf-ADR-036
 * @trace REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004, S-005
 */
public final class LshdHistoryRpcCodec {

    public static final int WIRE_VERSION = 1;
    public static final int MAX_NODE_ID_CHARS = 64;
    public static final int MAX_HISTORY_FRAGMENTS = 1_024;
    public static final int WAN_CHUNK_PAYLOAD_BYTES = 960;
    public static final int LAN_MAX_CHUNK_PAYLOAD_BYTES = 48_000;
    public static final int MAX_HISTORY_REASSEMBLED_BYTES = 8 * 1024 * 1024;
    public static final int MAX_INFLIGHT_STREAMS = 64;
    public static final long MAX_INFLIGHT_REASSEMBLY_BYTES = 32L * 1024L * 1024L;
    public static final long REASSEMBLY_TTL_MS = 15_000L;
    public static final int IDEMPOTENCY_MAX_ENTRIES = 4_096;
    public static final long IDEMPOTENCY_TTL_MS = 300_000L;
    public static final int MAX_VOXEL_OPS = 65_536;
    public static final int MAX_STATE_PALETTE = 4_096;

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

    // 0x27 Read-only Query RPC ops (request | response = op | 0x80)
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
    public static final int HQ_OP_FRAG_ACK = 0x07;
    /** Read-only clip listing ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HQ_OP_CLIP_LIST = 0x09;
    public static final int HQ_OP_CLIP_LIST_RESP = 0x89;
    /** Read-only clip bytes fetch ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HQ_OP_CLIP_FETCH = 0x0A;
    public static final int HQ_OP_CLIP_FETCH_RESP = 0x8A;

    // 0x28 Lease-fenced Mutating Apply & Maintenance RPC ops
    public static final int HA_OP_REGION_APPLY = 0x01;
    public static final int HA_OP_REGION_APPLY_RESP = 0x81;
    public static final int HA_OP_PLAYERDATA_SYNC = 0x02;
    public static final int HA_OP_PLAYERDATA_SYNC_RESP = 0x82;
    public static final int HA_OP_UNDO_EXEC = 0x03;
    public static final int HA_OP_UNDO_EXEC_RESP = 0x83;
    public static final int HA_OP_OFFLINE_PATCH = 0x04;
    public static final int HA_OP_OFFLINE_PATCH_RESP = 0x84;
    public static final int HA_OP_STORAGE_MAINT = 0x05;
    public static final int HA_OP_STORAGE_MAINT_RESP = 0x85;
    public static final int HA_OP_FRAG_ACK = 0x07;
    /** Multi-shard clip GOP fragment shipping into {@code GWAL} {@code 0x04} ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HA_OP_CLIP_FRAGMENT_SHIP = 0x09;
    public static final int HA_OP_CLIP_FRAGMENT_SHIP_RESP = 0x89;
    /** Clip pin/unpin/purge/retention maintenance ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public static final int HA_OP_CLIP_MAINT = 0x0A;
    public static final int HA_OP_CLIP_MAINT_RESP = 0x8A;

    // Clip maintenance sub-ops (HA_OP_CLIP_MAINT)
    public static final int CLIP_MAINT_PIN = 1;
    public static final int CLIP_MAINT_UNPIN = 2;
    public static final int CLIP_MAINT_PURGE = 3;
    public static final int CLIP_MAINT_SWEEP = 4;

    // HA_OP_REGION_APPLY source kinds & flags
    public static final int SOURCE_REWIND = 1;
    public static final int SOURCE_ROLLBACK = 2;
    public static final int SOURCE_UNDO = 3;

    public static final int FLAG_COMMIT_PRE_OP_UNDO = 1 << 0;
    public static final int FLAG_DRY_RUN_VALIDATE = 1 << 1;
    public static final int FLAG_ENFORCE_CLAIMS_S003 = 1 << 2;
    public static final int FLAG_OVERRIDE_PRIVILEGED = 1 << 3;

    // HA_OP_PLAYERDATA_SYNC phases & states
    public static final int PD_PHASE_FENCE_AND_CAPTURE_UNDO = 1;
    public static final int PD_PHASE_APPLY_PLAYERDATA = 2;
    public static final int PD_PHASE_RELEASE_FENCE_ABORT = 3;

    public static final int PD_STATE_ONLINE_FENCED = 0;
    public static final int PD_STATE_ONLINE_APPLIED = 1;
    public static final int PD_STATE_OFFLINE_NOT_HOSTED = 2;
    public static final int PD_STATE_MID_HANDOFF_ABORT = 3;
    public static final int PD_STATE_RELEASED = 4;

    // Coverage flags
    public static final int COVERAGE_COMPLETE = 1 << 0;
    public static final int COVERAGE_PARTIAL_DEGRADED = 1 << 1;
    public static final int COVERAGE_SIDECAR_FALLBACK = 1 << 2;
    public static final int COVERAGE_HAS_MORE = 1 << 3;

    private LshdHistoryRpcCodec() {
    }

    /** Decoded shared fragment header and slice inside {@code 0x27} / {@code 0x28} envelopes. */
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

    /** Fully reassembled, CRC-32C verified RPC message ready for op dispatch. */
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

    /** Packed 48-bit voxel edit op inside {@code HA_OP_REGION_APPLY} / {@code HA_OP_OFFLINE_PATCH}. */
    public record PackedVoxelOp(int localChunkIdx, int localYzx, int sectionY, int paletteIdx) {
        public PackedVoxelOp {
            if (localChunkIdx < 0 || localChunkIdx > 1023) {
                throw new IllegalArgumentException("localChunkIdx out of [0, 1023]: " + localChunkIdx);
            }
            if (localYzx < 0 || localYzx > 4095) {
                throw new IllegalArgumentException("localYzx out of [0, 4095]: " + localYzx);
            }
            if (sectionY < -128 || sectionY > 127) {
                throw new IllegalArgumentException("sectionY out of [-128, 127]: " + sectionY);
            }
            if (paletteIdx < 0 || paletteIdx > 65535) {
                throw new IllegalArgumentException("paletteIdx out of [0, 65535]: " + paletteIdx);
            }
        }

        /** Encodes into 48 bits Big-Endian with top 2 bits fixed to {@code 0} (fail-closed). */
        public long toPacked48() {
            return (((long) (this.localChunkIdx & 0x3FF)) << 36)
                | (((long) (this.localYzx & 0xFFF)) << 24)
                | (((long) (this.sectionY & 0xFF)) << 16)
                | ((long) (this.paletteIdx & 0xFFFF));
        }

        public static PackedVoxelOp fromPacked48(final long raw48) throws IOException {
            if ((raw48 & (0x3L << 46)) != 0L) {
                throw new IOException("Reserved bits[47:46] in PackedVoxelOp must be 0 (S-004)");
            }
            final int localChunkIdx = (int) ((raw48 >>> 36) & 0x3FFL);
            final int localYzx = (int) ((raw48 >>> 24) & 0xFFFL);
            final int sectionY = (byte) ((raw48 >>> 16) & 0xFFL);
            final int paletteIdx = (int) (raw48 & 0xFFFFL);
            return new PackedVoxelOp(localChunkIdx, localYzx, sectionY, paletteIdx);
        }
    }

    /** Structured {@code HA_OP_REGION_APPLY} request payload ({@code 0x28} op {@code 0x01}). */
    public record RegionApplyRequest(
        UUID txId,
        UUID undoId,
        UUID actorUuid,
        String actorName,
        int sourceKind,
        String worldId,
        int rx,
        int rz,
        long expectedLeaseEpoch,
        int flags,
        int containerPolicy,
        int conflictPolicy,
        int layerMask,
        int batchSeq,
        int batchTotal,
        int dictEpochId,
        int dictCrc32c,
        List<String> statePalette,
        List<PackedVoxelOp> voxelOps
    ) {
        public RegionApplyRequest {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(undoId, "undoId");
            Objects.requireNonNull(actorUuid, "actorUuid");
            Objects.requireNonNull(actorName, "actorName");
            Objects.requireNonNull(worldId, "worldId");
            statePalette = List.copyOf(statePalette);
            voxelOps = List.copyOf(voxelOps);
        }
    }

    /** Structured {@code HA_OP_REGION_APPLY} response payload ({@code 0x28} op {@code 0x81}). */
    public record RegionApplyResponse(
        UUID txId,
        UUID undoId,
        String worldId,
        int rx,
        int rz,
        int batchSeq,
        long observedLeaseEpoch,
        int appliedBlocks,
        int skippedClaimBlocks,
        int skippedConflictBlocks,
        int appliedBlockEntities,
        int quarantinedContainers,
        int appliedEntities,
        int undoCheckpointEpochId,
        String diagnosticMessage
    ) {
        public RegionApplyResponse {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(undoId, "undoId");
            Objects.requireNonNull(worldId, "worldId");
            diagnosticMessage = diagnosticMessage == null ? "" : diagnosticMessage;
        }
    }

    /** Structured 2-phase {@code HA_OP_PLAYERDATA_SYNC} request ({@code 0x28} op {@code 0x02}). */
    public record PlayerDataSyncRequest(
        UUID txId,
        UUID undoId,
        UUID actorUuid,
        String actorName,
        int phase,
        UUID targetPlayerUuid,
        int targetSnapshotEpochId,
        long targetWallTimeMs,
        byte[] dictNbtBytes
    ) {
        public PlayerDataSyncRequest {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(undoId, "undoId");
            Objects.requireNonNull(actorUuid, "actorUuid");
            Objects.requireNonNull(actorName, "actorName");
            Objects.requireNonNull(targetPlayerUuid, "targetPlayerUuid");
            dictNbtBytes = dictNbtBytes != null ? Arrays.copyOf(dictNbtBytes, dictNbtBytes.length) : new byte[0];
        }

        @Override
        public byte[] dictNbtBytes() {
            return Arrays.copyOf(this.dictNbtBytes, this.dictNbtBytes.length);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof PlayerDataSyncRequest other)) {
                return false;
            }
            return this.phase == other.phase
                && this.targetSnapshotEpochId == other.targetSnapshotEpochId
                && this.targetWallTimeMs == other.targetWallTimeMs
                && this.txId.equals(other.txId)
                && this.undoId.equals(other.undoId)
                && this.actorUuid.equals(other.actorUuid)
                && this.actorName.equals(other.actorName)
                && this.targetPlayerUuid.equals(other.targetPlayerUuid)
                && Arrays.equals(this.dictNbtBytes, other.dictNbtBytes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.txId, this.undoId, this.actorUuid, this.actorName, this.phase,
                this.targetPlayerUuid, this.targetSnapshotEpochId, this.targetWallTimeMs
            );
            return 31 * result + Arrays.hashCode(this.dictNbtBytes);
        }

        @Override
        public String toString() {
            return "PlayerDataSyncRequest[txId=" + this.txId
                + ", undoId=" + this.undoId
                + ", actorUuid=" + this.actorUuid
                + ", actorName=" + this.actorName
                + ", phase=" + this.phase
                + ", targetPlayerUuid=" + this.targetPlayerUuid
                + ", targetSnapshotEpochId=" + this.targetSnapshotEpochId
                + ", targetWallTimeMs=" + this.targetWallTimeMs
                + ", dictNbtBytes=" + Arrays.toString(this.dictNbtBytes) + "]";
        }
    }

    /** Structured {@code HA_OP_PLAYERDATA_SYNC} response ({@code 0x28} op {@code 0x82}). */
    public record PlayerDataSyncResponse(
        UUID txId,
        UUID undoId,
        UUID targetPlayerUuid,
        int phase,
        int playerState,
        int undoPlayerDataEpochId,
        String diagnosticMessage
    ) {
        public PlayerDataSyncResponse {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(undoId, "undoId");
            Objects.requireNonNull(targetPlayerUuid, "targetPlayerUuid");
            diagnosticMessage = diagnosticMessage == null ? "" : diagnosticMessage;
        }
    }

    /** Structured {@code HQ_OP_CONFLICT_CHECK} request ({@code 0x27} op {@code 0x05}). */
    public record ConflictCheckCoord(int x, int y, int z, long lastTargetMs, long lastTargetLeaseEpoch, int lastTargetEventSeq) {
    }

    /** Structured {@code HQ_OP_CONFLICT_CHECK} request payload. */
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

    /** Structured {@code HQ_OP_CONFLICT_CHECK} response entry. */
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

    /** Structured {@code HQ_OP_CONFLICT_CHECK} response payload ({@code 0x27} op {@code 0x85}). */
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

        public boolean isCoverageComplete() {
            return (this.coverageFlags & COVERAGE_COMPLETE) != 0;
        }
    }

    /** Computes Castagnoli CRC-32C over {@code bytes}. */
    public static int crc32c(final byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return 0;
        }
        final CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }

    /**
     * Fragments {@code fullPayload} into one or more authenticated {@code A.1.1} UDP frames
     * (default {@link #WAN_CHUNK_PAYLOAD_BYTES} = {@code 960 B}, capped at
     * {@link #LAN_MAX_CHUNK_PAYLOAD_BYTES}).
     */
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
        validateNodeId("originNodeId", originNodeId);
        validateNodeId("targetNodeId", targetNodeId);
        Objects.requireNonNull(requestId, "requestId");
        if (frameSeq <= 0L) {
            throw new IOException("frameSeq must be > 0, got " + frameSeq);
        }
        final byte[] payload = fullPayload == null ? new byte[0] : fullPayload;
        if (payload.length > MAX_HISTORY_REASSEMBLED_BYTES) {
            throw new IOException("History RPC payload exceeds 8 MiB cap: " + payload.length);
        }
        if (maxChunkPayloadBytes < 1 || maxChunkPayloadBytes > LAN_MAX_CHUNK_PAYLOAD_BYTES) {
            throw new IOException("maxChunkPayloadBytes out of [1, 48000]: " + maxChunkPayloadBytes);
        }
        final int chunkCount = Math.max(1, (payload.length + maxChunkPayloadBytes - 1) / maxChunkPayloadBytes);
        if (chunkCount > MAX_HISTORY_FRAGMENTS) {
            throw new IOException("History RPC fragment count exceeds 1024: " + chunkCount);
        }
        final int reassembledCrc = crc32c(payload);
        final List<byte[]> frames = new ArrayList<>(chunkCount);
        for (int i = 0; i < chunkCount; i++) {
            final int start = i * maxChunkPayloadBytes;
            final int len = Math.min(maxChunkPayloadBytes, Math.max(0, payload.length - start));
            final byte[] slice = len == 0 ? new byte[0] : Arrays.copyOfRange(payload, start, start + len);
            final RpcFragment fragment = new RpcFragment(
                frameType,
                WIRE_VERSION,
                op,
                requestId,
                originNodeId,
                targetNodeId,
                frameSeq + i,
                timestampMillis,
                i,
                chunkCount,
                status,
                reassembledCrc,
                slice
            );
            frames.add(encodeSingleFragment(fragment, clusterSecret));
        }
        return frames;
    }

    /** Encodes one authenticated {@code 0x27} or {@code 0x28} UDP datagram. */
    public static byte[] encodeSingleFragment(
        final RpcFragment fragment,
        final @Nullable String clusterSecret
    ) throws IOException {
        Objects.requireNonNull(fragment, "fragment");
        validateFrameType(fragment.frameType());
        if (fragment.wireVersion() != WIRE_VERSION) {
            throw new IOException("Unsupported History RPC wireVersion: " + fragment.wireVersion());
        }
        validateNodeId("originNodeId", fragment.originNodeId());
        validateNodeId("targetNodeId", fragment.targetNodeId());
        if (fragment.frameSeq() <= 0L) {
            throw new IOException("frameSeq must be > 0");
        }
        if (fragment.chunkCount() < 1 || fragment.chunkCount() > MAX_HISTORY_FRAGMENTS) {
            throw new IOException("chunkCount out of [1, 1024]: " + fragment.chunkCount());
        }
        if (fragment.chunkIndex() < 0 || fragment.chunkIndex() >= fragment.chunkCount()) {
            throw new IOException("chunkIndex out of bounds: " + fragment.chunkIndex());
        }
        final byte[] payload = fragment.payload();
        if (payload.length > LAN_MAX_CHUNK_PAYLOAD_BYTES) {
            throw new IOException("Fragment payloadLen exceeds LAN ceiling: " + payload.length);
        }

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
        return GoldLeafShardPeerTransport.wrapAuthenticatedEnvelope(
            fragment.frameType(),
            bodyBuf.toByteArray(),
            clusterSecret
        );
    }

    /** Verifies {@code A.1.1} HMAC/CRC-32C envelope and decodes a {@link RpcFragment} fail-closed. */
    public static RpcFragment decodeFragment(
        final byte[] frameBytes,
        final byte expectedFrameType,
        final @Nullable String expectedLocalNodeId,
        final @Nullable String clusterSecret
    ) throws IOException {
        validateFrameType(expectedFrameType);
        final byte[] bodyBytes = GoldLeafShardPeerTransport.unwrapAuthenticatedEnvelope(
            frameBytes,
            expectedFrameType,
            clusterSecret
        );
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
                throw new IOException(
                    "History RPC targetNodeId mismatch: expected '" + expectedLocalNodeId
                        + "', got '" + targetNodeId + "' (S-004)"
                );
            }
            final long frameSeq = in.readLong();
            if (frameSeq <= 0L) {
                throw new IOException("Invalid History RPC frameSeq <= 0: " + frameSeq);
            }
            final long timestampMillis = in.readLong();
            final int chunkIndex = in.readUnsignedShort();
            final int chunkCount = in.readUnsignedShort();
            if (chunkCount < 1 || chunkCount > MAX_HISTORY_FRAGMENTS) {
                throw new IOException("Invalid History RPC chunkCount: " + chunkCount);
            }
            if (chunkIndex >= chunkCount) {
                throw new IOException("Invalid History RPC chunkIndex " + chunkIndex + " >= " + chunkCount);
            }
            final int status = in.readUnsignedByte();
            final int reassembledCrc32c = in.readInt();
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > LAN_MAX_CHUNK_PAYLOAD_BYTES) {
                throw new IOException("Invalid History RPC payloadLen: " + payloadLen);
            }
            final byte[] payload = in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                throw new IOException("Truncated History RPC fragment payload");
            }
            if (in.available() != 0) {
                throw new IOException("Unexpected trailing bytes in History RPC fragment: " + in.available());
            }
            return new RpcFragment(
                expectedFrameType,
                wireVersion,
                op,
                requestId,
                originNodeId,
                targetNodeId,
                frameSeq,
                timestampMillis,
                chunkIndex,
                chunkCount,
                status,
                reassembledCrc32c,
                payload
            );
        }
    }

    /** Encodes {@link RegionApplyRequest} ({@code HA_OP_REGION_APPLY}) in Big-Endian with 48-bit voxel ops. */
    public static byte[] encodeRegionApplyRequest(final RegionApplyRequest req) throws IOException {
        Objects.requireNonNull(req, "req");
        if (req.expectedLeaseEpoch() <= 0L) {
            throw new IOException("HA_OP_REGION_APPLY expectedLeaseEpoch must be > 0");
        }
        if (req.statePalette().size() > MAX_STATE_PALETTE) {
            throw new IOException("statePalette exceeds cap 4096: " + req.statePalette().size());
        }
        if (req.voxelOps().size() > MAX_VOXEL_OPS) {
            throw new IOException("voxelOps exceeds cap 65536: " + req.voxelOps().size());
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(128 + req.voxelOps().size() * 6);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(req.txId().getMostSignificantBits());
            out.writeLong(req.txId().getLeastSignificantBits());
            out.writeLong(req.undoId().getMostSignificantBits());
            out.writeLong(req.undoId().getLeastSignificantBits());
            out.writeLong(req.actorUuid().getMostSignificantBits());
            out.writeLong(req.actorUuid().getLeastSignificantBits());
            out.writeUTF(req.actorName());
            out.writeByte(req.sourceKind());
            out.writeUTF(req.worldId());
            out.writeInt(req.rx());
            out.writeInt(req.rz());
            out.writeLong(req.expectedLeaseEpoch());
            out.writeShort(req.flags());
            out.writeByte(req.containerPolicy());
            out.writeByte(req.conflictPolicy());
            out.writeByte(req.layerMask());
            out.writeShort(req.batchSeq());
            out.writeShort(req.batchTotal());
            out.writeInt(req.dictEpochId());
            out.writeInt(req.dictCrc32c());
            out.writeShort(req.statePalette().size());
            for (final String spec : req.statePalette()) {
                out.writeUTF(spec);
            }
            out.writeInt(req.voxelOps().size());
            for (final PackedVoxelOp op : req.voxelOps()) {
                final long packed = op.toPacked48();
                out.writeByte((int) ((packed >>> 40) & 0xFFL));
                out.writeByte((int) ((packed >>> 32) & 0xFFL));
                out.writeByte((int) ((packed >>> 24) & 0xFFL));
                out.writeByte((int) ((packed >>> 16) & 0xFFL));
                out.writeByte((int) ((packed >>> 8) & 0xFFL));
                out.writeByte((int) (packed & 0xFFL));
            }
        }
        return buf.toByteArray();
    }

    /** Decodes {@link RegionApplyRequest} fail-closed ({@code S-004}). */
    public static RegionApplyRequest decodeRegionApplyRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final UUID undoId = new UUID(in.readLong(), in.readLong());
            final UUID actorUuid = new UUID(in.readLong(), in.readLong());
            final String actorName = in.readUTF();
            final int sourceKind = in.readUnsignedByte();
            final String worldId = in.readUTF();
            final int rx = in.readInt();
            final int rz = in.readInt();
            final long expectedLeaseEpoch = in.readLong();
            if (expectedLeaseEpoch <= 0L) {
                throw new IOException("expectedLeaseEpoch must be > 0");
            }
            final int flags = in.readUnsignedShort();
            final int containerPolicy = in.readUnsignedByte();
            final int conflictPolicy = in.readUnsignedByte();
            final int layerMask = in.readUnsignedByte();
            final int batchSeq = in.readUnsignedShort();
            final int batchTotal = in.readUnsignedShort();
            final int dictEpochId = in.readInt();
            final int dictCrc32c = in.readInt();
            final int paletteSize = in.readUnsignedShort();
            if (paletteSize > MAX_STATE_PALETTE) {
                throw new IOException("statePalette exceeds cap 4096: " + paletteSize);
            }
            final List<String> palette = new ArrayList<>(paletteSize);
            for (int i = 0; i < paletteSize; i++) {
                palette.add(in.readUTF());
            }
            final int voxelCount = in.readInt();
            if (voxelCount < 0 || voxelCount > MAX_VOXEL_OPS) {
                throw new IOException("voxelOpCount out of [0, 65536]: " + voxelCount);
            }
            final List<PackedVoxelOp> ops = new ArrayList<>(voxelCount);
            for (int i = 0; i < voxelCount; i++) {
                final long b0 = in.readUnsignedByte();
                final long b1 = in.readUnsignedByte();
                final long b2 = in.readUnsignedByte();
                final long b3 = in.readUnsignedByte();
                final long b4 = in.readUnsignedByte();
                final long b5 = in.readUnsignedByte();
                final long packed = (b0 << 40) | (b1 << 32) | (b2 << 24) | (b3 << 16) | (b4 << 8) | b5;
                final PackedVoxelOp op = PackedVoxelOp.fromPacked48(packed);
                if (op.paletteIdx() >= paletteSize) {
                    throw new IOException("VoxelOp paletteIdx out of bounds: " + op.paletteIdx() + " >= " + paletteSize);
                }
                ops.add(op);
            }
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in RegionApplyRequest: " + in.available());
            }
            return new RegionApplyRequest(
                txId, undoId, actorUuid, actorName, sourceKind, worldId, rx, rz,
                expectedLeaseEpoch, flags, containerPolicy, conflictPolicy, layerMask,
                batchSeq, batchTotal, dictEpochId, dictCrc32c, palette, ops
            );
        }
    }

    /** Encodes {@link RegionApplyResponse}. */
    public static byte[] encodeRegionApplyResponse(final RegionApplyResponse resp) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(resp.txId().getMostSignificantBits());
            out.writeLong(resp.txId().getLeastSignificantBits());
            out.writeLong(resp.undoId().getMostSignificantBits());
            out.writeLong(resp.undoId().getLeastSignificantBits());
            out.writeUTF(resp.worldId());
            out.writeInt(resp.rx());
            out.writeInt(resp.rz());
            out.writeShort(resp.batchSeq());
            out.writeLong(resp.observedLeaseEpoch());
            out.writeInt(resp.appliedBlocks());
            out.writeInt(resp.skippedClaimBlocks());
            out.writeInt(resp.skippedConflictBlocks());
            out.writeInt(resp.appliedBlockEntities());
            out.writeInt(resp.quarantinedContainers());
            out.writeInt(resp.appliedEntities());
            out.writeInt(resp.undoCheckpointEpochId());
            out.writeUTF(resp.diagnosticMessage());
        }
        return buf.toByteArray();
    }

    /** Decodes {@link RegionApplyResponse}. */
    public static RegionApplyResponse decodeRegionApplyResponse(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final UUID undoId = new UUID(in.readLong(), in.readLong());
            final String worldId = in.readUTF();
            final int rx = in.readInt();
            final int rz = in.readInt();
            final int batchSeq = in.readUnsignedShort();
            final long observedLeaseEpoch = in.readLong();
            final int appliedBlocks = in.readInt();
            final int skippedClaimBlocks = in.readInt();
            final int skippedConflictBlocks = in.readInt();
            final int appliedBlockEntities = in.readInt();
            final int quarantinedContainers = in.readInt();
            final int appliedEntities = in.readInt();
            final int undoCheckpointEpochId = in.readInt();
            final String diag = in.readUTF();
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in RegionApplyResponse: " + in.available());
            }
            return new RegionApplyResponse(
                txId, undoId, worldId, rx, rz, batchSeq, observedLeaseEpoch,
                appliedBlocks, skippedClaimBlocks, skippedConflictBlocks,
                appliedBlockEntities, quarantinedContainers, appliedEntities,
                undoCheckpointEpochId, diag
            );
        }
    }

    /** Encodes 2-phase {@link PlayerDataSyncRequest}. */
    public static byte[] encodePlayerDataSyncRequest(final PlayerDataSyncRequest req) throws IOException {
        if (req.phase() < PD_PHASE_FENCE_AND_CAPTURE_UNDO || req.phase() > PD_PHASE_RELEASE_FENCE_ABORT) {
            throw new IOException("Invalid HA_OP_PLAYERDATA_SYNC phase: " + req.phase());
        }
        final byte[] nbt = req.dictNbtBytes();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(96 + nbt.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(req.txId().getMostSignificantBits());
            out.writeLong(req.txId().getLeastSignificantBits());
            out.writeLong(req.undoId().getMostSignificantBits());
            out.writeLong(req.undoId().getLeastSignificantBits());
            out.writeLong(req.actorUuid().getMostSignificantBits());
            out.writeLong(req.actorUuid().getLeastSignificantBits());
            out.writeUTF(req.actorName());
            out.writeByte(req.phase());
            out.writeLong(req.targetPlayerUuid().getMostSignificantBits());
            out.writeLong(req.targetPlayerUuid().getLeastSignificantBits());
            out.writeInt(req.targetSnapshotEpochId());
            out.writeLong(req.targetWallTimeMs());
            out.writeInt(nbt.length);
            out.write(nbt);
        }
        return buf.toByteArray();
    }

    /** Decodes 2-phase {@link PlayerDataSyncRequest}. */
    public static PlayerDataSyncRequest decodePlayerDataSyncRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final UUID undoId = new UUID(in.readLong(), in.readLong());
            final UUID actorUuid = new UUID(in.readLong(), in.readLong());
            final String actorName = in.readUTF();
            final int phase = in.readUnsignedByte();
            if (phase < PD_PHASE_FENCE_AND_CAPTURE_UNDO || phase > PD_PHASE_RELEASE_FENCE_ABORT) {
                throw new IOException("Invalid HA_OP_PLAYERDATA_SYNC phase: " + phase);
            }
            final UUID targetPlayerUuid = new UUID(in.readLong(), in.readLong());
            final int targetEpoch = in.readInt();
            final long targetWallTimeMs = in.readLong();
            final int len = in.readInt();
            if (len < 0 || len > MAX_HISTORY_REASSEMBLED_BYTES) {
                throw new IOException("Invalid playerDataNbtLen: " + len);
            }
            final byte[] nbt = in.readNBytes(len);
            if (nbt.length != len || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in PlayerDataSyncRequest");
            }
            return new PlayerDataSyncRequest(
                txId, undoId, actorUuid, actorName, phase, targetPlayerUuid, targetEpoch, targetWallTimeMs, nbt
            );
        }
    }

    /** Encodes {@link PlayerDataSyncResponse}. */
    public static byte[] encodePlayerDataSyncResponse(final PlayerDataSyncResponse resp) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(resp.txId().getMostSignificantBits());
            out.writeLong(resp.txId().getLeastSignificantBits());
            out.writeLong(resp.undoId().getMostSignificantBits());
            out.writeLong(resp.undoId().getLeastSignificantBits());
            out.writeLong(resp.targetPlayerUuid().getMostSignificantBits());
            out.writeLong(resp.targetPlayerUuid().getLeastSignificantBits());
            out.writeByte(resp.phase());
            out.writeByte(resp.playerState());
            out.writeInt(resp.undoPlayerDataEpochId());
            out.writeUTF(resp.diagnosticMessage());
        }
        return buf.toByteArray();
    }

    /** Decodes {@link PlayerDataSyncResponse}. */
    public static PlayerDataSyncResponse decodePlayerDataSyncResponse(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final UUID undoId = new UUID(in.readLong(), in.readLong());
            final UUID targetPlayerUuid = new UUID(in.readLong(), in.readLong());
            final int phase = in.readUnsignedByte();
            final int playerState = in.readUnsignedByte();
            final int undoEpoch = in.readInt();
            final String diag = in.readUTF();
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in PlayerDataSyncResponse");
            }
            return new PlayerDataSyncResponse(txId, undoId, targetPlayerUuid, phase, playerState, undoEpoch, diag);
        }
    }

    /** Encodes {@link ConflictCheckRequest} ({@code HQ_OP_CONFLICT_CHECK}). */
    public static byte[] encodeConflictCheckRequest(final ConflictCheckRequest req) throws IOException {
        if (req.coords().size() > MAX_VOXEL_OPS) {
            throw new IOException("ConflictCheckRequest exceeds 65536 coords");
        }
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

    /** Decodes {@link ConflictCheckRequest}. */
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

    /** Encodes {@link ConflictCheckResponse}. */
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

    /** Decodes {@link ConflictCheckResponse}. */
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
                    in.readInt(),
                    in.readInt(),
                    in.readInt(),
                    new UUID(in.readLong(), in.readLong()),
                    in.readUTF(),
                    in.readLong(),
                    in.readUnsignedByte()
                ));
            }
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in ConflictCheckResponse");
            }
            return new ConflictCheckResponse(flags, minEp, maxEp, maxMs, entries);
        }
    }

    /** Summary item returned by {@link #HQ_OP_CLIP_LIST_RESP} ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public record ClipListEntry(
        UUID clipId,
        boolean pinned,
        long sizeBytes,
        long startWallMs,
        long endWallMs,
        int fidelityCode,
        int worldModeCode,
        int gopCount,
        int actorCount
    ) {
    }

    /** Multi-shard {@link #HA_OP_CLIP_FRAGMENT_SHIP} payload ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public record ClipFragmentShipRequest(
        UUID txId,
        UUID clipId,
        int gopIndex,
        long leaseEpoch,
        long startTick,
        long endTick,
        byte[] gopPayload
    ) {
        public ClipFragmentShipRequest {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(clipId, "clipId");
            Objects.requireNonNull(gopPayload, "gopPayload");
            gopPayload = gopPayload.clone();
        }

        @Override
        public byte[] gopPayload() {
            return this.gopPayload.clone();
        }

        @Override
        public boolean equals(final @Nullable Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ClipFragmentShipRequest other)) {
                return false;
            }
            return this.gopIndex == other.gopIndex
                && this.leaseEpoch == other.leaseEpoch
                && this.startTick == other.startTick
                && this.endTick == other.endTick
                && Objects.equals(this.txId, other.txId)
                && Objects.equals(this.clipId, other.clipId)
                && Arrays.equals(this.gopPayload, other.gopPayload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.txId, this.clipId, this.gopIndex, this.leaseEpoch, this.startTick, this.endTick);
            result = 31 * result + Arrays.hashCode(this.gopPayload);
            return result;
        }

        @Override
        public String toString() {
            return "ClipFragmentShipRequest[txId=" + this.txId
                + ", clipId=" + this.clipId
                + ", gopIndex=" + this.gopIndex
                + ", leaseEpoch=" + this.leaseEpoch
                + ", startTick=" + this.startTick
                + ", endTick=" + this.endTick
                + ", gopPayloadBytes=" + this.gopPayload.length + "]";
        }
    }

    /** Encodes a {@link ClipFragmentShipRequest} payload for {@link #HA_OP_CLIP_FRAGMENT_SHIP}. */
    public static byte[] encodeClipFragmentShipRequest(final ClipFragmentShipRequest req) throws IOException {
        Objects.requireNonNull(req, "req");
        final byte[] payload = req.gopPayload();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + payload.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(req.txId().getMostSignificantBits());
            out.writeLong(req.txId().getLeastSignificantBits());
            out.writeLong(req.clipId().getMostSignificantBits());
            out.writeLong(req.clipId().getLeastSignificantBits());
            out.writeInt(req.gopIndex());
            out.writeLong(req.leaseEpoch());
            out.writeLong(req.startTick());
            out.writeLong(req.endTick());
            out.writeInt(payload.length);
            out.write(payload);
        }
        return buf.toByteArray();
    }

    /** Decodes a {@link ClipFragmentShipRequest} payload. */
    public static ClipFragmentShipRequest decodeClipFragmentShipRequest(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final UUID txId = new UUID(in.readLong(), in.readLong());
            final UUID clipId = new UUID(in.readLong(), in.readLong());
            final int gopIndex = in.readInt();
            final long leaseEpoch = in.readLong();
            final long startTick = in.readLong();
            final long endTick = in.readLong();
            final int len = in.readInt();
            if (len <= 0 || len > MAX_HISTORY_REASSEMBLED_BYTES) {
                throw new IOException("ClipFragmentShipRequest payload length out of bounds: " + len);
            }
            final byte[] payload = in.readNBytes(len);
            if (payload.length != len || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in ClipFragmentShipRequest");
            }
            return new ClipFragmentShipRequest(txId, clipId, gopIndex, leaseEpoch, startTick, endTick, payload);
        }
    }

    /** Decodes {@link #HQ_OP_CLIP_LIST_RESP} entries. */
    public static List<ClipListEntry> decodeClipListResponse(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            in.readUnsignedByte(); // coverage flags
            final int count = in.readInt();
            if (count < 0 || count > 16_384) {
                throw new IOException("ClipListResponse count out of bounds: " + count);
            }
            final List<ClipListEntry> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                out.add(new ClipListEntry(
                    new UUID(in.readLong(), in.readLong()),
                    in.readBoolean(),
                    in.readLong(),
                    in.readLong(),
                    in.readLong(),
                    in.readUnsignedByte(),
                    in.readUnsignedByte(),
                    in.readInt(),
                    in.readInt()
                ));
            }
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in ClipListResponse");
            }
            return out;
        }
    }

    /**
     * Bounded fragment reassembler enforcing {@link #MAX_INFLIGHT_STREAMS},
     * {@link #MAX_INFLIGHT_REASSEMBLY_BYTES}, {@link #REASSEMBLY_TTL_MS}, and full
     * {@code reassembledCrc32c} verification ({@code goldleaf-ADR-054} §5.4.6, {@code S-002},
     * {@code S-004}).
     */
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
                        fragment.frameType(),
                        fragment.op(),
                        fragment.requestId(),
                        fragment.originNodeId(),
                        fragment.targetNodeId(),
                        fragment.frameSeq(),
                        fragment.timestampMillis(),
                        fragment.status(),
                        payload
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
                    state.frameType,
                    state.op,
                    state.requestId,
                    state.originNodeId,
                    state.targetNodeId,
                    state.firstFrameSeq,
                    state.timestampMillis,
                    state.status,
                    full
                )
            );
        }

        public synchronized int activeStreams() {
            return this.streams.size();
        }

        public synchronized long inflightBytes() {
            return this.inflightBytes;
        }

        public synchronized void clear() {
            this.streams.clear();
            this.inflightBytes = 0L;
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

    /**
     * Per-{@code (originNodeId, frameType)} monotonic {@code frameSeq} anti-replay and clock-skew
     * fence ({@code goldleaf-ADR-054} §5.4.2, {@code STATUS_REPLAY_OR_SKEW}, {@code S-004}).
     */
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

    /**
     * Bounded FIFO idempotency cache ({@code 4,096} entries, {@code 300 s} TTL) for {@code 0x28}
     * mutating transactions so UDP retries return {@link #STATUS_DUPLICATE_TX_ALREADY_APPLIED}
     * without re-applying world edits ({@code goldleaf-ADR-054} §5.4.6).
     */
    public static final class IdempotencyCache<T> {

        private record Entry<T>(T response, long recordedAtMs) {
        }

        private final LinkedHashMap<UUID, Entry<T>> entries = new LinkedHashMap<>();

        public synchronized @Nullable T lookup(final UUID txId, final long nowMs) {
            evictExpiredLocked(nowMs);
            final Entry<T> entry = this.entries.get(txId);
            return entry != null ? entry.response() : null;
        }

        public synchronized void record(final UUID txId, final T response, final long nowMs) {
            evictExpiredLocked(nowMs);
            while (this.entries.size() >= IDEMPOTENCY_MAX_ENTRIES) {
                final Iterator<UUID> it = this.entries.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
            this.entries.put(txId, new Entry<>(response, nowMs));
        }

        public synchronized int size() {
            return this.entries.size();
        }

        private void evictExpiredLocked(final long nowMs) {
            final Iterator<Map.Entry<UUID, Entry<T>>> it = this.entries.entrySet().iterator();
            while (it.hasNext()) {
                if (nowMs - it.next().getValue().recordedAtMs() > IDEMPOTENCY_TTL_MS) {
                    it.remove();
                }
            }
        }
    }

    private static void validateFrameType(final byte frameType) throws IOException {
        if (frameType != GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC
            && frameType != GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC) {
            throw new IOException("Expected 0x27 or 0x28 History RPC frameType, got 0x"
                + Integer.toHexString(frameType & 0xFF));
        }
    }

    private static void validateNodeId(final String field, final String value) throws IOException {
        if (value == null || value.isBlank() || value.length() > MAX_NODE_ID_CHARS) {
            throw new IOException(field + " must be non-blank and <= 64 chars");
        }
    }
}
