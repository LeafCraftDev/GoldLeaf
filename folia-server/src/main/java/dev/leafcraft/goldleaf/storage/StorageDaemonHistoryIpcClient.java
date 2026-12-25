package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.audit.GoldLeafAuditRollbackCoordinator;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Off-tick loopback {@link UnixDomainSocketAddress} ({@code .goldleaf-storage.sock}) IPC client
 * connecting {@code :GoldLeaf:folia-server} to the local {@code :GoldLeaf:storage-daemon} using
 * identical {@code LSHD} v1 {@code A.1.1} ({@code 0x27}/{@code 0x28}) wire framing
 * ({@code goldleaf-ADR-043} §4.1, {@code goldleaf-ADR-054} §5.4.1, {@code goldleaf-ADR-055} §4.3,
 * {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Implements {@link GoldLeafAuditRollbackCoordinator.RemoteConflictCheckVerifier} directly so
 * selective rollbacks can verify post-target conflicts against the always-on local/peer storage
 * daemon with zero compute wakes.</p>
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004, S-005
 */
public final class StorageDaemonHistoryIpcClient
    implements GoldLeafAuditRollbackCoordinator.RemoteConflictCheckVerifier {

    public static final int HQ_OP_HEALTH = 0x07;
    public static final int HA_OP_WAL_APPEND = 0x06;
    public static final int HA_OP_PROMOTE_REGION = 0x07;
    public static final int HA_OP_DEMOTE_REGION = 0x08;
    public static final int MAX_IPC_FRAME_BYTES = 65_507;

    /** Decoded {@code HQ_OP_HEALTH} ({@code 0x87}) response for {@code ADR-043} loopback probes. */
    public record DaemonHealthResponse(
        String storageNodeId,
        int storageState,
        long walBacklogBytes,
        int warmRegionCount,
        int ecFragmentCount,
        int storagePort
    ) {
    }

    /** Decoded {@code HA_OP_PROMOTE_REGION}/{@code HA_OP_DEMOTE_REGION} handoff outcome ({@code STORAGE-03}). */
    public record RegionHandoffResult(
        boolean success,
        int chunksProcessed,
        long bytesCopied,
        String diagnosticMessage
    ) {
    }

    /** Decoded {@code HQ_OP_STATUS} ({@code 0x81}) response from {@code :GoldLeaf:storage-daemon}. */
    public record DaemonStatusResponse(
        String storageNodeId,
        int storageState,
        boolean snapshotsEnabled,
        boolean actionsEnabled,
        boolean linkSnapshots,
        int sidecarModeOrdinal,
        long snapshotBytesUsed,
        long snapshotCapBytes,
        long actionBytesUsed,
        long actionCapBytes,
        long oldestSnapshotMs,
        long newestSnapshotMs,
        long oldestActionTick,
        long newestActionTick,
        int snapshotEpochCount,
        int actionSegmentCount,
        long secDedRepairsTotal,
        long sidecarFallbacksTotal
    ) {
    }

    /** Decoded {@code HQ_OP_SNAPSHOT_DIFF} ({@code 0x83}) voxel change entry. */
    public record RemoteVoxelDiff(int x, int y, int z, int oldState, int newState) {
    }

    /** Decoded {@code HQ_OP_SNAPSHOT_DIFF} ({@code 0x83}) response. */
    public record SnapshotDiffResponse(int coverageFlags, int octantsSkipped, List<RemoteVoxelDiff> diffs) {
    }

    /** Decoded {@code HA_OP_STORAGE_MAINT} ({@code 0x85}) response. */
    public record StorageMaintOutcome(
        int statusCode,
        UUID txId,
        int maintOp,
        int purgedSegments,
        int rebuiltSidecars,
        int activeSidecarModeOrdinal,
        long durationMs,
        String diagnosticMessage
    ) {
    }

    private final Path socketPath;
    private final String localNodeId;
    private final String daemonNodeId;
    private final String clusterSecret;
    private final AtomicLong frameSeq = new AtomicLong(1L);

    public StorageDaemonHistoryIpcClient(
        final Path socketPath,
        final String localNodeId,
        final String daemonNodeId,
        final String clusterSecret
    ) {
        this.socketPath = Objects.requireNonNull(socketPath, "socketPath").toAbsolutePath().normalize();
        if (localNodeId == null || localNodeId.isBlank()) {
            throw new IllegalArgumentException("localNodeId must be non-blank");
        }
        if (daemonNodeId == null || daemonNodeId.isBlank()) {
            throw new IllegalArgumentException("daemonNodeId must be non-blank");
        }
        if (clusterSecret == null || clusterSecret.isBlank()) {
            throw new IllegalArgumentException("clusterSecret must be non-blank (S-004)");
        }
        this.localNodeId = localNodeId;
        this.daemonNodeId = daemonNodeId;
        this.clusterSecret = clusterSecret;
    }

    public Path socketPath() {
        return this.socketPath;
    }

    /** Queries {@code HQ_OP_STATUS} ({@code 0x27} op {@code 0x01}) over {@code .goldleaf-storage.sock}. */
    public DaemonStatusResponse queryStatus() throws IOException {
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
            LshdHistoryRpcCodec.HQ_OP_STATUS,
            new byte[0]
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK) {
            throw new IOException("storage-daemon HQ_OP_STATUS failed with status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            final String nodeId = in.readUTF();
            final int state = in.readUnsignedByte();
            final int flags = in.readUnsignedByte();
            final int scMode = in.readUnsignedByte();
            final long snapUsed = in.readLong();
            final long snapCap = in.readLong();
            final long actUsed = in.readLong();
            final long actCap = in.readLong();
            final long oldSnap = in.readLong();
            final long newSnap = in.readLong();
            final long oldAct = in.readLong();
            final long newAct = in.readLong();
            final int snapCount = in.readInt();
            final int actCount = in.readInt();
            in.readLong(); // auditRingDropsTotal
            final long secDed = in.readLong();
            final long fallbacks = in.readLong();
            in.readUnsignedShort(); // offlineReplicaCount
            return new DaemonStatusResponse(
                nodeId,
                state,
                (flags & 1) != 0,
                (flags & 2) != 0,
                (flags & 4) != 0,
                scMode,
                snapUsed,
                snapCap,
                actUsed,
                actCap,
                oldSnap,
                newSnap,
                oldAct,
                newAct,
                snapCount,
                actCount,
                secDed,
                fallbacks
            );
        }
    }

    /** Queries {@code HQ_OP_SNAPSHOT_DIFF} ({@code 0x27} op {@code 0x03}) with zero compute wakes. */
    public SnapshotDiffResponse querySnapshotDiff(
        final String worldId,
        final long epochA,
        final long epochB,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ
    ) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeUTF(worldId);
            out.writeLong(epochA);
            out.writeLong(epochB);
            out.writeInt(minX);
            out.writeInt(minY);
            out.writeInt(minZ);
            out.writeInt(maxX);
            out.writeInt(maxY);
            out.writeInt(maxZ);
        }
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
            LshdHistoryRpcCodec.HQ_OP_SNAPSHOT_DIFF,
            buf.toByteArray()
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK) {
            throw new IOException("HQ_OP_SNAPSHOT_DIFF failed with status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            final int covFlags = in.readUnsignedByte();
            final int count = in.readInt();
            final int skipped = in.readInt();
            final List<RemoteVoxelDiff> diffs = new ArrayList<>(Math.max(0, count));
            for (int i = 0; i < count; i++) {
                diffs.add(new RemoteVoxelDiff(in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt()));
            }
            return new SnapshotDiffResponse(covFlags, skipped, diffs);
        }
    }

    /** Executes {@code HQ_OP_CONFLICT_CHECK} ({@code 0x27} op {@code 0x05}) against local {@code storage-daemon}. */
    @Override
    public LshdHistoryRpcCodec.ConflictCheckResponse checkPostTargetConflicts(
        final LshdHistoryRpcCodec.ConflictCheckRequest request
    ) {
        try {
            final byte[] encoded = LshdHistoryRpcCodec.encodeConflictCheckRequest(request);
            final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
                GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
                LshdHistoryRpcCodec.HQ_OP_CONFLICT_CHECK,
                encoded
            );
            if (resp.status() != LshdHistoryRpcCodec.STATUS_OK) {
                return new LshdHistoryRpcCodec.ConflictCheckResponse(
                    LshdHistoryRpcCodec.COVERAGE_PARTIAL_DEGRADED, 0, 0, 0L, List.of()
                );
            }
            return LshdHistoryRpcCodec.decodeConflictCheckResponse(resp.payload());
        } catch (final IOException ex) {
            // Fail closed on preserve-newer: incomplete coverage triggers STATUS_CONFLICT_UNVERIFIED (S-004).
            return new LshdHistoryRpcCodec.ConflictCheckResponse(
                LshdHistoryRpcCodec.COVERAGE_PARTIAL_DEGRADED, 0, 0, 0L, List.of()
            );
        }
    }

    /** Appends a chunk, playerdata, or action-batch frame into the local daemon's {@code GWAL}. */
    public long appendWalRecord(
        final UUID txId,
        final String worldId,
        final String storageCategory,
        final int rx,
        final int rz,
        final int chunkIndex,
        final long contentHash64,
        final byte[] payload
    ) throws IOException {
        return appendWalRecordInternal(txId, null, worldId, storageCategory, rx, rz, chunkIndex, contentHash64, payload);
    }

    /**
     * Appends an explicitly typed {@code SUB-05} {@code GWAL} record ({@code 0x01 LCA_DELTA},
     * {@code 0x02 LCP_EPOCH}, {@code 0x03 LCAU_BATCH}, {@code 0x04 LCTK_GOP}) into the local
     * storage daemon over {@code HA_OP_WAL_APPEND}.
     */
    public long appendTypedWalRecord(
        final UUID txId,
        final byte recordKind,
        final String worldId,
        final String storageCategory,
        final int rx,
        final int rz,
        final int chunkIndex,
        final long contentHash64,
        final byte[] payload
    ) throws IOException {
        if (!io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
            throw new IllegalArgumentException(
                "Invalid GWAL recordKind (expected 0x01..0x04): 0x" + Integer.toHexString(recordKind & 0xFF)
            );
        }
        return appendWalRecordInternal(
            txId, recordKind, worldId, storageCategory, rx, rz, chunkIndex, contentHash64, payload
        );
    }

    private long appendWalRecordInternal(
        final UUID txId,
        final @Nullable Byte explicitRecordKind,
        final String worldId,
        final String storageCategory,
        final int rx,
        final int rz,
        final int chunkIndex,
        final long contentHash64,
        final byte[] payload
    ) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(65 + payload.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(txId.getMostSignificantBits());
            out.writeLong(txId.getLeastSignificantBits());
            out.writeUTF(worldId);
            out.writeUTF(storageCategory);
            out.writeInt(rx);
            out.writeInt(rz);
            out.writeShort(chunkIndex);
            out.writeLong(contentHash64);
            out.writeInt(payload.length);
            out.write(payload);
            if (explicitRecordKind != null) {
                out.writeByte(explicitRecordKind);
            }
        }
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            HA_OP_WAL_APPEND,
            buf.toByteArray()
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK
            && resp.status() != LshdHistoryRpcCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED) {
            throw new IOException("HA_OP_WAL_APPEND failed with status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            return in.readLong();
        }
    }

    /** Sends {@code HA_OP_STORAGE_MAINT} ({@code 0x28} op {@code 0x05}) for purge or sidecar rebuild. */
    public StorageMaintOutcome executeStorageMaint(
        final UUID txId,
        final UUID actorUuid,
        final String actorName,
        final int maintOp,
        final int subsystemMask,
        final long cutoffTimeMs,
        final int sidecarModeOrdinal,
        final long confirmTokenHash64
    ) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(txId.getMostSignificantBits());
            out.writeLong(txId.getLeastSignificantBits());
            out.writeLong(actorUuid.getMostSignificantBits());
            out.writeLong(actorUuid.getLeastSignificantBits());
            out.writeUTF(actorName);
            out.writeByte(maintOp);
            out.writeByte(subsystemMask);
            out.writeLong(cutoffTimeMs);
            out.writeByte(sidecarModeOrdinal);
            out.writeLong(confirmTokenHash64);
        }
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            LshdHistoryRpcCodec.HA_OP_STORAGE_MAINT,
            buf.toByteArray()
        );
        if (resp.payload().length == 0) {
            return new StorageMaintOutcome(resp.status(), txId, maintOp, 0, 0, 0, 0L, "status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            final UUID rTx = new UUID(in.readLong(), in.readLong());
            final int rOp = in.readUnsignedByte();
            final int purged = in.readInt();
            in.readLong(); // reclaimedBytes
            final int rebuilt = in.readInt();
            final int activeSc = in.readUnsignedByte();
            final long dur = in.readLong();
            final String diag = in.readUTF();
            return new StorageMaintOutcome(resp.status(), rTx, rOp, purged, rebuilt, activeSc, dur, diag);
        }
    }

    /** Probes local storage-daemon health over {@code .goldleaf-storage.sock} ({@code ADR-043} §4.2). */
    public DaemonHealthResponse queryHealth() throws IOException {
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
            HQ_OP_HEALTH,
            new byte[0]
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK) {
            throw new IOException("HQ_OP_HEALTH failed with status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            return new DaemonHealthResponse(
                in.readUTF(),
                in.readUnsignedByte(),
                in.readLong(),
                in.readInt(),
                in.readInt(),
                in.readInt()
            );
        }
    }

    /**
     * Requests lock-fenced {@code PROMOTE_REGION} handoff ({@code STORAGE-03}, {@code STORAGE-05})
     * from the local storage daemon into {@code activeTargetPath}.
     */
    public RegionHandoffResult promoteRegion(
        final UUID txId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path activeTargetPath
    ) throws IOException {
        return exchangeRegionHandoff(
            HA_OP_PROMOTE_REGION, txId, worldId, storageCategory, regionX, regionZ, activeTargetPath
        );
    }

    /**
     * Requests lock-fenced {@code DEMOTE_REGION} handoff ({@code STORAGE-03}) transferring a
     * quiescent {@code .lca} region file back to the local storage daemon on quiesce/hibernate.
     */
    public RegionHandoffResult demoteRegion(
        final UUID txId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path quiescentSourcePath
    ) throws IOException {
        return exchangeRegionHandoff(
            HA_OP_DEMOTE_REGION, txId, worldId, storageCategory, regionX, regionZ, quiescentSourcePath
        );
    }

    private RegionHandoffResult exchangeRegionHandoff(
        final int op,
        final UUID txId,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localRegionPath
    ) throws IOException {
        Objects.requireNonNull(txId, "txId");
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(storageCategory, "storageCategory");
        Objects.requireNonNull(localRegionPath, "localRegionPath");
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(txId.getMostSignificantBits());
            out.writeLong(txId.getLeastSignificantBits());
            out.writeUTF(worldId);
            out.writeUTF(storageCategory);
            out.writeInt(regionX);
            out.writeInt(regionZ);
            out.writeUTF(localRegionPath.toAbsolutePath().normalize().toString());
        }
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            op,
            buf.toByteArray()
        );
        if (resp.payload().length == 0) {
            return new RegionHandoffResult(false, 0, 0L, "status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            return new RegionHandoffResult(in.readBoolean(), in.readInt(), in.readLong(), in.readUTF());
        }
    }

    private LshdHistoryRpcCodec.ReassembledRpc exchangeSingle(
        final byte frameType,
        final int op,
        final byte[] payload
    ) throws IOException {
        final UUID requestId = UUID.randomUUID();
        final long nowMs = System.currentTimeMillis();
        final List<byte[]> reqFrames = LshdHistoryRpcCodec.encodeFragmented(
            frameType,
            op,
            requestId,
            this.localNodeId,
            this.daemonNodeId,
            this.frameSeq.getAndAdd(Math.max(1L, (payload.length + 47_999L) / 48_000L)),
            nowMs,
            LshdHistoryRpcCodec.STATUS_OK,
            payload,
            LshdHistoryRpcCodec.LAN_MAX_CHUNK_PAYLOAD_BYTES,
            this.clusterSecret
        );

        try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            ch.connect(UnixDomainSocketAddress.of(this.socketPath));
            for (final byte[] frame : reqFrames) {
                writeLengthPrefixed(ch, frame);
            }
            final LshdHistoryRpcCodec.FragmentReassembler reassembler = new LshdHistoryRpcCodec.FragmentReassembler();
            while (true) {
                final byte[] respFrame = readLengthPrefixed(ch);
                final LshdHistoryRpcCodec.RpcFragment frag = LshdHistoryRpcCodec.decodeFragment(
                    respFrame,
                    frameType,
                    this.localNodeId,
                    this.clusterSecret
                );
                if (!requestId.equals(frag.requestId())) {
                    throw new IOException("Mismatched requestId on IPC response (S-004)");
                }
                final LshdHistoryRpcCodec.FragmentReassembler.OfferOutcome out =
                    reassembler.offer(frag, System.currentTimeMillis());
                if (out.statusCode() != LshdHistoryRpcCodec.STATUS_OK) {
                    throw new IOException("Corrupt IPC response fragment status=0x" + Integer.toHexString(out.statusCode()));
                }
                if (out.completed() != null) {
                    return out.completed();
                }
            }
        }
    }

    /** Decoded {@code HA_OP_CLIP_MAINT} ({@code 0x8A}) response ({@code goldleaf-ADR-057} {@code LCTK-05}). */
    public record ClipMaintOutcome(int statusCode, int maintOp, int affectedCount, String detail) {
    }

    /** Lists archived {@code .lctk} clips on {@code :GoldLeaf:storage-daemon} with zero compute wakes ({@code LCTK-05}). */
    public List<LshdHistoryRpcCodec.ClipListEntry> listClips() throws IOException {
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
            LshdHistoryRpcCodec.HQ_OP_CLIP_LIST,
            new byte[0]
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK) {
            throw new IOException("Storage daemon HQ_OP_CLIP_LIST failed: status=0x" + Integer.toHexString(resp.status()));
        }
        return LshdHistoryRpcCodec.decodeClipListResponse(resp.payload());
    }

    /** Fetches raw verified {@code .lctk} clip bytes for {@code clipId} via {@code HQ_OP_CLIP_FETCH} ({@code LCTK-05}). */
    public byte @Nullable [] fetchClipBytes(final UUID clipId) throws IOException {
        Objects.requireNonNull(clipId, "clipId");
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(16);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(clipId.getMostSignificantBits());
            out.writeLong(clipId.getLeastSignificantBits());
        }
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_QUERY_RPC,
            LshdHistoryRpcCodec.HQ_OP_CLIP_FETCH,
            buf.toByteArray()
        );
        if (resp.status() == LshdHistoryRpcCodec.STATUS_NOT_FOUND) {
            return null;
        }
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK) {
            throw new IOException("Storage daemon HQ_OP_CLIP_FETCH failed: status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            in.readLong();
            in.readLong();
            final int len = in.readInt();
            if (len < 0 || len > LshdHistoryRpcCodec.MAX_HISTORY_REASSEMBLED_BYTES) {
                throw new IOException("Invalid fetched clip length: " + len);
            }
            final byte[] raw = in.readNBytes(len);
            if (raw.length != len) {
                throw new IOException("Truncated clip payload in HQ_OP_CLIP_FETCH response");
            }
            return raw;
        }
    }

    /** Ships a sealed {@code "LCGP"} GOP fragment into {@code S_storage} {@code GWAL} {@code 0x04} ({@code LCTK-05}). */
    public long shipClipFragment(
        final UUID txId,
        final UUID clipId,
        final int gopIndex,
        final long leaseEpoch,
        final long startTick,
        final long endTick,
        final byte[] gopPayload
    ) throws IOException {
        final byte[] payload = LshdHistoryRpcCodec.encodeClipFragmentShipRequest(
            new LshdHistoryRpcCodec.ClipFragmentShipRequest(
                txId, clipId, gopIndex, leaseEpoch, startTick, endTick, gopPayload
            )
        );
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            LshdHistoryRpcCodec.HA_OP_CLIP_FRAGMENT_SHIP,
            payload
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK
            && resp.status() != LshdHistoryRpcCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED) {
            throw new IOException("Storage daemon HA_OP_CLIP_FRAGMENT_SHIP failed: status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            in.readLong();
            in.readLong();
            in.readInt();
            return in.readLong();
        }
    }

    /** Executes clip pin/unpin/purge/sweep maintenance via {@code HA_OP_CLIP_MAINT} ({@code LCTK-05}). */
    public ClipMaintOutcome executeClipMaint(
        final UUID txId,
        final int maintOp,
        final UUID clipId
    ) throws IOException {
        Objects.requireNonNull(txId, "txId");
        Objects.requireNonNull(clipId, "clipId");
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(33);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(txId.getMostSignificantBits());
            out.writeLong(txId.getLeastSignificantBits());
            out.writeByte(maintOp);
            out.writeLong(clipId.getMostSignificantBits());
            out.writeLong(clipId.getLeastSignificantBits());
        }
        final LshdHistoryRpcCodec.ReassembledRpc resp = exchangeSingle(
            GoldLeafShardPeerTransport.FRAME_HISTORY_APPLY_RPC,
            LshdHistoryRpcCodec.HA_OP_CLIP_MAINT,
            buf.toByteArray()
        );
        if (resp.status() != LshdHistoryRpcCodec.STATUS_OK
            && resp.status() != LshdHistoryRpcCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED) {
            return new ClipMaintOutcome(resp.status(), maintOp, 0, "status=0x" + Integer.toHexString(resp.status()));
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(resp.payload()))) {
            final int op = in.readUnsignedByte();
            final int affected = in.readInt();
            final String detail = in.readUTF();
            return new ClipMaintOutcome(resp.status(), op, affected, detail);
        }
    }

    private static void writeLengthPrefixed(final SocketChannel ch, final byte[] frame) throws IOException {
        if (frame.length <= 0 || frame.length > MAX_IPC_FRAME_BYTES) {
            throw new IOException("IPC frame out of bounds: " + frame.length);
        }
        final ByteBuffer buf = ByteBuffer.allocate(4 + frame.length);
        buf.putInt(frame.length);
        buf.put(frame);
        buf.flip();
        while (buf.hasRemaining()) {
            if (ch.write(buf) < 0) {
                throw new EOFException("IPC socket closed on write");
            }
        }
    }

    private static byte[] readLengthPrefixed(final SocketChannel ch) throws IOException {
        final ByteBuffer lenBuf = ByteBuffer.allocate(4);
        while (lenBuf.hasRemaining()) {
            if (ch.read(lenBuf) < 0) {
                throw new EOFException("IPC socket closed reading length prefix");
            }
        }
        lenBuf.flip();
        final int len = lenBuf.getInt();
        if (len <= 0 || len > MAX_IPC_FRAME_BYTES) {
            throw new IOException("Invalid IPC response frame length: " + len + " (S-004)");
        }
        final byte[] data = new byte[len];
        final ByteBuffer body = ByteBuffer.wrap(data);
        while (body.hasRemaining()) {
            if (ch.read(body) < 0) {
                throw new EOFException("IPC socket closed reading payload");
            }
        }
        return data;
    }
}
