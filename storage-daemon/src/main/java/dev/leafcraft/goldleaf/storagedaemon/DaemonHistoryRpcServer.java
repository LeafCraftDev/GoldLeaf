package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.audit.LcauArchiveEngine;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkArchiveEngine;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.github.dailystruggle.anvil.pitr.LcpMerkleDiffEngine.BoxDiffResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authenticated loopback Unix-domain-socket ({@code .goldleaf-storage.sock}) and {@code LSHD} v1
 * ({@code 0x27}/{@code 0x28}) RPC server for {@link DaemonPitrArchiver} and
 * {@link DaemonAuditArchiver} ({@code goldleaf-ADR-043} §4.1, {@code goldleaf-ADR-054} §5.4,
 * {@code goldleaf-ADR-055} §4.3, {@code S-002}, {@code S-004}).
 *
 * <p>Serves zero-wake read-only {@code 0x27} queries ({@code HQ_OP_STATUS},
 * {@code HQ_OP_SNAPSHOT_LIST}, {@code HQ_OP_SNAPSHOT_DIFF}, {@code HQ_OP_ACTION_QUERY},
 * {@code HQ_OP_CONFLICT_CHECK}, {@code HQ_OP_PURGE_PREVIEW}) and lease/idempotency-fenced
 * {@code 0x28} operations ({@code HA_OP_STORAGE_MAINT}, {@code HA_OP_WAL_APPEND}) using identical
 * {@code A.1.1} authenticated framing on both local IPC and LAN paths.</p>
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004
 */
public final class DaemonHistoryRpcServer implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(DaemonHistoryRpcServer.class);

    private final StorageDaemonConfig config;
    private final SingleSegmentChunkWal wal;
    private final @Nullable DaemonPitrArchiver pitrArchiver;
    private final @Nullable DaemonAuditArchiver auditArchiver;
    private final @Nullable RegionWalCompactor compactor;
    private final @Nullable LanStorageReplicationService lanReplication;
    private final @Nullable DaemonClipArchiver clipArchiver;

    private final DaemonHistoryWireCodec.FragmentReassembler reassembler =
        new DaemonHistoryWireCodec.FragmentReassembler();
    private final DaemonHistoryWireCodec.ReplayAndClockGuard replayGuard;
    private final DaemonHistoryWireCodec.IdempotencyCache idempotencyCache =
        new DaemonHistoryWireCodec.IdempotencyCache();
    private final AtomicLong responseSeq = new AtomicLong(1L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private @Nullable Path socketPath;
    private @Nullable ServerSocketChannel serverChannel;
    private @Nullable Thread acceptThread;
    private @Nullable ExecutorService clientExecutor;

    public DaemonHistoryRpcServer(
        final StorageDaemonConfig config,
        final SingleSegmentChunkWal wal,
        final @Nullable DaemonPitrArchiver pitrArchiver,
        final @Nullable DaemonAuditArchiver auditArchiver
    ) {
        this(config, wal, pitrArchiver, auditArchiver, null, null);
    }

    public DaemonHistoryRpcServer(
        final StorageDaemonConfig config,
        final SingleSegmentChunkWal wal,
        final @Nullable DaemonPitrArchiver pitrArchiver,
        final @Nullable DaemonAuditArchiver auditArchiver,
        final @Nullable RegionWalCompactor compactor,
        final @Nullable LanStorageReplicationService lanReplication
    ) {
        this(config, wal, pitrArchiver, auditArchiver, compactor, lanReplication, null);
    }

    public DaemonHistoryRpcServer(
        final StorageDaemonConfig config,
        final SingleSegmentChunkWal wal,
        final @Nullable DaemonPitrArchiver pitrArchiver,
        final @Nullable DaemonAuditArchiver auditArchiver,
        final @Nullable RegionWalCompactor compactor,
        final @Nullable LanStorageReplicationService lanReplication,
        final @Nullable DaemonClipArchiver clipArchiver
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.wal = Objects.requireNonNull(wal, "wal");
        this.pitrArchiver = pitrArchiver;
        this.auditArchiver = auditArchiver;
        this.compactor = compactor;
        this.lanReplication = lanReplication;
        this.clipArchiver = clipArchiver;
        this.replayGuard = new DaemonHistoryWireCodec.ReplayAndClockGuard(config.daemon().clockSkewMaxMs());
    }

    /** Binds and starts the loopback {@link UnixDomainSocketAddress} IPC server. */
    public synchronized void startUnixSocketServer(final Path ipcSocketPath) throws IOException {
        Objects.requireNonNull(ipcSocketPath, "ipcSocketPath");
        if (this.serverChannel != null) {
            throw new IllegalStateException("DaemonHistoryRpcServer already started");
        }
        final Path normalized = ipcSocketPath.toAbsolutePath().normalize();
        if (normalized.getParent() != null) {
            Files.createDirectories(normalized.getParent());
        }
        Files.deleteIfExists(normalized);

        final ServerSocketChannel ssc = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            ssc.bind(UnixDomainSocketAddress.of(normalized));
        } catch (final IOException ex) {
            try {
                ssc.close();
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
        this.socketPath = normalized;
        this.serverChannel = ssc;
        this.clientExecutor = Executors.newVirtualThreadPerTaskExecutor();
        final Thread acceptor = new Thread(this::acceptLoop, "GoldLeaf-StorageDaemon-IPC");
        acceptor.setDaemon(true);
        this.acceptThread = acceptor;
        acceptor.start();
    }

    /**
     * Authenticates, reassembles, and dispatches one {@code 0x27} or {@code 0x28} frame,
     * returning zero frames (more fragments needed) or {@code >= 1} authenticated response frames.
     */
    public List<byte[]> handleAuthenticatedFrame(final byte[] frameBytes, final long nowMs) throws IOException {
        final byte frameType = DaemonHistoryWireCodec.peekFrameType(frameBytes);
        final String localNodeId = this.config.daemon().nodeId();
        final String secret = this.config.daemon().clusterSecret();

        final DaemonHistoryWireCodec.RpcFragment frag = DaemonHistoryWireCodec.decodeFragment(
            frameBytes,
            frameType,
            localNodeId,
            secret
        );
        if (!this.replayGuard.accept(frag.originNodeId(), frameType, frag.frameSeq(), frag.timestampMillis(), nowMs)) {
            return encodeResponse(
                frameType,
                frag.op() | 0x80,
                frag.requestId(),
                frag.originNodeId(),
                DaemonHistoryWireCodec.STATUS_REPLAY_OR_SKEW,
                new byte[0],
                nowMs
            );
        }
        final DaemonHistoryWireCodec.FragmentReassembler.OfferOutcome outcome =
            this.reassembler.offer(frag, nowMs);
        if (outcome.statusCode() != DaemonHistoryWireCodec.STATUS_OK) {
            return encodeResponse(
                frameType,
                frag.op() | 0x80,
                frag.requestId(),
                frag.originNodeId(),
                outcome.statusCode(),
                new byte[0],
                nowMs
            );
        }
        if (outcome.completed() == null) {
            return List.of();
        }
        return dispatchReassembled(outcome.completed(), nowMs);
    }

    private List<byte[]> dispatchReassembled(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final long nowMs
    ) throws IOException {
        final int respOp = rpc.op() | 0x80;
        if (rpc.frameType() == DaemonHistoryWireCodec.FRAME_HISTORY_QUERY_RPC) {
            return switch (rpc.op()) {
                case DaemonHistoryWireCodec.HQ_OP_STATUS -> handleStatus(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_SNAPSHOT_LIST -> handleSnapshotList(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_SNAPSHOT_DIFF -> handleSnapshotDiff(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_ACTION_QUERY -> handleActionQuery(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_CONFLICT_CHECK -> handleConflictCheck(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_PURGE_PREVIEW -> handlePurgePreview(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_HEALTH -> handleHealth(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_CLIP_LIST -> handleClipList(rpc, respOp, nowMs);
                case DaemonHistoryWireCodec.HQ_OP_CLIP_FETCH -> handleClipFetch(rpc, respOp, nowMs);
                default -> encodeResponse(
                    rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                    DaemonHistoryWireCodec.STATUS_NOT_FOUND, new byte[0], nowMs
                );
            };
        }
        return switch (rpc.op()) {
            case DaemonHistoryWireCodec.HA_OP_STORAGE_MAINT -> handleStorageMaint(rpc, respOp, nowMs);
            case DaemonHistoryWireCodec.HA_OP_WAL_APPEND -> handleWalAppend(rpc, respOp, nowMs);
            case DaemonHistoryWireCodec.HA_OP_PROMOTE_REGION -> handlePromoteRegion(rpc, respOp, nowMs);
            case DaemonHistoryWireCodec.HA_OP_DEMOTE_REGION -> handleDemoteRegion(rpc, respOp, nowMs);
            case DaemonHistoryWireCodec.HA_OP_CLIP_FRAGMENT_SHIP -> handleClipFragmentShip(rpc, respOp, nowMs);
            case DaemonHistoryWireCodec.HA_OP_CLIP_MAINT -> handleClipMaint(rpc, respOp, nowMs);
            default -> encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        };
    }

    private List<byte[]> handleStatus(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        final DaemonPitrArchiver.StatusSnapshot pitr =
            this.pitrArchiver != null ? this.pitrArchiver.statusSnapshot() : null;
        final DaemonAuditArchiver.StatusSnapshot audit =
            this.auditArchiver != null ? this.auditArchiver.statusSnapshot() : null;

        int flags = 0;
        if (pitr != null && pitr.enabled()) {
            flags |= 1 << 0;
        }
        if (audit != null && audit.enabled()) {
            flags |= 1 << 1;
        }
        if (audit != null && audit.linkedToSnapshots()) {
            flags |= 1 << 2;
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeUTF(this.config.daemon().nodeId());
            out.writeByte(1); // STORAGE_ONLINE
            out.writeByte(flags);
            out.writeByte(audit != null ? audit.sidecarMode().ordinal() : 0);
            out.writeLong(pitr != null ? pitr.bytesUsed() : 0L);
            out.writeLong(pitr != null ? pitr.capBytes() : 0L);
            out.writeLong(audit != null ? audit.bytesUsed() : 0L);
            out.writeLong(audit != null ? audit.capBytes() : 0L);
            out.writeLong(pitr != null ? pitr.oldestWallTimeMs() : 0L);
            out.writeLong(pitr != null ? pitr.newestWallTimeMs() : 0L);
            out.writeLong(audit != null ? audit.oldestTick() : 0L);
            out.writeLong(audit != null ? audit.newestTick() : 0L);
            out.writeInt(pitr != null ? pitr.epochCount() : 0);
            out.writeInt(audit != null ? audit.segmentCount() : 0);
            out.writeLong(0L); // auditRingDropsTotal (compute-side)
            out.writeLong((pitr != null ? pitr.secDedRepairsTotal() : 0L)
                + (audit != null ? audit.secDedRepairsTotal() : 0L));
            out.writeLong(audit != null ? audit.sidecarFallbacksTotal() : 0L);
            out.writeShort(0); // offlineReplicaCount
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleSnapshotList(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.pitrArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        long minMs = 0L;
        long maxMs = Long.MAX_VALUE;
        int maxResults = 64;
        if (rpc.payload().length >= 18) {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
                minMs = in.readLong();
                maxMs = in.readLong();
                maxResults = Math.max(1, Math.min(1_024, in.readUnsignedShort()));
            }
        }
        final List<EpochSnapshot> snaps = this.pitrArchiver.listSnapshots(minMs, maxMs, maxResults);
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + snaps.size() * 48);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(DaemonHistoryWireCodec.COVERAGE_COMPLETE);
            out.writeShort(snaps.size());
            for (final EpochSnapshot s : snaps) {
                out.writeInt((int) s.epochId());
                out.writeLong(s.wallTimeMillis());
                out.writeShort(s.tier().code());
                final List<DaemonPitrArchiver.RegionWatermark> wms =
                    this.pitrArchiver.watermarksForEpoch(s.epochId());
                out.writeShort(wms.size());
                for (final DaemonPitrArchiver.RegionWatermark wm : wms) {
                    out.writeUTF(wm.worldId());
                    out.writeInt(wm.rx());
                    out.writeInt(wm.rz());
                    out.writeUTF(wm.originNodeId());
                    out.writeLong(wm.leaseEpoch());
                    out.writeLong(wm.regionTickWatermark());
                }
            }
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleSnapshotDiff(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.pitrArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final String worldId;
        final long epochA;
        final long epochB;
        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
            worldId = in.readUTF();
            epochA = in.readLong();
            epochB = in.readLong();
            minX = in.readInt();
            minY = in.readInt();
            minZ = in.readInt();
            maxX = in.readInt();
            maxY = in.readInt();
            maxZ = in.readInt();
        }
        final BoxDiffResult diff = this.pitrArchiver.diffBox(
            worldId, epochA, epochB, minX, minY, minZ, maxX, maxY, maxZ
        );
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + diff.diffs().size() * 20);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(DaemonHistoryWireCodec.COVERAGE_COMPLETE);
            out.writeInt(diff.diffs().size());
            out.writeInt(diff.octantsSkipped());
            for (final var ch : diff.diffs()) {
                out.writeInt(ch.x());
                out.writeInt(ch.y());
                out.writeInt(ch.z());
                out.writeInt(ch.oldState());
                out.writeInt(ch.newState());
            }
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleActionQuery(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.auditArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final int mode;
        final String worldId;
        final int x;
        final int y;
        final int z;
        final int radiusOrActor;
        final long minTick;
        final long maxTick;
        final boolean merkleGuided;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
            mode = in.readUnsignedByte();
            worldId = in.readUTF();
            x = in.readInt();
            y = in.readInt();
            z = in.readInt();
            radiusOrActor = in.readInt();
            minTick = in.readLong();
            maxTick = in.readLong();
            merkleGuided = in.readBoolean();
        }
        final LcauArchiveEngine.QueryResult res = switch (mode) {
            case 0 -> this.auditArchiver.inspectBlock(worldId, x, y, z, minTick, maxTick, merkleGuided);
            case 1 -> this.auditArchiver.lookupRadius(worldId, x, y, z, radiusOrActor, null, minTick, maxTick);
            case 2 -> this.auditArchiver.lookupActor(radiusOrActor, minTick, maxTick);
            default -> throw new IOException("Unsupported HQ_OP_ACTION_QUERY mode: " + mode);
        };
        int covFlags = DaemonHistoryWireCodec.COVERAGE_COMPLETE;
        if (res.sidecarFallbacks() > 0) {
            covFlags |= DaemonHistoryWireCodec.COVERAGE_SIDECAR_FALLBACK;
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + res.events().size() * 44);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(covFlags);
            out.writeInt(res.chunksSkippedBySidecar());
            out.writeInt(res.chunksSkippedByMerkle());
            out.writeInt(res.events().size());
            for (final AuditEvent ev : res.events()) {
                out.writeLong(ev.tick());
                out.writeLong(ev.rootCauseId());
                out.writeUTF(ev.worldId());
                out.writeInt(ev.x());
                out.writeInt(ev.y());
                out.writeInt(ev.z());
                out.writeInt(ev.actorId());
                out.writeByte(ev.action());
                out.writeInt(ev.oldState());
                out.writeInt(ev.newState());
                out.writeInt(ev.amount());
            }
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleConflictCheck(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.auditArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final DaemonHistoryWireCodec.ConflictCheckRequest req =
            DaemonHistoryWireCodec.decodeConflictCheckRequest(rpc.payload());
        final DaemonHistoryWireCodec.ConflictCheckResponse resp =
            this.auditArchiver.evaluateConflictCheck(req);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK,
            DaemonHistoryWireCodec.encodeConflictCheckResponse(resp),
            nowMs
        );
    }

    private List<byte[]> handlePurgePreview(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        final int mask;
        final long cutoff;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
            mask = in.readUnsignedByte();
            cutoff = in.readLong();
        }
        int candidateAuditSegs = 0;
        int pinnedCount = 0;
        if ((mask & 0x02) != 0 && this.auditArchiver != null) {
            for (final var ze : this.auditArchiver.zoneEntries()) {
                if (ze.maxTick() < cutoff) {
                    candidateAuditSegs++;
                }
            }
            pinnedCount = this.auditArchiver.pinnedPitrEpochIds().size();
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(32);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(DaemonHistoryWireCodec.COVERAGE_COMPLETE);
            out.writeInt(0);
            out.writeLong(0L);
            out.writeInt(candidateAuditSegs);
            out.writeLong(0L);
            out.writeInt(pinnedCount);
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleStorageMaint(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        final DaemonHistoryWireCodec.StorageMaintRequest req =
            DaemonHistoryWireCodec.decodeStorageMaintRequest(rpc.payload());
        final byte[] cached = this.idempotencyCache.lookup(req.txId(), nowMs);
        if (cached != null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, cached, nowMs
            );
        }
        final long startNs = System.nanoTime();
        int purged = 0;
        int rebuilt = 0;
        int activeSidecarOrd = this.auditArchiver != null ? this.auditArchiver.activeSidecarMode().ordinal() : 0;
        String diag;
        switch (req.maintOp()) {
            case DaemonHistoryWireCodec.MAINT_PURGE_EXECUTE -> {
                if (req.confirmTokenHash64() == 0L) {
                    return encodeResponse(
                        rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                        DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
                    );
                }
                if ((req.targetSubsystemMask() & 0x02) != 0 && this.auditArchiver != null) {
                    purged = this.auditArchiver.purgeOlderThan(req.cutoffTimeMs());
                }
                diag = "Purged " + purged + " segment(s)";
            }
            case DaemonHistoryWireCodec.MAINT_INDEX_REBUILD, DaemonHistoryWireCodec.MAINT_INDEX_SET_MODE -> {
                if (this.auditArchiver == null) {
                    return encodeResponse(
                        rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                        DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
                    );
                }
                final SidecarMode[] vals = SidecarMode.values();
                final SidecarMode mode = (req.sidecarModeOrdinal() >= 0 && req.sidecarModeOrdinal() < vals.length)
                    ? vals[req.sidecarModeOrdinal()]
                    : this.auditArchiver.activeSidecarMode();
                rebuilt = this.auditArchiver.rebuildSidecars(mode);
                activeSidecarOrd = mode.ordinal();
                diag = "Rebuilt " + rebuilt + " sidecar(s) in mode " + mode;
            }
            default -> {
                return encodeResponse(
                    rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                    DaemonHistoryWireCodec.STATUS_NOT_FOUND, new byte[0], nowMs
                );
            }
        }
        final long durMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        final byte[] respBytes = DaemonHistoryWireCodec.encodeStorageMaintResponse(
            new DaemonHistoryWireCodec.StorageMaintResponse(
                req.txId(), req.maintOp(), purged, 0L, rebuilt, activeSidecarOrd, durMs, diag
            )
        );
        this.idempotencyCache.record(req.txId(), respBytes, nowMs);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, respBytes, nowMs
        );
    }

    private List<byte[]> handleWalAppend(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        final DaemonHistoryWireCodec.WalAppendRequest req =
            DaemonHistoryWireCodec.decodeWalAppendRequest(rpc.payload());
        final byte[] cached = this.idempotencyCache.lookup(req.txId(), nowMs);
        if (cached != null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, cached, nowMs
            );
        }
        final long walSeq = this.wal.appendTyped(
            req.recordKind(),
            req.worldId(),
            req.storageCategory(),
            req.rx(),
            req.rz(),
            req.chunkIndex(),
            req.contentHash64(),
            req.payload(),
            nowMs
        );
        if (req.recordKind() == SingleSegmentChunkWal.KIND_LCA_DELTA) {
            if (this.lanReplication != null
                && req.chunkIndex() != SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL
                && req.payload().length <= DaemonStorageWireCodec.MAX_LCA_CHUNK_DELTA_BYTES) {
                this.lanReplication.replicateChunkDelta(
                    req.worldId(), req.storageCategory(), req.rx(), req.rz(), req.chunkIndex(), req.payload()
                );
            }
            if (this.compactor != null) {
                this.compactor.compactEligibleRegions();
            }
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(16);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(walSeq);
        }
        final byte[] respBytes = buf.toByteArray();
        this.idempotencyCache.record(req.txId(), respBytes, nowMs);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, respBytes, nowMs
        );
    }

    private List<byte[]> handleHealth(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeUTF(this.config.daemon().nodeId());
            out.writeByte(DaemonStoragePlacement.STORAGE_STATE_ONLINE);
            out.writeLong(this.wal.totalWalDiskBytes());
            out.writeInt(this.compactor != null ? this.compactor.warmRegionCount() : 0);
            out.writeInt(this.lanReplication != null ? (int) Math.min(Integer.MAX_VALUE, this.lanReplication.localEcFragmentCount()) : 0);
            out.writeInt(this.lanReplication != null ? this.lanReplication.boundStoragePort() : this.config.daemon().storagePort());
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handlePromoteRegion(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.compactor == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final DaemonHistoryWireCodec.RegionHandoffRequest req =
            DaemonHistoryWireCodec.decodeRegionHandoffRequest(rpc.payload());
        final byte[] cached = this.idempotencyCache.lookup(req.txId(), nowMs);
        if (cached != null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, cached, nowMs
            );
        }
        final RegionWalCompactor.PromotionResult promoted = this.compactor.promoteRegion(
            req.worldId(), req.storageCategory(), req.rx(), req.rz(), Path.of(req.localRegionPath())
        );
        final byte[] respBytes = DaemonHistoryWireCodec.encodeRegionHandoffResponse(
            new DaemonHistoryWireCodec.RegionHandoffResponse(
                promoted.promotedLocal(),
                promoted.chunksCompacted(),
                promoted.bytesCopied(),
                promoted.promotedLocal() ? "PROMOTED_LOCAL" : "NOT_FOUND_LOCAL"
            )
        );
        this.idempotencyCache.record(req.txId(), respBytes, nowMs);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            promoted.promotedLocal() ? DaemonHistoryWireCodec.STATUS_OK : DaemonHistoryWireCodec.STATUS_NOT_FOUND,
            respBytes,
            nowMs
        );
    }

    private List<byte[]> handleDemoteRegion(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.compactor == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final DaemonHistoryWireCodec.RegionHandoffRequest req =
            DaemonHistoryWireCodec.decodeRegionHandoffRequest(rpc.payload());
        final byte[] cached = this.idempotencyCache.lookup(req.txId(), nowMs);
        if (cached != null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, cached, nowMs
            );
        }
        final RegionWalCompactor.DemotionResult demoted = this.compactor.demoteRegion(
            req.worldId(), req.storageCategory(), req.rx(), req.rz(), Path.of(req.localRegionPath())
        );
        final byte[] respBytes = DaemonHistoryWireCodec.encodeRegionHandoffResponse(
            new DaemonHistoryWireCodec.RegionHandoffResponse(
                demoted.demoted(),
                demoted.manifestChunkCount(),
                demoted.bytesCopied(),
                "DEMOTED_LOCAL"
            )
        );
        this.idempotencyCache.record(req.txId(), respBytes, nowMs);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, respBytes, nowMs
        );
    }

    private List<byte[]> handleClipList(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.clipArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final List<LctkArchiveEngine.ClipMetadata> clips = this.clipArchiver.listClipMetadata();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + clips.size() * 72);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(DaemonHistoryWireCodec.COVERAGE_COMPLETE);
            out.writeInt(clips.size());
            for (final LctkArchiveEngine.ClipMetadata c : clips) {
                out.writeLong(c.clipId().getMostSignificantBits());
                out.writeLong(c.clipId().getLeastSignificantBits());
                out.writeBoolean(c.pinned());
                out.writeLong(c.sizeBytes());
                out.writeLong(c.startWallMs());
                out.writeLong(c.endWallMs());
                out.writeByte(c.fidelityMode().code());
                out.writeByte(c.worldMode().code());
                out.writeInt(c.gopCount());
                out.writeInt(c.actorCount());
            }
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleClipFetch(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.clipArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        if (rpc.payload().length < 16) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_NOT_FOUND, new byte[0], nowMs
            );
        }
        final UUID clipId;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
            clipId = new UUID(in.readLong(), in.readLong());
        }
        final byte[] raw = this.clipArchiver.readClipBytes(clipId);
        if (raw == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_NOT_FOUND, new byte[0], nowMs
            );
        }
        if (raw.length > DaemonHistoryWireCodec.MAX_HISTORY_REASSEMBLED_BYTES - 32) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_BUSY_BACKPRESSURE, new byte[0], nowMs
            );
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(20 + raw.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(clipId.getMostSignificantBits());
            out.writeLong(clipId.getLeastSignificantBits());
            out.writeInt(raw.length);
            out.write(raw);
        }
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, buf.toByteArray(), nowMs
        );
    }

    private List<byte[]> handleClipFragmentShip(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.clipArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final UUID txId;
        final UUID clipId;
        final int gopIndex;
        final long leaseEpoch;
        final long startTick;
        final long endTick;
        final byte[] gopPayload;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
            txId = new UUID(in.readLong(), in.readLong());
            clipId = new UUID(in.readLong(), in.readLong());
            gopIndex = in.readInt();
            leaseEpoch = in.readLong();
            startTick = in.readLong();
            endTick = in.readLong();
            final int len = in.readInt();
            if (len <= 0 || len > DaemonHistoryWireCodec.MAX_HISTORY_REASSEMBLED_BYTES) {
                throw new IOException("Invalid clip GOP fragment length: " + len);
            }
            gopPayload = in.readNBytes(len);
            if (gopPayload.length != len) {
                throw new IOException("Truncated clip GOP fragment payload");
            }
        }
        final byte[] cached = this.idempotencyCache.lookup(txId, nowMs);
        if (cached != null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, cached, nowMs
            );
        }
        final byte[] envelope =
            DaemonClipGopStagingSink.encodeWalClipGopPayload(
                clipId, gopIndex, rpc.originNodeId(), leaseEpoch, startTick, endTick, gopPayload);
        final long walSeq =
            this.wal.appendTyped(
                SingleSegmentChunkWal.KIND_LCTK_GOP,
                "minecraft:overworld",
                SingleSegmentChunkWal.CAT_CLIP_GOP,
                0,
                0,
                SingleSegmentChunkWal.NON_CHUNK_INDEX_SENTINEL,
                leaseEpoch,
                envelope,
                nowMs
            );
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(32);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeLong(clipId.getMostSignificantBits());
            out.writeLong(clipId.getLeastSignificantBits());
            out.writeInt(gopIndex);
            out.writeLong(walSeq);
        }
        final byte[] respBytes = buf.toByteArray();
        this.idempotencyCache.record(txId, respBytes, nowMs);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, respBytes, nowMs
        );
    }

    private List<byte[]> handleClipMaint(
        final DaemonHistoryWireCodec.ReassembledRpc rpc,
        final int respOp,
        final long nowMs
    ) throws IOException {
        if (this.clipArchiver == null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED, new byte[0], nowMs
            );
        }
        final UUID txId;
        final int maintOp;
        final UUID clipId;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rpc.payload()))) {
            txId = new UUID(in.readLong(), in.readLong());
            maintOp = in.readUnsignedByte();
            clipId = new UUID(in.readLong(), in.readLong());
        }
        final byte[] cached = this.idempotencyCache.lookup(txId, nowMs);
        if (cached != null) {
            return encodeResponse(
                rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                DaemonHistoryWireCodec.STATUS_DUPLICATE_TX_ALREADY_APPLIED, cached, nowMs
            );
        }
        int affected = 0;
        String detail;
        switch (maintOp) {
            case DaemonHistoryWireCodec.CLIP_MAINT_PIN -> {
                this.clipArchiver.pinClip(clipId, null, null, false);
                affected = 1;
                detail = "pinned " + clipId;
            }
            case DaemonHistoryWireCodec.CLIP_MAINT_UNPIN -> {
                affected = this.clipArchiver.unpinClip(clipId) ? 1 : 0;
                detail = affected > 0 ? "unpinned " + clipId : "not pinned";
            }
            case DaemonHistoryWireCodec.CLIP_MAINT_PURGE -> {
                affected = this.clipArchiver.purgeClip(clipId) ? 1 : 0;
                detail = affected > 0 ? "purged " + clipId : "not found";
            }
            case DaemonHistoryWireCodec.CLIP_MAINT_SWEEP -> {
                final LctkArchiveEngine.RetentionReport rep = this.clipArchiver.enforceRetentionAndCap(nowMs);
                affected = rep.expiredDeleted() + rep.capEvicted();
                detail = "expired=" + rep.expiredDeleted() + " evicted=" + rep.capEvicted();
            }
            default -> {
                return encodeResponse(
                    rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
                    DaemonHistoryWireCodec.STATUS_NOT_FOUND, new byte[0], nowMs
                );
            }
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeByte(maintOp);
            out.writeInt(affected);
            out.writeUTF(detail);
        }
        final byte[] respBytes = buf.toByteArray();
        this.idempotencyCache.record(txId, respBytes, nowMs);
        return encodeResponse(
            rpc.frameType(), respOp, rpc.requestId(), rpc.originNodeId(),
            DaemonHistoryWireCodec.STATUS_OK, respBytes, nowMs
        );
    }

    private List<byte[]> encodeResponse(
        final byte frameType,
        final int op,
        final UUID requestId,
        final String targetNodeId,
        final int status,
        final byte[] payload,
        final long nowMs
    ) throws IOException {
        final long seq = this.responseSeq.getAndIncrement();
        return DaemonHistoryWireCodec.encodeFragmented(
            frameType,
            op,
            requestId,
            this.config.daemon().nodeId(),
            targetNodeId,
            seq,
            nowMs,
            status,
            payload,
            DaemonHistoryWireCodec.LAN_MAX_CHUNK_PAYLOAD_BYTES,
            this.config.daemon().clusterSecret()
        );
    }

    private void acceptLoop() {
        final ServerSocketChannel ssc = this.serverChannel;
        final ExecutorService exec = this.clientExecutor;
        if (ssc == null || exec == null) {
            return;
        }
        while (!this.closed.get() && ssc.isOpen()) {
            try {
                final SocketChannel client = ssc.accept();
                exec.submit(() -> serveClient(client));
            } catch (final ClosedChannelException ex) {
                LOGGER.debug("[GoldLeaf-StorageDaemon] IPC server channel closed: {}", ex.getMessage());
                break;
            } catch (final IOException ex) {
                if (!this.closed.get()) {
                    LOGGER.warn("[GoldLeaf-StorageDaemon S-004] IPC accept error", ex);
                }
            }
        }
    }

    private void serveClient(final SocketChannel client) {
        try (client) {
            while (!this.closed.get() && client.isOpen()) {
                final byte[] reqFrame = DaemonHistoryWireCodec.readLengthPrefixedFrame(client);
                if (reqFrame == null) {
                    break;
                }
                final List<byte[]> responses = handleAuthenticatedFrame(reqFrame, System.currentTimeMillis());
                for (final byte[] respFrame : responses) {
                    DaemonHistoryWireCodec.writeLengthPrefixedFrame(client, respFrame);
                }
            }
        } catch (final IOException ex) {
            if (!this.closed.get()) {
                LOGGER.warn("[GoldLeaf-StorageDaemon S-004] IPC client session terminated: {}", ex.getMessage());
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        IOException firstError = null;
        final ServerSocketChannel ssc = this.serverChannel;
        this.serverChannel = null;
        if (ssc != null) {
            try {
                ssc.close();
            } catch (final IOException ex) {
                firstError = ex;
            }
        }
        final ExecutorService exec = this.clientExecutor;
        this.clientExecutor = null;
        if (exec != null) {
            exec.shutdownNow();
            try {
                exec.awaitTermination(2L, TimeUnit.SECONDS);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        final Path sock = this.socketPath;
        this.socketPath = null;
        if (sock != null) {
            try {
                Files.deleteIfExists(sock);
            } catch (final IOException ex) {
                if (firstError != null) {
                    firstError.addSuppressed(ex);
                } else {
                    firstError = ex;
                }
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }
}
