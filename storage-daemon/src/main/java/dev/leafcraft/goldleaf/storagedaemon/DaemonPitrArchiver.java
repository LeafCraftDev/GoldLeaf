package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpCompactor;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.github.dailystruggle.anvil.pitr.LcpMerkleDiffEngine.BoxDiffResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
 * Clustered {@code S_storage} lossless 4D spatiotemporal snapshot archiver running inside
 * {@code :GoldLeaf:storage-daemon} ({@code goldleaf-ADR-054} {@code PITR-05}, {@code PITR-06},
 * {@code REQ-GL-STOR-010}, {@code S-002}, {@code S-004}).
 *
 * <p>Consumes committed {@link SingleSegmentChunkWal} ({@code GWAL}) {@code 0x1A} chunk-delta and
 * {@code 0x22} playerdata frames under {@link StorageDaemonLock}, tracks per-region
 * {@code (originNodeId, leaseEpoch, regionTickWatermark)} watermarks (rejecting stale pre-cutover
 * frames from fenced shards fail-closed), drives {@link LcpArchiveEngine} with zero Zstd streams,
 * persists an atomic {@code pitr-wal-cursor.meta}, enforces token-bucket write pacing, and serves
 * zero-wake read-only {@code 0x27} queries and fail-closed {@code 0x28} offline-patch / purge
 * requests.</p>
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-043
 * @trace REQ-GL-STOR-010, S-002, S-004
 */
public final class DaemonPitrArchiver implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(DaemonPitrArchiver.class);

    public static final int WAL_CHUNK_PAYLOAD_MAGIC = 0x4C435057; // "LCPW"
    public static final int WAL_LAYER_NBT_MAGIC = 0x4C43504E; // "LCPN"
    public static final int MAX_TRACKED_UNDO_EPOCHS = 1_024;
    private static final String CURSOR_FILE = "pitr-wal-cursor.meta";

    /** Per-region provenance watermark recorded for cross-shard timeline ordering ({@code PITR-05}). */
    public record RegionWatermark(
        String worldId,
        int rx,
        int rz,
        String originNodeId,
        long leaseEpoch,
        long regionTickWatermark
    ) {
    }

    /** Result of polling {@link SingleSegmentChunkWal} and committing an epoch checkpoint. */
    public record ArchiveCycleReport(
        int walRecordsConsumed,
        int staleLeaseRecordsRejected,
        long lastArchivedWalSeq,
        @Nullable EpochSnapshot committedEpoch
    ) {
    }

    /** Operational health summary mapped to {@code HQ_OP_STATUS} ({@code 0x27} op {@code 0x01}). */
    public record StatusSnapshot(
        boolean enabled,
        int epochCount,
        long bytesUsed,
        long capBytes,
        long oldestWallTimeMs,
        long newestWallTimeMs,
        long lastArchivedWalSeq,
        long staleLeaseRejectedTotal,
        long secDedRepairsTotal
    ) {
    }

    /** Result of fail-closed {@code HA_OP_OFFLINE_PATCH} execution ({@code goldleaf-ADR-054} §5.4.5). */
    public record OfflinePatchResult(
        int statusCode,
        int appliedBlocks,
        long newWalSeq,
        long undoEpochId,
        String diagnosticMessage
    ) {
    }

    private record RegionKey(String worldId, int rx, int rz) {
    }

    private record ChunkKey(String worldId, int chunkX, int chunkZ) {
    }

    private record LayerKey(int layerId, String worldId, int rx, int rz, int localIdx) {
    }

    private final StorageDaemonConfig daemonConfig;
    private final StorageDaemonConfig.SnapshotsSection snapConfig;
    private final SingleSegmentChunkWal wal;
    private final Path archiveDir;
    private final Path cursorPath;
    private final LcpArchiveEngine engine;
    private final Object lock = new Object();

    private final Map<RegionKey, RegionWatermark> regionWatermarks = new LinkedHashMap<>();
    private final Map<UUID, Long> undoEpochByUuid = new LinkedHashMap<>();
    private final Map<Long, List<RegionWatermark>> epochWatermarks = new LinkedHashMap<>();
    private final AtomicLong staleLeaseRejectedTotal = new AtomicLong(0L);
    private final AtomicLong secDedRepairsTotal = new AtomicLong(0L);

    private long lastArchivedWalSeq = 0L;
    private double writeBucketTokensBytes;
    private long lastBucketRefillNanos;
    private boolean closed = false;

    public DaemonPitrArchiver(
        final StorageDaemonConfig daemonConfig,
        final StorageDaemonLock daemonLock,
        final SingleSegmentChunkWal wal
    ) throws IOException {
        Objects.requireNonNull(daemonConfig, "daemonConfig");
        Objects.requireNonNull(daemonLock, "daemonLock");
        Objects.requireNonNull(wal, "wal");
        if (!daemonLock.isHeld()) {
            throw new IllegalStateException("StorageDaemonLock must be held before opening DaemonPitrArchiver (PITR-05)");
        }
        this.daemonConfig = daemonConfig;
        this.snapConfig = daemonConfig.snapshots();
        this.wal = wal;
        this.archiveDir = this.snapConfig.resolveArchiveDir(daemonConfig.resolvedStorageRoot());
        this.cursorPath = this.archiveDir.resolve(CURSOR_FILE);
        this.engine = LcpArchiveEngine.openWritable(this.archiveDir, this.snapConfig.toPitrConfig());
        this.writeBucketTokensBytes = (double) this.snapConfig.maxWriteMbps() * 1024.0D * 1024.0D;
        this.lastBucketRefillNanos = System.nanoTime();
        loadCursorLocked();
    }

    /** Encodes a Layer 0 chunk voxel snapshot with provenance metadata for {@code GWAL} {@code 0x1A} ingestion. */
    public static byte[] encodeWalVoxelPayload(
        final String originNodeId,
        final long leaseEpoch,
        final long regionTickWatermark,
        final int[][] sections
    ) throws IOException {
        Objects.requireNonNull(originNodeId, "originNodeId");
        Objects.requireNonNull(sections, "sections");
        if (leaseEpoch <= 0L) {
            throw new IllegalArgumentException("leaseEpoch must be > 0");
        }
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(256 + sections.length * 16);
        try (DataOutputStream out = new DataOutputStream(outBuf)) {
            out.writeInt(WAL_CHUNK_PAYLOAD_MAGIC);
            out.writeUTF(originNodeId);
            out.writeLong(leaseEpoch);
            out.writeLong(regionTickWatermark);
            out.writeShort(sections.length);
            for (final int[] sec : sections) {
                if (sec == null || sec.length != 4096) {
                    throw new IllegalArgumentException("Each voxel section must have length 4096");
                }
                boolean uniform = true;
                final int first = sec[0];
                for (int i = 1; i < 4096; i++) {
                    if (sec[i] != first) {
                        uniform = false;
                        break;
                    }
                }
                if (uniform) {
                    out.writeByte(0); // uniform inline (0-Zstd)
                    out.writeInt(first);
                } else {
                    out.writeByte(1); // RLE runs of (count:u16, stateId:i32)
                    final List<int[]> runs = new ArrayList<>();
                    int cur = sec[0];
                    int runLen = 1;
                    for (int i = 1; i < 4096; i++) {
                        if (sec[i] == cur) {
                            runLen++;
                        } else {
                            runs.add(new int[] {runLen, cur});
                            cur = sec[i];
                            runLen = 1;
                        }
                    }
                    runs.add(new int[] {runLen, cur});
                    out.writeShort(runs.size());
                    for (final int[] r : runs) {
                        out.writeShort(r[0]);
                        out.writeInt(r[1]);
                    }
                }
            }
        }
        return outBuf.toByteArray();
    }

    /** Encodes a Layer 1..3 lossless dictionary-coded NBT payload with provenance for {@code GWAL}. */
    public static byte[] encodeWalLayerNbtPayload(
        final String originNodeId,
        final long leaseEpoch,
        final long regionTickWatermark,
        final int layerId,
        final int localIdx,
        final Map<String, byte[]> entries
    ) throws IOException {
        Objects.requireNonNull(originNodeId, "originNodeId");
        Objects.requireNonNull(entries, "entries");
        if (leaseEpoch <= 0L) {
            throw new IllegalArgumentException("leaseEpoch must be > 0");
        }
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(outBuf)) {
            out.writeInt(WAL_LAYER_NBT_MAGIC);
            out.writeUTF(originNodeId);
            out.writeLong(leaseEpoch);
            out.writeLong(regionTickWatermark);
            out.writeByte(layerId);
            out.writeShort(localIdx);
            out.writeInt(entries.size());
            for (final Map.Entry<String, byte[]> e : entries.entrySet()) {
                out.writeUTF(e.getKey());
                final byte[] v = e.getValue() != null ? e.getValue() : new byte[0];
                out.writeInt(v.length);
                out.write(v);
            }
        }
        return outBuf.toByteArray();
    }

    /**
     * Drains newly committed {@code GWAL} snapshot records ({@code 0x1A} + {@code 0x22}), rejects
     * stale pre-cutover frames ({@code leaseEpoch < observedLeaseEpoch}), coalesces intra-epoch
     * churn, commits an atomic {@code LCP-ICD-1.0} epoch, and persists {@code pitr-wal-cursor.meta}.
     */
    public ArchiveCycleReport archivePendingFromWal(
        final long wallTimeMillis,
        final EpochTier tier,
        final int maxWalRecords
    ) throws IOException {
        Objects.requireNonNull(tier, "tier");
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<SingleSegmentChunkWal.WalRecord> records =
                this.wal.readRecordsAfter(this.lastArchivedWalSeq, maxWalRecords);
            if (records.isEmpty()) {
                return new ArchiveCycleReport(0, 0, this.lastArchivedWalSeq, null);
            }

            final Map<ChunkKey, int[][]> coalescedVoxels = new LinkedHashMap<>();
            final Map<LayerKey, Map<String, byte[]>> coalescedNbt = new LinkedHashMap<>();
            final List<RegionWatermark> touchedWatermarks = new ArrayList<>();
            int staleRejected = 0;
            long maxSeqSeen = this.lastArchivedWalSeq;
            long totalPayloadBytes = 0L;

            for (final SingleSegmentChunkWal.WalRecord rec : records) {
                maxSeqSeen = Math.max(maxSeqSeen, rec.walSeq());
                if (rec.recordKind() != SingleSegmentChunkWal.KIND_LCP_EPOCH) {
                    continue;
                }
                final String cat = rec.storageCategory();
                if (SingleSegmentChunkWal.CAT_PLAYERDATA.equals(cat) && !this.snapConfig.includePlayerdata()) {
                    continue;
                }
                totalPayloadBytes += rec.payload().length;
                if (SingleSegmentChunkWal.CAT_REGION_VOXEL.equals(cat)) {
                    final DecodedVoxelWal dv = decodeWalVoxelPayload(rec.payload());
                    final RegionKey rk = new RegionKey(rec.worldId(), rec.regionX(), rec.regionZ());
                    if (!acceptLeaseWatermarkLocked(rk, dv.originNodeId, dv.leaseEpoch, dv.regionTickWatermark)) {
                        staleRejected++;
                        this.staleLeaseRejectedTotal.incrementAndGet();
                        continue;
                    }
                    final int chunkX = (rec.regionX() << 5) | (rec.chunkIndex() & 31);
                    final int chunkZ = (rec.regionZ() << 5) | ((rec.chunkIndex() >>> 5) & 31);
                    coalescedVoxels.put(new ChunkKey(rec.worldId(), chunkX, chunkZ), dv.sections);
                    touchedWatermarks.add(this.regionWatermarks.get(rk));
                } else if (SingleSegmentChunkWal.CAT_BLOCK_ENTITIES.equals(cat)
                    || SingleSegmentChunkWal.CAT_ENTITIES_POI.equals(cat)
                    || SingleSegmentChunkWal.CAT_PLAYERDATA.equals(cat)) {
                    final DecodedLayerNbtWal dn = decodeWalLayerNbtPayload(rec.payload());
                    final RegionKey rk = new RegionKey(rec.worldId(), rec.regionX(), rec.regionZ());
                    if (!acceptLeaseWatermarkLocked(rk, dn.originNodeId, dn.leaseEpoch, dn.regionTickWatermark)) {
                        staleRejected++;
                        this.staleLeaseRejectedTotal.incrementAndGet();
                        continue;
                    }
                    coalescedNbt.put(
                        new LayerKey(dn.layerId, rec.worldId(), rec.regionX(), rec.regionZ(), dn.localIdx),
                        dn.entries
                    );
                    touchedWatermarks.add(this.regionWatermarks.get(rk));
                }
            }

            EpochSnapshot committed = null;
            if (!coalescedVoxels.isEmpty() || !coalescedNbt.isEmpty()) {
                paceWriteTokensLocked(totalPayloadBytes);
                final LcpArchiveEngine.EpochBuilder builder = this.engine.beginEpoch(wallTimeMillis, tier);
                for (final Map.Entry<ChunkKey, int[][]> e : coalescedVoxels.entrySet()) {
                    builder.putChunkVoxels(e.getKey().worldId(), e.getKey().chunkX(), e.getKey().chunkZ(), e.getValue());
                }
                for (final Map.Entry<LayerKey, Map<String, byte[]>> e : coalescedNbt.entrySet()) {
                    final LayerKey lk = e.getKey();
                    builder.putLayerNbt(lk.layerId(), lk.worldId(), lk.rx(), lk.rz(), lk.localIdx(), e.getValue());
                }
                committed = builder.commit();
                this.epochWatermarks.put(committed.epochId(), deduplicateWatermarks(touchedWatermarks));
            }

            this.lastArchivedWalSeq = maxSeqSeen;
            writeCursorLocked();
            return new ArchiveCycleReport(records.size(), staleRejected, this.lastArchivedWalSeq, committed);
        }
    }

    /** Runs Hot -> Warm -> Cold tiered compaction while honoring pinned epochs from {@link DaemonAuditArchiver}. */
    public LcpCompactor.CompactionReport runTieredCompaction(
        final long nowWallTimeMillis,
        final Set<Long> pinnedEpochIds
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final Set<Long> allPinned = new LinkedHashSet<>(pinnedEpochIds != null ? pinnedEpochIds : Set.of());
            allPinned.addAll(this.undoEpochByUuid.values());
            return this.engine.compact(nowWallTimeMillis, allPinned);
        }
    }

    /**
     * Executes fail-closed {@code HA_OP_OFFLINE_PATCH} ({@code 0x28} op {@code 0x04}) strictly
     * when {@code daemon.offline-region-policy == "storage-daemon-offline-patch"} and no higher
     * {@code leaseEpoch} has been observed for {@code (worldId, rx, rz)} ({@code goldleaf-ADR-054}
     * §5.4.6, {@code S-004}).
     */
    public OfflinePatchResult applyOfflinePatch(
        final UUID undoId,
        final String worldId,
        final int rx,
        final int rz,
        final long lastKnownLeaseEpoch,
        final Map<Integer, int[][]> patchedChunksByLocalIdx,
        final long nowMs
    ) throws IOException {
        Objects.requireNonNull(undoId, "undoId");
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(patchedChunksByLocalIdx, "patchedChunksByLocalIdx");
        if (!"storage-daemon-offline-patch".equals(this.daemonConfig.daemon().offlineRegionPolicy())) {
            return new OfflinePatchResult(
                DaemonHistoryWireCodec.STATUS_POLICY_DISABLED,
                0,
                0L,
                0L,
                "storage-daemon offline-region-policy is '" + this.daemonConfig.daemon().offlineRegionPolicy() + "'"
            );
        }
        synchronized (this.lock) {
            ensureOpenLocked();
            final RegionKey rk = new RegionKey(worldId, rx, rz);
            final RegionWatermark observed = this.regionWatermarks.get(rk);
            if (observed != null && observed.leaseEpoch() > lastKnownLeaseEpoch) {
                return new OfflinePatchResult(
                    DaemonHistoryWireCodec.STATUS_LEASE_FENCED,
                    0,
                    0L,
                    0L,
                    "Region leaseEpoch " + observed.leaseEpoch() + " > lastKnownLeaseEpoch " + lastKnownLeaseEpoch
                );
            }

            final long nextLeaseEpoch = Math.max(1L, lastKnownLeaseEpoch);
            // Commit pre-operation undo checkpoint of current latest snapshot state (if present)
            long undoEpochId = 0L;
            final List<Long> epochIds = this.engine.listEpochIds();
            if (!epochIds.isEmpty()) {
                final long latestId = epochIds.get(epochIds.size() - 1);
                final LcpArchiveEngine.EpochBuilder undoBuilder = this.engine.beginEpoch(nowMs, EpochTier.HOT);
                boolean captured = false;
                for (final int localIdx : patchedChunksByLocalIdx.keySet()) {
                    final int cx = (rx << 5) | (localIdx & 31);
                    final int cz = (rz << 5) | ((localIdx >>> 5) & 31);
                    final int[][] prev = this.engine.checkoutChunkVoxels(worldId, cx, cz, latestId);
                    if (prev != null) {
                        undoBuilder.putChunkVoxels(worldId, cx, cz, prev);
                        captured = true;
                    }
                }
                if (captured) {
                    undoEpochId = undoBuilder.commit().epochId();
                    recordUndoEpochLocked(undoId, undoEpochId);
                }
            }

            long lastSeq = 0L;
            int appliedBlocks = 0;
            for (final Map.Entry<Integer, int[][]> entry : patchedChunksByLocalIdx.entrySet()) {
                final int localIdx = entry.getKey();
                final int[][] sections = entry.getValue();
                final byte[] walPayload = encodeWalVoxelPayload(
                    this.daemonConfig.daemon().nodeId(),
                    nextLeaseEpoch,
                    nowMs,
                    sections
                );
                final long hash64 = LcpArchiveFormat.contentHash64(walPayload, 0, walPayload.length);
                lastSeq = this.wal.appendTyped(
                    SingleSegmentChunkWal.KIND_LCP_EPOCH,
                    worldId,
                    SingleSegmentChunkWal.CAT_REGION_VOXEL,
                    rx,
                    rz,
                    localIdx,
                    hash64,
                    walPayload,
                    nowMs
                );
                appliedBlocks += sections.length * 4096;
            }
            this.wal.flushIfDirty(nowMs);
            archivePendingFromWal(nowMs, EpochTier.HOT, Math.max(16, patchedChunksByLocalIdx.size() + 4));
            writeCursorLocked();
            return new OfflinePatchResult(
                DaemonHistoryWireCodec.STATUS_OK,
                appliedBlocks,
                lastSeq,
                undoEpochId,
                "Offline patch committed and archived"
            );
        }
    }

    /** Zero-wake read-only snapshot list for {@code HQ_OP_SNAPSHOT_LIST}. */
    public List<EpochSnapshot> listSnapshots(final long minTimeMs, final long maxTimeMs, final int maxResults)
        throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<Long> ids = this.engine.listEpochIds();
            final List<EpochSnapshot> out = new ArrayList<>();
            for (final long id : ids) {
                final EpochSnapshot snap = this.engine.loadEpoch(id);
                if (snap.wallTimeMillis() >= minTimeMs && snap.wallTimeMillis() <= maxTimeMs) {
                    out.add(snap);
                    if (out.size() >= maxResults) {
                        break;
                    }
                }
            }
            return out;
        }
    }

    /** Zero-wake {@code O(1)} Merkle bounding-box diff between two epochs for {@code HQ_OP_SNAPSHOT_DIFF}. */
    public BoxDiffResult diffBox(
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
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.diffBox(
                worldId,
                epochA,
                epochB,
                minX,
                minY,
                minZ,
                maxX,
                maxY,
                maxZ,
                LcpArchiveEngine.DEFAULT_MIN_SECTION_Y,
                LcpArchiveEngine.DEFAULT_SECTION_COUNT
            );
        }
    }

    /** Zero-wake chunk voxel checkout at {@code epochId}. */
    public int @Nullable [][] checkoutChunkVoxels(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long epochId
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.checkoutChunkVoxels(worldId, chunkX, chunkZ, epochId);
        }
    }

    /** Zero-wake Layer 1..3 NBT checkout (including Layer 3 dict-NBT playerdata). */
    public @Nullable Map<String, byte[]> checkoutLayerNbt(
        final int layerId,
        final String worldId,
        final int rx,
        final int rz,
        final int localIdx,
        final long epochId
    ) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            return this.engine.checkoutLayerNbt(layerId, worldId, rx, rz, localIdx, epochId);
        }
    }

    public List<RegionWatermark> watermarksForEpoch(final long epochId) {
        synchronized (this.lock) {
            final List<RegionWatermark> wms = this.epochWatermarks.get(epochId);
            return wms != null ? List.copyOf(wms) : List.copyOf(this.regionWatermarks.values());
        }
    }

    public @Nullable RegionWatermark latestWatermark(final String worldId, final int rx, final int rz) {
        synchronized (this.lock) {
            return this.regionWatermarks.get(new RegionKey(worldId, rx, rz));
        }
    }

    public @Nullable Long resolveUndoEpochId(final UUID undoId) {
        synchronized (this.lock) {
            return this.undoEpochByUuid.get(undoId);
        }
    }

    public long lastArchivedWalSeq() {
        synchronized (this.lock) {
            return this.lastArchivedWalSeq;
        }
    }

    public long latestEpochId() throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<Long> ids = this.engine.listEpochIds();
            return ids.isEmpty() ? 0L : ids.get(ids.size() - 1);
        }
    }

    /** Exposes the underlying {@link LcpArchiveEngine} for {@link DaemonAuditArchiver} state-linked elision. */
    public LcpArchiveEngine engine() {
        return this.engine;
    }

    public LcpArchiveEngine.VerifyReport verify() throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final LcpArchiveEngine.VerifyReport rep = this.engine.verify();
            this.secDedRepairsTotal.addAndGet(rep.secDedRepairs());
            return rep;
        }
    }

    public StatusSnapshot statusSnapshot() throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<Long> ids = this.engine.listEpochIds();
            long oldest = 0L;
            long newest = 0L;
            if (!ids.isEmpty()) {
                oldest = this.engine.loadEpoch(ids.get(0)).wallTimeMillis();
                newest = this.engine.loadEpoch(ids.get(ids.size() - 1)).wallTimeMillis();
            }
            return new StatusSnapshot(
                this.snapConfig.enabled(),
                ids.size(),
                directorySizeBytes(this.archiveDir),
                (long) this.snapConfig.maxArchiveGb() * 1024L * 1024L * 1024L,
                oldest,
                newest,
                this.lastArchivedWalSeq,
                this.staleLeaseRejectedTotal.get(),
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
                this.undoEpochByUuid.clear();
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
            throw new IOException("DaemonPitrArchiver is closed");
        }
    }

    private void recordUndoEpochLocked(final UUID undoId, final long epochId) {
        if (this.undoEpochByUuid.size() >= MAX_TRACKED_UNDO_EPOCHS && !this.undoEpochByUuid.containsKey(undoId)) {
            final var it = this.undoEpochByUuid.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        this.undoEpochByUuid.put(undoId, epochId);
    }

    private boolean acceptLeaseWatermarkLocked(
        final RegionKey key,
        final String originNodeId,
        final long leaseEpoch,
        final long regionTickWatermark
    ) {
        final RegionWatermark prev = this.regionWatermarks.get(key);
        if (prev != null && leaseEpoch < prev.leaseEpoch()) {
            LOGGER.warn(
                "[GoldLeaf-DaemonPITR S-004] Rejected stale WAL frame for ({}, {}, {}) from node {} "
                    + "(leaseEpoch {} < active {})",
                key.worldId(), key.rx(), key.rz(), originNodeId, leaseEpoch, prev.leaseEpoch()
            );
            return false;
        }
        this.regionWatermarks.put(
            key,
            new RegionWatermark(key.worldId(), key.rx(), key.rz(), originNodeId, leaseEpoch, regionTickWatermark)
        );
        return true;
    }

    private void paceWriteTokensLocked(final long bytes) {
        final long nowNanos = System.nanoTime();
        final double elapsedSec = Math.max(0.0D, (nowNanos - this.lastBucketRefillNanos) / 1_000_000_000.0D);
        this.lastBucketRefillNanos = nowNanos;
        final double rateBytesPerSec = (double) this.snapConfig.maxWriteMbps() * 1024.0D * 1024.0D;
        this.writeBucketTokensBytes = Math.min(
            rateBytesPerSec,
            this.writeBucketTokensBytes + elapsedSec * rateBytesPerSec
        );
        this.writeBucketTokensBytes -= bytes;
        if (this.writeBucketTokensBytes < 0.0D) {
            final long sleepMs = Math.min(250L, (long) Math.ceil((-this.writeBucketTokensBytes / rateBytesPerSec) * 1000.0D));
            if (sleepMs > 0L) {
                try {
                    Thread.sleep(sleepMs);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            this.writeBucketTokensBytes = 0.0D;
            this.lastBucketRefillNanos = System.nanoTime();
        }
    }

    private void loadCursorLocked() throws IOException {
        if (!Files.exists(this.cursorPath)) {
            return;
        }
        final byte[] raw = Files.readAllBytes(this.cursorPath);
        if (raw.length < 16) {
            throw new IOException("Truncated pitr-wal-cursor.meta (S-004)");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            final int expectedCrc = in.readInt();
            final byte[] body = java.util.Arrays.copyOfRange(raw, 4, raw.length);
            if (LcpArchiveFormat.crc32c(body, 0, body.length) != expectedCrc) {
                throw new IOException("CRC-32C mismatch in pitr-wal-cursor.meta (S-004)");
            }
            this.lastArchivedWalSeq = in.readLong();
            final int wmCount = in.readInt();
            for (int i = 0; i < wmCount; i++) {
                final String w = in.readUTF();
                final int rx = in.readInt();
                final int rz = in.readInt();
                final String origin = in.readUTF();
                final long lease = in.readLong();
                final long tick = in.readLong();
                this.regionWatermarks.put(new RegionKey(w, rx, rz), new RegionWatermark(w, rx, rz, origin, lease, tick));
            }
            final int undoCount = in.readInt();
            for (int i = 0; i < undoCount; i++) {
                final UUID id = new UUID(in.readLong(), in.readLong());
                final long ep = in.readLong();
                this.undoEpochByUuid.put(id, ep);
            }
        }
    }

    private void writeCursorLocked() throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(body)) {
            out.writeLong(this.lastArchivedWalSeq);
            out.writeInt(this.regionWatermarks.size());
            for (final RegionWatermark wm : this.regionWatermarks.values()) {
                out.writeUTF(wm.worldId());
                out.writeInt(wm.rx());
                out.writeInt(wm.rz());
                out.writeUTF(wm.originNodeId());
                out.writeLong(wm.leaseEpoch());
                out.writeLong(wm.regionTickWatermark());
            }
            out.writeInt(this.undoEpochByUuid.size());
            for (final Map.Entry<UUID, Long> e : this.undoEpochByUuid.entrySet()) {
                out.writeLong(e.getKey().getMostSignificantBits());
                out.writeLong(e.getKey().getLeastSignificantBits());
                out.writeLong(e.getValue());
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

    private record DecodedVoxelWal(String originNodeId, long leaseEpoch, long regionTickWatermark, int[][] sections) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof DecodedVoxelWal other)) {
                return false;
            }
            return this.leaseEpoch == other.leaseEpoch
                && this.regionTickWatermark == other.regionTickWatermark
                && Objects.equals(this.originNodeId, other.originNodeId)
                && Arrays.deepEquals(this.sections, other.sections);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.originNodeId, this.leaseEpoch, this.regionTickWatermark);
            return 31 * result + Arrays.deepHashCode(this.sections);
        }

        @Override
        public String toString() {
            return "DecodedVoxelWal[originNodeId=" + this.originNodeId
                + ", leaseEpoch=" + this.leaseEpoch
                + ", regionTickWatermark=" + this.regionTickWatermark
                + ", sections=" + Arrays.deepToString(this.sections) + "]";
        }
    }

    private record DecodedLayerNbtWal(
        String originNodeId,
        long leaseEpoch,
        long regionTickWatermark,
        int layerId,
        int localIdx,
        Map<String, byte[]> entries
    ) {
    }

    private static DecodedVoxelWal decodeWalVoxelPayload(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int magic = in.readInt();
            if (magic != WAL_CHUNK_PAYLOAD_MAGIC) {
                throw new IOException("Invalid WAL voxel payload magic: 0x" + Integer.toHexString(magic));
            }
            final String origin = in.readUTF();
            final long lease = in.readLong();
            final long tick = in.readLong();
            final int secCount = in.readUnsignedShort();
            if (secCount < 1 || secCount > 64) {
                throw new IOException("Invalid section count in WAL voxel payload: " + secCount);
            }
            final int[][] sections = new int[secCount][4096];
            for (int s = 0; s < secCount; s++) {
                final int mode = in.readUnsignedByte();
                if (mode == 0) {
                    final int fill = in.readInt();
                    java.util.Arrays.fill(sections[s], fill);
                } else if (mode == 1) {
                    final int runCount = in.readUnsignedShort();
                    int idx = 0;
                    for (int r = 0; r < runCount; r++) {
                        final int len = in.readUnsignedShort();
                        final int state = in.readInt();
                        if (idx + len > 4096) {
                            throw new IOException("RLE section overflow in WAL voxel payload");
                        }
                        for (int k = 0; k < len; k++) {
                            sections[s][idx++] = state;
                        }
                    }
                    if (idx != 4096) {
                        throw new IOException("RLE section underflow in WAL voxel payload: " + idx);
                    }
                } else {
                    throw new IOException("Unknown WAL voxel section mode: " + mode);
                }
            }
            return new DecodedVoxelWal(origin, lease, tick, sections);
        }
    }

    private static DecodedLayerNbtWal decodeWalLayerNbtPayload(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int magic = in.readInt();
            if (magic != WAL_LAYER_NBT_MAGIC) {
                throw new IOException("Invalid WAL layer-NBT payload magic: 0x" + Integer.toHexString(magic));
            }
            final String origin = in.readUTF();
            final long lease = in.readLong();
            final long tick = in.readLong();
            final int layerId = in.readUnsignedByte();
            final int localIdx = in.readUnsignedShort();
            final int count = in.readInt();
            if (count < 0 || count > 65_536) {
                throw new IOException("Invalid WAL layer-NBT entry count: " + count);
            }
            final Map<String, byte[]> entries = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                final String k = in.readUTF();
                final int vLen = in.readInt();
                if (vLen < 0 || vLen > 4 * 1024 * 1024) {
                    throw new IOException("Invalid WAL layer-NBT value length: " + vLen);
                }
                final byte[] v = in.readNBytes(vLen);
                if (v.length != vLen) {
                    throw new IOException("Truncated WAL layer-NBT value");
                }
                entries.put(k, v);
            }
            return new DecodedLayerNbtWal(origin, lease, tick, layerId, localIdx, entries);
        }
    }

    private static List<RegionWatermark> deduplicateWatermarks(final List<RegionWatermark> list) {
        final Map<RegionKey, RegionWatermark> dedup = new LinkedHashMap<>();
        for (final RegionWatermark wm : list) {
            if (wm != null) {
                dedup.put(new RegionKey(wm.worldId(), wm.rx(), wm.rz()), wm);
            }
        }
        return List.copyOf(dedup.values());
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
