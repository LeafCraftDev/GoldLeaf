package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.audit.LcauArchiveEngine;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.audit.LcauZoneMap.ZoneEntry;
import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Clustered {@code S_storage} zero-Zstd Causal Action DAG audit archiver running inside
 * {@code :GoldLeaf:storage-daemon} ({@code goldleaf-ADR-055} {@code AUDIT-01..07},
 * {@code REQ-GL-STOR-011}, {@code S-002}, {@code S-004}).
 *
 * <p>Consumes committed {@link SingleSegmentChunkWal} ({@code GWAL}) action-batch frames under
 * {@link StorageDaemonLock}, rejects stale pre-cutover frames ({@code leaseEpoch} monotonicity),
 * drives {@link LcauArchiveEngine} + decoupled rebuildable {@code .lcax} sidecars, links
 * automatically to {@link DaemonPitrArchiver} for state-linked elision and {@code 0 B}
 * Merkle-guided epoch skipping, coordinates retention bridge materialization before PITR epoch
 * eviction ({@code AUDIT-02}), and serves zero-wake {@code 0x27} queries and {@code 0x28}
 * {@code HA_OP_STORAGE_MAINT} operations.</p>
 *
 * @governedBy goldleaf-ADR-055, goldleaf-ADR-054, goldleaf-ADR-043
 * @trace REQ-GL-STOR-011, S-002, S-004
 */
public final class DaemonAuditArchiver implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(DaemonAuditArchiver.class);

    public static final int WAL_AUDIT_BATCH_MAGIC = 0x4C434157; // "LCAW"
    private static final String CURSOR_FILE = "audit-wal-cursor.meta";

    /** Per-region provenance watermark for multi-shard action timeline ordering ({@code AUDIT-05}). */
    public record RegionAuditWatermark(String worldId, int rx, int rz, String originNodeId, long leaseEpoch) {
    }

    /** Result of polling {@link SingleSegmentChunkWal} and appending action segments. */
    public record AuditCycleReport(
        int walRecordsConsumed,
        int staleLeaseRecordsRejected,
        int segmentsAppended,
        int eventsArchived,
        int eventsLifted,
        int oldStatesElided,
        int newStatesElided,
        long lastArchivedWalSeq
    ) {
    }

    /** Operational health summary mapped to {@code HQ_OP_STATUS}. */
    public record StatusSnapshot(
        boolean enabled,
        boolean linkedToSnapshots,
        SidecarMode sidecarMode,
        int segmentCount,
        long bytesUsed,
        long capBytes,
        long oldestTick,
        long newestTick,
        long lastArchivedWalSeq,
        long staleLeaseRejectedTotal,
        long sidecarFallbacksTotal,
        long secDedRepairsTotal
    ) {
    }

    private record RegionKey(String worldId, int rx, int rz) {
    }

    private final StorageDaemonConfig.ActionsSection actionsConfig;
    private final SingleSegmentChunkWal wal;
    private final @Nullable DaemonPitrArchiver linkedPitrArchiver;
    private final Path archiveDir;
    private final Path cursorPath;
    private final LcauArchiveEngine engine;
    private final Object lock = new Object();

    private final Map<RegionKey, RegionAuditWatermark> regionWatermarks = new LinkedHashMap<>();
    private final AtomicLong staleLeaseRejectedTotal = new AtomicLong(0L);
    private final AtomicLong sidecarFallbacksTotal = new AtomicLong(0L);
    private final AtomicLong secDedRepairsTotal = new AtomicLong(0L);

    private SidecarMode activeSidecarMode;
    private long lastArchivedWalSeq = 0L;
    private boolean closed = false;

    public DaemonAuditArchiver(
        final StorageDaemonConfig daemonConfig,
        final StorageDaemonLock daemonLock,
        final SingleSegmentChunkWal wal,
        final @Nullable DaemonPitrArchiver linkedPitrArchiver
    ) throws IOException {
        Objects.requireNonNull(daemonConfig, "daemonConfig");
        Objects.requireNonNull(daemonLock, "daemonLock");
        Objects.requireNonNull(wal, "wal");
        if (!daemonLock.isHeld()) {
            throw new IllegalStateException("StorageDaemonLock must be held before opening DaemonAuditArchiver (AUDIT-07)");
        }
        this.actionsConfig = daemonConfig.actions();
        this.wal = wal;
        this.linkedPitrArchiver = this.actionsConfig.linkSnapshots() ? linkedPitrArchiver : null;
        this.archiveDir = this.actionsConfig.resolveArchiveDir(daemonConfig.resolvedStorageRoot());
        this.cursorPath = this.archiveDir.resolve(CURSOR_FILE);
        final LcpArchiveEngine pitrEngine = this.linkedPitrArchiver != null ? this.linkedPitrArchiver.engine() : null;
        this.engine = LcauArchiveEngine.openWritable(this.archiveDir, this.actionsConfig.toAuditConfig(), pitrEngine);
        this.activeSidecarMode = this.actionsConfig.sidecarMode();
        loadCursorLocked();
    }

    /** Encodes a batch of region-owned {@link AuditEvent}s with shard provenance for {@code GWAL} ingestion. */
    public static byte[] encodeWalAuditBatch(
        final String originNodeId,
        final long leaseEpoch,
        final long pitrStartEpochId,
        final long pitrEndEpochId,
        final List<AuditEvent> events
    ) throws IOException {
        Objects.requireNonNull(originNodeId, "originNodeId");
        Objects.requireNonNull(events, "events");
        if (leaseEpoch <= 0L) {
            throw new IllegalArgumentException("leaseEpoch must be > 0");
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + events.size() * 48);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeInt(WAL_AUDIT_BATCH_MAGIC);
            out.writeUTF(originNodeId);
            out.writeLong(leaseEpoch);
            out.writeLong(pitrStartEpochId);
            out.writeLong(pitrEndEpochId);
            out.writeInt(events.size());
            for (final AuditEvent ev : events) {
                out.writeLong(ev.tick());
                out.writeUTF(ev.worldId());
                out.writeInt(ev.x());
                out.writeInt(ev.y());
                out.writeInt(ev.z());
                out.writeInt(ev.actorId());
                out.writeByte(ev.action());
                out.writeInt(ev.oldState());
                out.writeInt(ev.newState());
                out.writeInt(ev.amount());
                final byte[] meta = ev.metaBytes();
                out.writeInt(meta != null ? meta.length : 0);
                if (meta != null && meta.length > 0) {
                    out.write(meta);
                }
                out.writeLong(ev.rootCauseId());
            }
        }
        return buf.toByteArray();
    }

    /**
     * Drains newly committed {@code GWAL} action-batch records, enforces monotonic
     * {@code leaseEpoch} per region, appends Causal Action DAG segments with optional
     * {@code ADR-054} state-linked elision, and persists {@code audit-wal-cursor.meta}.
     */
    public AuditCycleReport archivePendingFromWal(final int maxWalRecords) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<SingleSegmentChunkWal.WalRecord> records =
                this.wal.readRecordsAfter(this.lastArchivedWalSeq, maxWalRecords);
            if (records.isEmpty()) {
                return new AuditCycleReport(0, 0, 0, 0, 0, 0, 0, this.lastArchivedWalSeq);
            }

            int staleRejected = 0;
            int segsAppended = 0;
            int eventsArchived = 0;
            int eventsLifted = 0;
            int oldElided = 0;
            int newElided = 0;
            long maxSeqSeen = this.lastArchivedWalSeq;

            for (final SingleSegmentChunkWal.WalRecord rec : records) {
                maxSeqSeen = Math.max(maxSeqSeen, rec.walSeq());
                if (rec.recordKind() != SingleSegmentChunkWal.KIND_LCAU_BATCH) {
                    continue;
                }
                final DecodedAuditWal batch = decodeWalAuditBatch(rec.payload());
                final RegionKey rk = new RegionKey(rec.worldId(), rec.regionX(), rec.regionZ());
                final RegionAuditWatermark prev = this.regionWatermarks.get(rk);
                if (prev != null && batch.leaseEpoch < prev.leaseEpoch()) {
                    staleRejected++;
                    this.staleLeaseRejectedTotal.incrementAndGet();
                    LOGGER.warn(
                        "[GoldLeaf-DaemonAudit S-004] Rejected stale audit WAL batch for ({}, {}, {}) from {} "
                            + "(leaseEpoch {} < active {})",
                        rec.worldId(), rec.regionX(), rec.regionZ(), batch.originNodeId,
                        batch.leaseEpoch, prev.leaseEpoch()
                    );
                    continue;
                }
                this.regionWatermarks.put(
                    rk,
                    new RegionAuditWatermark(rec.worldId(), rec.regionX(), rec.regionZ(), batch.originNodeId, batch.leaseEpoch)
                );
                if (batch.events.isEmpty()) {
                    continue;
                }

                long startEp = batch.pitrStartEpochId;
                long endEp = batch.pitrEndEpochId;
                if (this.linkedPitrArchiver != null && endEp <= 0L) {
                    endEp = this.linkedPitrArchiver.latestEpochId();
                    if (startEp <= 0L && endEp > 1L) {
                        startEp = endEp - 1L;
                    }
                }
                final LcauArchiveEngine.AppendReport rep = this.engine.appendRegionEpoch(
                    rec.worldId(),
                    rec.regionX(),
                    rec.regionZ(),
                    batch.events,
                    startEp,
                    endEp
                );
                segsAppended++;
                eventsArchived += rep.eventsInput();
                eventsLifted += rep.eventsLifted();
                oldElided += rep.oldStatesElided();
                newElided += rep.newStatesElided();
            }

            this.lastArchivedWalSeq = maxSeqSeen;
            writeCursorLocked();
            return new AuditCycleReport(
                records.size(),
                staleRejected,
                segsAppended,
                eventsArchived,
                eventsLifted,
                oldElided,
                newElided,
                this.lastArchivedWalSeq
            );
        }
    }

    /** Returns all {@code ADR-054} PITR epoch IDs currently referenced by state-linked audit segments. */
    public Set<Long> pinnedPitrEpochIds() {
        synchronized (this.lock) {
            final Set<Long> pinned = new LinkedHashSet<>();
            for (final ZoneEntry ze : this.engine.zoneEntries()) {
                if (ze.pitrStartEpochId() > 0L) {
                    pinned.add(ze.pitrStartEpochId());
                }
                if (ze.pitrEndEpochId() > 0L) {
                    pinned.add(ze.pitrEndEpochId());
                }
            }
            return pinned;
        }
    }

    /**
     * Materializes inline state bridges for all state-linked audit segments referencing
     * {@code expiringPitrEpochId} so that snapshot epoch can be reclaimed without breaking
     * canonical audit replay ({@code AUDIT-02}).
     */
    public int materializeBridgesForPitrEpoch(final long expiringPitrEpochId) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.materializeStateBridgesForPitrEpoch(expiringPitrEpochId);
        }
    }

    /** Zero-wake point inspect query ({@code HQ_OP_ACTION_QUERY} mode {@code POINT_INSPECT}). */
    public LcauArchiveEngine.QueryResult inspectBlock(
        final String worldId,
        final int x,
        final int y,
        final int z,
        final long minTick,
        final long maxTick,
        final boolean merkleGuidedNetOnly
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final LcauArchiveEngine.QueryResult res = this.engine.inspectBlock(
                worldId, x, y, z, minTick, maxTick, merkleGuidedNetOnly
            );
            this.sidecarFallbacksTotal.addAndGet(res.sidecarFallbacks());
            return res;
        }
    }

    /** Zero-wake spatial lookup query. */
    public LcauArchiveEngine.QueryResult lookupRadius(
        final String worldId,
        final int cx,
        final int cy,
        final int cz,
        final int radius,
        final @Nullable Integer actorFilter,
        final long minTick,
        final long maxTick
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.lookupRadius(worldId, cx, cy, cz, radius, actorFilter, minTick, maxTick);
        }
    }

    /** Zero-wake global actor lookup pruned by {@code actorBloom64}. */
    public LcauArchiveEngine.QueryResult lookupActor(final int actorId, final long minTick, final long maxTick)
        throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.lookupActor(actorId, minTick, maxTick);
        }
    }

    /**
     * Evaluates {@code HQ_OP_CONFLICT_CHECK} ({@code 0x27} op {@code 0x05}) against local
     * {@code S_storage} segments to detect later non-matching mutations on candidate rollback
     * coordinates ({@code goldleaf-ADR-055} §4.2, {@code AUDIT-06}).
     */
    public DaemonHistoryWireCodec.ConflictCheckResponse evaluateConflictCheck(
        final DaemonHistoryWireCodec.ConflictCheckRequest req
    ) throws IOException {
        Objects.requireNonNull(req, "req");
        synchronized (this.lock) {
            ensureOpenLocked();
            int minEpoch = Integer.MAX_VALUE;
            int maxEpoch = 0;
            long maxCoveredTick = 0L;
            for (final ZoneEntry ze : this.engine.zoneEntries()) {
                if (ze.worldId().equals(req.worldId()) && ze.rx() == req.rx() && ze.rz() == req.rz()) {
                    minEpoch = Math.min(minEpoch, (int) ze.epochId());
                    maxEpoch = Math.max(maxEpoch, (int) ze.epochId());
                    maxCoveredTick = Math.max(maxCoveredTick, ze.maxTick());
                }
            }
            if (minEpoch == Integer.MAX_VALUE) {
                minEpoch = 0;
            }

            final List<DaemonHistoryWireCodec.ConflictEntry> conflicts = new ArrayList<>();
            for (final DaemonHistoryWireCodec.ConflictCheckCoord coord : req.coords()) {
                final LcauArchiveEngine.QueryResult res = this.engine.inspectBlock(
                    req.worldId(),
                    coord.x(),
                    coord.y(),
                    coord.z(),
                    coord.lastTargetMs() + 1L,
                    req.upperBoundMs(),
                    false
                );
                this.sidecarFallbacksTotal.addAndGet(res.sidecarFallbacks());
                for (final AuditEvent ev : res.events()) {
                    if (ev.tick() > coord.lastTargetMs()) {
                        conflicts.add(new DaemonHistoryWireCodec.ConflictEntry(
                            ev.x(),
                            ev.y(),
                            ev.z(),
                            new UUID(0L, ev.actorId()),
                            "actor#" + ev.actorId(),
                            ev.tick(),
                            ev.action()
                        ));
                        break;
                    }
                }
            }
            return new DaemonHistoryWireCodec.ConflictCheckResponse(
                DaemonHistoryWireCodec.COVERAGE_COMPLETE,
                minEpoch,
                maxEpoch,
                maxCoveredTick,
                conflicts
            );
        }
    }

    public LcauArchiveEngine.RollbackPlan planPlayerRollback(
        final String worldId,
        final int targetActorId,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long minTick,
        final long maxTick,
        final ConflictPolicy policy
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.planPlayerRollback(
                worldId, targetActorId, minX, minY, minZ, maxX, maxY, maxZ, minTick, maxTick, policy
            );
        }
    }

    public LcauArchiveEngine.RollbackPlan planCausalUndo(
        final String worldId,
        final long rootCauseId,
        final ConflictPolicy policy
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.planCausalUndo(worldId, rootCauseId, policy);
        }
    }

    /** {@code O(1)} lock-free segment purge ({@code AUDIT-07}, {@code HA_OP_STORAGE_MAINT}). */
    public int purgeOlderThan(final long cutoffTick) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.purgeSegmentsOlderThan(cutoffTick);
        }
    }

    /** Deterministically rebuilds decoupled {@code .lcax} sidecars ({@code AUDIT-03}, {@code HA_OP_STORAGE_MAINT}). */
    public int rebuildSidecars(final SidecarMode mode) throws IOException {
        Objects.requireNonNull(mode, "mode");
        synchronized (this.lock) {
            ensureOpenLocked();
            final int rebuilt = this.engine.rebuildSidecars(mode);
            this.activeSidecarMode = mode;
            return rebuilt;
        }
    }

    public LcauArchiveEngine.VerifyReport verify() throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final LcauArchiveEngine.VerifyReport rep = this.engine.verify();
            this.secDedRepairsTotal.addAndGet(rep.secDedRepairs());
            this.sidecarFallbacksTotal.addAndGet(rep.sidecarFaults());
            return rep;
        }
    }

    public long lastArchivedWalSeq() {
        synchronized (this.lock) {
            return this.lastArchivedWalSeq;
        }
    }

    public SidecarMode activeSidecarMode() {
        synchronized (this.lock) {
            return this.activeSidecarMode;
        }
    }

    public List<ZoneEntry> zoneEntries() {
        synchronized (this.lock) {
            return this.engine.zoneEntries();
        }
    }

    public StatusSnapshot statusSnapshot() throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<ZoneEntry> zones = this.engine.zoneEntries();
            long oldest = Long.MAX_VALUE;
            long newest = 0L;
            for (final ZoneEntry ze : zones) {
                oldest = Math.min(oldest, ze.minTick());
                newest = Math.max(newest, ze.maxTick());
            }
            if (oldest == Long.MAX_VALUE) {
                oldest = 0L;
            }
            return new StatusSnapshot(
                this.actionsConfig.enabled(),
                this.linkedPitrArchiver != null,
                this.activeSidecarMode,
                zones.size(),
                directorySizeBytes(this.archiveDir),
                (long) this.actionsConfig.maxArchiveGb() * 1024L * 1024L * 1024L,
                oldest,
                newest,
                this.lastArchivedWalSeq,
                this.staleLeaseRejectedTotal.get(),
                this.sidecarFallbacksTotal.get(),
                this.secDedRepairsTotal.get()
            );
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (this.lock) {
            if (this.closed) {
                return;
            }
            this.closed = true;
            IOException firstError = null;
            try {
                writeCursorLocked();
            } catch (final IOException ex) {
                firstError = ex;
            } finally {
                try {
                    this.engine.close();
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

    private void ensureOpenLocked() throws IOException {
        if (this.closed) {
            throw new IOException("DaemonAuditArchiver is closed");
        }
    }

    private void loadCursorLocked() throws IOException {
        if (!Files.exists(this.cursorPath)) {
            return;
        }
        final byte[] raw = Files.readAllBytes(this.cursorPath);
        if (raw.length < 16) {
            throw new IOException("Truncated audit-wal-cursor.meta (S-004)");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            final int expectedCrc = in.readInt();
            final byte[] body = java.util.Arrays.copyOfRange(raw, 4, raw.length);
            if (LcpArchiveFormat.crc32c(body, 0, body.length) != expectedCrc) {
                throw new IOException("CRC-32C mismatch in audit-wal-cursor.meta (S-004)");
            }
            this.lastArchivedWalSeq = in.readLong();
            final int count = in.readInt();
            for (int i = 0; i < count; i++) {
                final String w = in.readUTF();
                final int rx = in.readInt();
                final int rz = in.readInt();
                final String origin = in.readUTF();
                final long lease = in.readLong();
                this.regionWatermarks.put(new RegionKey(w, rx, rz), new RegionAuditWatermark(w, rx, rz, origin, lease));
            }
        }
    }

    private void writeCursorLocked() throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(body)) {
            out.writeLong(this.lastArchivedWalSeq);
            out.writeInt(this.regionWatermarks.size());
            for (final RegionAuditWatermark wm : this.regionWatermarks.values()) {
                out.writeUTF(wm.worldId());
                out.writeInt(wm.rx());
                out.writeInt(wm.rz());
                out.writeUTF(wm.originNodeId());
                out.writeLong(wm.leaseEpoch());
            }
        }
        final byte[] bodyBytes = body.toByteArray();
        final ByteArrayOutputStream full = new ByteArrayOutputStream(4 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(full)) {
            out.writeInt(LcpArchiveFormat.crc32c(bodyBytes, 0, bodyBytes.length));
            out.write(bodyBytes);
        }
        LcpArchiveFormat.writeAtomicFile(this.cursorPath, full.toByteArray());
    }

    private record DecodedAuditWal(
        String originNodeId,
        long leaseEpoch,
        long pitrStartEpochId,
        long pitrEndEpochId,
        List<AuditEvent> events
    ) {
    }

    private static DecodedAuditWal decodeWalAuditBatch(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int magic = in.readInt();
            if (magic != WAL_AUDIT_BATCH_MAGIC) {
                throw new IOException("Invalid WAL audit batch magic: 0x" + Integer.toHexString(magic));
            }
            final String origin = in.readUTF();
            final long lease = in.readLong();
            final long startEp = in.readLong();
            final long endEp = in.readLong();
            final int count = in.readInt();
            if (count < 0 || count > 262_144) {
                throw new IOException("WAL audit batch event count out of bounds: " + count);
            }
            final List<AuditEvent> events = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final long tick = in.readLong();
                final String world = in.readUTF();
                final int x = in.readInt();
                final int y = in.readInt();
                final int z = in.readInt();
                final int actorId = in.readInt();
                final int action = in.readUnsignedByte();
                final int oldState = in.readInt();
                final int newState = in.readInt();
                final int amountDelta = in.readInt();
                final int metaLen = in.readInt();
                if (metaLen < 0 || metaLen > 1024 * 1024) {
                    throw new IOException("WAL audit event metaLen out of bounds: " + metaLen);
                }
                final byte[] meta = metaLen > 0 ? in.readNBytes(metaLen) : null;
                if (meta != null && meta.length != metaLen) {
                    throw new IOException("Truncated WAL audit event meta");
                }
                final long rootCauseId = in.readLong();
                events.add(new AuditEvent(
                    tick, world, x, y, z, actorId, action, oldState, newState, amountDelta, meta, rootCauseId
                ));
            }
            return new DecodedAuditWal(origin, lease, startEp, endEp, events);
        }
    }

    private static long directorySizeBytes(final Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return 0L;
        }
        try (var stream = Files.walk(dir)) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (final IOException ex) {
                    return 0L;
                }
            }).sum();
        }
    }
}
