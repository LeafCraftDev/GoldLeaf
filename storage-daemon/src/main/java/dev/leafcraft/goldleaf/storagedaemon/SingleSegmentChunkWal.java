package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32C;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-segment append-only host WAL ({@code GWAL}, {@code 0x4757414C}) with coalesced
 * {@code fdatasync}, unpreallocated segment rotation, and startup {@code CRC-32C} torn-tail
 * recovery ({@code goldleaf-ADR-043} §3, {@code STORAGE-04}, {@code STORAGE-05},
 * {@code STORAGE-07}, {@code S-002}, {@code S-004}).
 *
 * <p>Never preallocates segment files so CoW filesystems ({@code btrfs}, {@code zfs}) retain
 * {@code ~1.07x} OS write amplification. Triggers {@link FileChannel#force(boolean) force(false)}
 * strictly when pending bytes reach {@code flush-batch-kb} ({@code >= 256 KiB}, default
 * {@code 1 MiB}) or {@code replica-sync-interval-sec} ({@code 30 s}) elapses, or on explicit
 * checkpoint/close.</p>
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004
 */
public final class SingleSegmentChunkWal implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(SingleSegmentChunkWal.class);

    public static final int RECORD_MAGIC = LeafSubstrateFormat.MAGIC_GWAL; // 0x4757414C ("GWAL")
    public static final int RECORD_HEADER_BYTES = 52;
    public static final int MAX_WAL_PAYLOAD_BYTES = 8 * 1024 * 1024;
    public static final int NON_CHUNK_INDEX_SENTINEL = 0xFFFF;

    // Unified SUB-05 typed GWAL record kinds (SUBSTRATE-ICD-1.0, goldleaf-ADR-058)
    public static final byte KIND_LCA_DELTA = LeafSubstrateFormat.GWAL_KIND_LCA_DELTA;
    public static final byte KIND_LCP_EPOCH = LeafSubstrateFormat.GWAL_KIND_LCP_EPOCH;
    public static final byte KIND_LCAU_BATCH = LeafSubstrateFormat.GWAL_KIND_LCAU_BATCH;
    public static final byte KIND_LCTK_GOP = LeafSubstrateFormat.GWAL_KIND_LCTK_GOP;

    // Canonical storage categories persisted in worldcat-table.meta
    public static final String CAT_REGION_VOXEL = "region";
    public static final String CAT_BLOCK_ENTITIES = "block_entities";
    public static final String CAT_ENTITIES_POI = "entities";
    public static final String CAT_PLAYERDATA = "playerdata";
    public static final String CAT_AUDIT_BATCH = "audit";
    public static final String CAT_CLIP_GOP = "clips";

    private static final String CHECKPOINT_FILE = "wal-checkpoint.meta";
    private static final String WORLDCAT_FILE = "worldcat-table.meta";

    /** Decoded immutable {@code GWAL} record read back from disk ({@code SUB-05}). */
    public record WalRecord(
        long walSeq,
        long segmentId,
        long fileOffset,
        byte recordKind,
        String worldId,
        String storageCategory,
        int regionX,
        int regionZ,
        int chunkIndex,
        long contentHash64,
        byte[] payload
    ) {
        public WalRecord {
            if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
                throw new IllegalArgumentException("Invalid GWAL recordKind: 0x" + Integer.toHexString(recordKind & 0xFF));
            }
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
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
            if (!(obj instanceof WalRecord other)) {
                return false;
            }
            return this.walSeq == other.walSeq
                && this.segmentId == other.segmentId
                && this.fileOffset == other.fileOffset
                && this.recordKind == other.recordKind
                && this.regionX == other.regionX
                && this.regionZ == other.regionZ
                && this.chunkIndex == other.chunkIndex
                && this.contentHash64 == other.contentHash64
                && this.worldId.equals(other.worldId)
                && this.storageCategory.equals(other.storageCategory)
                && Arrays.equals(this.payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.walSeq, this.segmentId, this.fileOffset, this.recordKind, this.worldId,
                this.storageCategory, this.regionX, this.regionZ, this.chunkIndex, this.contentHash64
            );
            return 31 * result + Arrays.hashCode(this.payload);
        }

        @Override
        public String toString() {
            return "WalRecord[walSeq=" + this.walSeq
                + ", segmentId=" + this.segmentId
                + ", fileOffset=" + this.fileOffset
                + ", recordKind=" + this.recordKind
                + ", worldId=" + this.worldId
                + ", storageCategory=" + this.storageCategory
                + ", regionX=" + this.regionX
                + ", regionZ=" + this.regionZ
                + ", chunkIndex=" + this.chunkIndex
                + ", contentHash64=" + this.contentHash64
                + ", payload=" + Arrays.toString(this.payload) + "]";
        }
    }

    /** Infers the canonical {@code SUB-05} {@code recordKind} from storage category and payload magic. */
    public static byte inferRecordKind(final String storageCategory, final byte @Nullable [] payload) {
        if (CAT_AUDIT_BATCH.equals(storageCategory)) {
            return KIND_LCAU_BATCH;
        }
        if (CAT_CLIP_GOP.equals(storageCategory)) {
            return KIND_LCTK_GOP;
        }
        if (CAT_BLOCK_ENTITIES.equals(storageCategory)
            || CAT_ENTITIES_POI.equals(storageCategory)
            || CAT_PLAYERDATA.equals(storageCategory)) {
            return KIND_LCP_EPOCH;
        }
        if (payload != null && payload.length >= 4) {
            final int beMagic = ((payload[0] & 0xFF) << 24)
                | ((payload[1] & 0xFF) << 16)
                | ((payload[2] & 0xFF) << 8)
                | (payload[3] & 0xFF);
            if (beMagic == DaemonPitrArchiver.WAL_CHUNK_PAYLOAD_MAGIC
                || beMagic == DaemonPitrArchiver.WAL_LAYER_NBT_MAGIC) {
                return KIND_LCP_EPOCH;
            }
            if (beMagic == DaemonAuditArchiver.WAL_AUDIT_BATCH_MAGIC) {
                return KIND_LCAU_BATCH;
            }
            if (beMagic == DaemonClipGopStagingSink.WAL_CLIP_GOP_MAGIC) {
                return KIND_LCTK_GOP;
            }
        }
        return KIND_LCA_DELTA;
    }

    /** In-memory deduplicated pointer to the latest WAL entry for a {@code (region, chunkIndex)}. */
    public record LatestChunkPointer(long segmentId, long fileOffset, long walSeq, long contentHash64, int payloadLen) {
    }

    /** Canonical region key used by {@link RegionWalCompactor} and {@link LanStorageReplicationService}. */
    public record RegionKey(String worldId, String storageCategory, int regionX, int regionZ) {
        public RegionKey {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(storageCategory, "storageCategory");
        }
    }

    /** Startup recovery and operational metrics snapshot. */
    public record RecoveryReport(
        int segmentsScanned,
        long recordsRecovered,
        int truncatedTails,
        long lastWalSeq,
        long activeSegmentId
    ) {
    }

    private record WorldCatKey(String worldId, String storageCategory) {
    }

    private record RegionChunkKey(int worldCatId, int rx, int rz, int chunkIndex) {
    }

    private static final class SegmentSummary {
        final long segmentId;
        final Path path;
        long minWalSeq = Long.MAX_VALUE;
        long maxWalSeq = 0L;
        long sizeBytes = 0L;

        SegmentSummary(final long segmentId, final Path path) {
            this.segmentId = segmentId;
            this.path = path;
        }
    }

    private final Path walDir;
    private final StorageDaemonConfig.WalSection config;
    private final Object ioLock = new Object();

    private final Map<WorldCatKey, Integer> worldCatToId = new LinkedHashMap<>();
    private final Map<Integer, WorldCatKey> idToWorldCat = new LinkedHashMap<>();
    private final TreeMap<Long, SegmentSummary> segments = new TreeMap<>();
    private final Map<RegionChunkKey, LatestChunkPointer> latestChunkIndex = new LinkedHashMap<>();
    private final Map<RegionKey, Long> regionPendingBytes = new LinkedHashMap<>();
    private final AtomicLong fdatasyncCount = new AtomicLong(0L);
    private final AtomicLong totalLogicalBytesAppended = new AtomicLong(0L);
    private final AtomicLong[] appendedCountByKind = new AtomicLong[] {
        new AtomicLong(0L),
        new AtomicLong(0L),
        new AtomicLong(0L),
        new AtomicLong(0L),
        new AtomicLong(0L)
    };

    private long activeSegmentId = 1L;
    private @Nullable FileChannel activeChannel;
    private long activeSegmentOffset = 0L;
    private long lastWalSeq = 0L;
    private long lastCompactedSeq = 0L;
    private long pendingSyncBytes = 0L;
    private long lastSyncTimeMs = System.currentTimeMillis();
    private RecoveryReport recoveryReport;
    private boolean closed = false;

    private SingleSegmentChunkWal(final Path walDir, final StorageDaemonConfig.WalSection config) throws IOException {
        this.walDir = Objects.requireNonNull(walDir, "walDir");
        this.config = Objects.requireNonNull(config, "config");
        Files.createDirectories(this.walDir);
        synchronized (this.ioLock) {
            loadWorldCatTableLocked();
            loadCheckpointLocked();
            this.recoveryReport = recoverAndIndexSegmentsLocked();
            openActiveSegmentLocked(this.activeSegmentId);
        }
    }

    /** Opens or recovers the host single-segment WAL inside {@code <storageRoot>/wal/}. */
    public static SingleSegmentChunkWal open(
        final Path storageRoot,
        final StorageDaemonConfig.WalSection config
    ) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        return new SingleSegmentChunkWal(storageRoot.resolve("wal"), config);
    }

    public RecoveryReport recoveryReport() {
        return this.recoveryReport;
    }

    public long lastWalSeq() {
        synchronized (this.ioLock) {
            return this.lastWalSeq;
        }
    }

    public long activeSegmentId() {
        synchronized (this.ioLock) {
            return this.activeSegmentId;
        }
    }

    public long fdatasyncCount() {
        return this.fdatasyncCount.get();
    }

    public long totalLogicalBytesAppended() {
        return this.totalLogicalBytesAppended.get();
    }

    public int segmentCount() {
        synchronized (this.ioLock) {
            return this.segments.size();
        }
    }

    /** Returns the count of appended records for a {@code SUB-05} {@code recordKind} ({@code 0x01..0x04}). */
    public long appendedCountForKind(final byte recordKind) {
        if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
            throw new IllegalArgumentException("Invalid GWAL recordKind: 0x" + Integer.toHexString(recordKind & 0xFF));
        }
        return this.appendedCountByKind[recordKind].get();
    }

    /**
     * Appends one {@code GWAL} record, inferring its {@code SUB-05} {@code recordKind} from
     * {@code storageCategory} and payload magic.
     */
    public long append(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final int chunkIndex,
        final long contentHash64,
        final byte[] payload,
        final long nowMs
    ) throws IOException {
        return appendTyped(
            inferRecordKind(storageCategory, payload),
            worldId,
            storageCategory,
            regionX,
            regionZ,
            chunkIndex,
            contentHash64,
            payload,
            nowMs
        );
    }

    /**
     * Appends one explicitly typed {@code SUB-05} {@code GWAL} record ({@code 0x01 LCA_DELTA},
     * {@code 0x02 LCP_EPOCH}, {@code 0x03 LCAU_BATCH}, {@code 0x04 LCTK_GOP}) in Little-Endian
     * framing to the single sequential WAL segment ({@code SUBSTRATE-ICD-1.0}, {@code STORAGE-04}).
     */
    public long appendTyped(
        final byte recordKind,
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final int chunkIndex,
        final long contentHash64,
        final byte[] payload,
        final long nowMs
    ) throws IOException {
        if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
            throw new IllegalArgumentException(
                "Invalid GWAL recordKind (expected 0x01..0x04): 0x" + Integer.toHexString(recordKind & 0xFF)
            );
        }
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(storageCategory, "storageCategory");
        Objects.requireNonNull(payload, "payload");
        if (worldId.isBlank() || storageCategory.isBlank()) {
            throw new IllegalArgumentException("worldId and storageCategory must be non-blank");
        }
        if (chunkIndex < 0 || (chunkIndex > 1023 && chunkIndex != NON_CHUNK_INDEX_SENTINEL)) {
            throw new IllegalArgumentException("chunkIndex must be in [0, 1023] or 0xFFFF, got: " + chunkIndex);
        }
        if (payload.length < 1 || payload.length > MAX_WAL_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("WAL payloadLen out of [1, 8 MiB]: " + payload.length);
        }

        synchronized (this.ioLock) {
            ensureOpenLocked();
            final int recordBytes = RECORD_HEADER_BYTES + payload.length;
            if (this.activeSegmentOffset > 0L
                && this.activeSegmentOffset + recordBytes > this.config.segmentMaxBytes()) {
                rotateSegmentLocked(nowMs);
            }

            final int worldCatId = getOrRegisterWorldCatLocked(worldId, storageCategory);
            final long walSeq = ++this.lastWalSeq;
            final long regionKeyHash = hashRegionKey(worldId, storageCategory, regionX, regionZ);

            final ByteBuffer buf = ByteBuffer.allocate(recordBytes).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(RECORD_MAGIC);
            buf.put(recordKind);
            buf.put((byte) 0); // reserved flags
            buf.putShort((short) (worldCatId & 0xFFFF));
            buf.putLong(walSeq);
            buf.putLong(regionKeyHash);
            buf.putInt(regionX);
            buf.putInt(regionZ);
            buf.putShort((short) (chunkIndex & 0xFFFF));
            buf.putShort((short) 0); // reserved padding
            buf.putLong(contentHash64);
            buf.putInt(payload.length);

            final CRC32C crc = new CRC32C();
            crc.update(buf.array(), 0, RECORD_HEADER_BYTES - 4);
            crc.update(payload, 0, payload.length);
            buf.putInt((int) crc.getValue());
            buf.put(payload);
            buf.flip();

            final long writeOffset = this.activeSegmentOffset;
            writeFully(this.activeChannel, buf, writeOffset);
            this.activeSegmentOffset += recordBytes;
            this.pendingSyncBytes += recordBytes;
            this.totalLogicalBytesAppended.addAndGet(recordBytes);
            this.appendedCountByKind[recordKind].incrementAndGet();

            final SegmentSummary seg = this.segments.computeIfAbsent(
                this.activeSegmentId,
                id -> new SegmentSummary(id, segmentPath(id))
            );
            seg.minWalSeq = Math.min(seg.minWalSeq, walSeq);
            seg.maxWalSeq = Math.max(seg.maxWalSeq, walSeq);
            seg.sizeBytes = this.activeSegmentOffset;

            // Only KIND_LCA_DELTA feeds RegionWalCompactor's .lca deduplication index (SUB-05).
            if (recordKind == KIND_LCA_DELTA && chunkIndex != NON_CHUNK_INDEX_SENTINEL) {
                this.latestChunkIndex.put(
                    new RegionChunkKey(worldCatId, regionX, regionZ, chunkIndex),
                    new LatestChunkPointer(this.activeSegmentId, writeOffset, walSeq, contentHash64, payload.length)
                );
                final RegionKey rKey = new RegionKey(worldId, storageCategory, regionX, regionZ);
                this.regionPendingBytes.merge(rKey, (long) recordBytes, Long::sum);
            }

            final long syncIntervalMs = (long) this.config.replicaSyncIntervalSec() * 1_000L;
            if (this.pendingSyncBytes >= this.config.flushBatchBytes()
                || (nowMs - this.lastSyncTimeMs) >= syncIntervalMs) {
                forceDataLocked(nowMs);
            }
            return walSeq;
        }
    }

    /** Forces pending WAL bytes to disk via {@code fdatasync} if any unsynced bytes exist. */
    public void flushIfDirty(final long nowMs) throws IOException {
        synchronized (this.ioLock) {
            ensureOpenLocked();
            if (this.pendingSyncBytes > 0L) {
                forceDataLocked(nowMs);
            }
        }
    }

    /**
     * Reads up to {@code maxRecords} committed WAL records with {@code walSeq > afterWalSeq} in
     * strict monotonic {@code walSeq} order across retained segments.
     */
    public List<WalRecord> readRecordsAfter(final long afterWalSeq, final int maxRecords) throws IOException {
        return readRecordsAfterFiltered(afterWalSeq, (byte) 0, maxRecords);
    }

    /**
     * Reads up to {@code maxRecords} committed WAL records matching {@code recordKind} with
     * {@code walSeq > afterWalSeq} in strict monotonic {@code walSeq} order ({@code SUB-05}).
     */
    public List<WalRecord> readRecordsAfterByKind(
        final long afterWalSeq,
        final byte recordKind,
        final int maxRecords
    ) throws IOException {
        if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)) {
            throw new IllegalArgumentException(
                "Invalid GWAL recordKind (expected 0x01..0x04): 0x" + Integer.toHexString(recordKind & 0xFF)
            );
        }
        return readRecordsAfterFiltered(afterWalSeq, recordKind, maxRecords);
    }

    private List<WalRecord> readRecordsAfterFiltered(
        final long afterWalSeq,
        final byte requiredKindOrZero,
        final int maxRecords
    ) throws IOException {
        if (maxRecords < 1) {
            throw new IllegalArgumentException("maxRecords must be >= 1");
        }
        synchronized (this.ioLock) {
            ensureOpenLocked();
            final List<WalRecord> out = new ArrayList<>();
            for (final SegmentSummary seg : this.segments.values()) {
                if (seg.maxWalSeq <= afterWalSeq && seg.maxWalSeq > 0L) {
                    continue;
                }
                if (!Files.exists(seg.path)) {
                    continue;
                }
                try (FileChannel ch = FileChannel.open(seg.path, StandardOpenOption.READ)) {
                    final long fileLen = ch.size();
                    long pos = 0L;
                    final ByteBuffer hdr = ByteBuffer.allocate(RECORD_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
                    while (pos + RECORD_HEADER_BYTES <= fileLen && out.size() < maxRecords) {
                        hdr.clear();
                        if (readFully(ch, hdr, pos) < RECORD_HEADER_BYTES) {
                            break;
                        }
                        hdr.flip();
                        final int magic = hdr.getInt();
                        if (magic != RECORD_MAGIC) {
                            throw new IOException(
                                "Corrupt GWAL magic in " + seg.path + " at offset " + pos + " (S-004)"
                            );
                        }
                        final byte recordKind = hdr.get();
                        final byte flags = hdr.get();
                        final int wcId = hdr.getShort() & 0xFFFF;
                        final long seq = hdr.getLong();
                        hdr.getLong(); // regionKeyHash
                        final int rx = hdr.getInt();
                        final int rz = hdr.getInt();
                        final int chunkIdx = hdr.getShort() & 0xFFFF;
                        hdr.getShort(); // reserved
                        final long contentHash = hdr.getLong();
                        final int payloadLen = hdr.getInt();
                        final int expectedCrc = hdr.getInt();
                        if (!LeafSubstrateFormat.isValidGwalRecordKind(recordKind)
                            || flags != 0
                            || payloadLen < 1
                            || payloadLen > MAX_WAL_PAYLOAD_BYTES
                            || pos + RECORD_HEADER_BYTES + payloadLen > fileLen) {
                            throw new IOException(
                                "Corrupt or truncated GWAL record in " + seg.path + " at offset " + pos + " (S-004)"
                            );
                        }
                        if (seq <= afterWalSeq || (requiredKindOrZero != 0 && recordKind != requiredKindOrZero)) {
                            pos += RECORD_HEADER_BYTES + payloadLen;
                            continue;
                        }
                        final byte[] payload = new byte[payloadLen];
                        final ByteBuffer pBuf = ByteBuffer.wrap(payload);
                        if (readFully(ch, pBuf, pos + RECORD_HEADER_BYTES) < payloadLen) {
                            throw new IOException("Short read on GWAL payload at " + pos);
                        }
                        final CRC32C crc = new CRC32C();
                        crc.update(hdr.array(), 0, RECORD_HEADER_BYTES - 4);
                        crc.update(payload, 0, payload.length);
                        if ((int) crc.getValue() != expectedCrc) {
                            throw new IOException(
                                "GWAL CRC-32C mismatch in " + seg.path + " seq=" + seq + " (S-004)"
                            );
                        }
                        final WorldCatKey wc = this.idToWorldCat.get(wcId);
                        if (wc == null) {
                            throw new IOException("Unknown GWAL worldCatId=" + wcId + " (S-004)");
                        }
                        out.add(new WalRecord(
                            seq,
                            seg.segmentId,
                            pos,
                            recordKind,
                            wc.worldId(),
                            wc.storageCategory(),
                            rx,
                            rz,
                            chunkIdx,
                            contentHash,
                            payload
                        ));
                        pos += RECORD_HEADER_BYTES + payloadLen;
                    }
                }
                if (out.size() >= maxRecords) {
                    break;
                }
            }
            return out;
        }
    }

    /** Returns the latest deduplicated WAL pointer for a chunk, or {@code null} if not present. */
    public @Nullable LatestChunkPointer latestChunkPointer(
        final String worldId,
        final String storageCategory,
        final int rx,
        final int rz,
        final int chunkIndex
    ) {
        synchronized (this.ioLock) {
            final Integer wcId = this.worldCatToId.get(new WorldCatKey(worldId, storageCategory));
            if (wcId == null) {
                return null;
            }
            return this.latestChunkIndex.get(new RegionChunkKey(wcId, rx, rz, chunkIndex));
        }
    }

    /**
     * Returns a snapshot of all latest deduplicated chunk pointers currently indexed in the WAL
     * for {@code (worldId, storageCategory, rx, rz)} with {@code walSeq > afterWalSeq}.
     */
    public Map<Integer, LatestChunkPointer> latestChunksForRegion(
        final String worldId,
        final String storageCategory,
        final int rx,
        final int rz,
        final long afterWalSeq
    ) {
        synchronized (this.ioLock) {
            final Integer wcId = this.worldCatToId.get(new WorldCatKey(worldId, storageCategory));
            if (wcId == null) {
                return Map.of();
            }
            final Map<Integer, LatestChunkPointer> out = new LinkedHashMap<>();
            for (final Map.Entry<RegionChunkKey, LatestChunkPointer> entry : this.latestChunkIndex.entrySet()) {
                final RegionChunkKey k = entry.getKey();
                final LatestChunkPointer ptr = entry.getValue();
                if (k.worldCatId() == wcId && k.rx() == rx && k.rz() == rz && ptr.walSeq() > afterWalSeq) {
                    out.put(k.chunkIndex(), ptr);
                }
            }
            return out;
        }
    }

    /**
     * Reads and CRC-32C-verifies the exact WAL payload referenced by {@code pointer} fail-closed
     * ({@code S-004}).
     */
    public byte[] readPayloadAt(final LatestChunkPointer pointer) throws IOException {
        Objects.requireNonNull(pointer, "pointer");
        synchronized (this.ioLock) {
            ensureOpenLocked();
            final SegmentSummary seg = this.segments.get(pointer.segmentId());
            if (seg == null || !Files.exists(seg.path)) {
                throw new IOException(
                    "GWAL segment " + pointer.segmentId() + " missing for seq=" + pointer.walSeq() + " (S-004)"
                );
            }
            try (FileChannel ch = FileChannel.open(seg.path, StandardOpenOption.READ)) {
                final ByteBuffer hdr = ByteBuffer.allocate(RECORD_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
                if (readFully(ch, hdr, pointer.fileOffset()) < RECORD_HEADER_BYTES) {
                    throw new IOException("Truncated GWAL header at offset " + pointer.fileOffset() + " (S-004)");
                }
                hdr.flip();
                final int magic = hdr.getInt();
                final byte recordKind = hdr.get();
                final byte flags = hdr.get();
                hdr.getShort(); // worldCatId
                final long seq = hdr.getLong();
                hdr.getLong(); // regionKeyHash
                hdr.getInt(); // rx
                hdr.getInt(); // rz
                hdr.getShort(); // chunkIdx
                hdr.getShort(); // reserved
                hdr.getLong(); // contentHash
                final int payloadLen = hdr.getInt();
                final int expectedCrc = hdr.getInt();
                if (magic != RECORD_MAGIC
                    || !LeafSubstrateFormat.isValidGwalRecordKind(recordKind)
                    || flags != 0
                    || seq != pointer.walSeq()
                    || payloadLen < 1 || payloadLen > MAX_WAL_PAYLOAD_BYTES) {
                    throw new IOException(
                        "Corrupt GWAL record header at seg=" + pointer.segmentId()
                            + " offset=" + pointer.fileOffset() + " (S-004)"
                    );
                }
                final byte[] payload = new byte[payloadLen];
                if (readFully(ch, ByteBuffer.wrap(payload), pointer.fileOffset() + RECORD_HEADER_BYTES) < payloadLen) {
                    throw new IOException("Short read on GWAL payload at seq=" + seq + " (S-004)");
                }
                final CRC32C crc = new CRC32C();
                crc.update(hdr.array(), 0, RECORD_HEADER_BYTES - 4);
                crc.update(payload, 0, payload.length);
                if ((int) crc.getValue() != expectedCrc) {
                    throw new IOException("GWAL CRC-32C mismatch at seq=" + seq + " (S-004)");
                }
                return payload;
            }
        }
    }

    /** Returns uncompacted pending WAL bytes currently accumulated for {@code regionKey}. */
    public long pendingBytesForRegion(final RegionKey regionKey) {
        Objects.requireNonNull(regionKey, "regionKey");
        synchronized (this.ioLock) {
            return this.regionPendingBytes.getOrDefault(regionKey, 0L);
        }
    }

    /** Returns all regions whose uncompacted WAL bytes meet or exceed {@code thresholdBytes}. */
    public List<RegionKey> regionsMeetingPendingBytes(final long thresholdBytes) {
        synchronized (this.ioLock) {
            final List<RegionKey> out = new ArrayList<>();
            for (final Map.Entry<RegionKey, Long> entry : this.regionPendingBytes.entrySet()) {
                if (entry.getValue() >= thresholdBytes) {
                    out.add(entry.getKey());
                }
            }
            return out;
        }
    }

    /**
     * Returns regions whose uncompacted chunk pointers reside in rotated segments older than the
     * newest {@code maxRetainedSegments} rotated segments ({@code STORAGE-05} WAL disk cap).
     */
    public List<RegionKey> regionsPinningExcessSegments(final int maxRetainedSegments) {
        synchronized (this.ioLock) {
            final List<Long> rotated = new ArrayList<>();
            for (final long segId : this.segments.keySet()) {
                if (segId != this.activeSegmentId) {
                    rotated.add(segId);
                }
            }
            if (rotated.size() <= maxRetainedSegments) {
                return List.of();
            }
            final int excessCount = rotated.size() - maxRetainedSegments;
            final long cutoffSegId = rotated.get(excessCount - 1);
            final Map<RegionKey, Boolean> pinned = new LinkedHashMap<>();
            for (final Map.Entry<RegionChunkKey, LatestChunkPointer> entry : this.latestChunkIndex.entrySet()) {
                if (entry.getValue().segmentId() <= cutoffSegId) {
                    final RegionChunkKey k = entry.getKey();
                    final WorldCatKey wc = this.idToWorldCat.get(k.worldCatId());
                    if (wc != null) {
                        final RegionKey rKey = new RegionKey(wc.worldId(), wc.storageCategory(), k.rx(), k.rz());
                        if (this.regionPendingBytes.getOrDefault(rKey, 0L) > 0L) {
                            pinned.put(rKey, Boolean.TRUE);
                        }
                    }
                }
            }
            return new ArrayList<>(pinned.keySet());
        }
    }

    /**
     * Clears pending compaction tracking and obsolete chunk pointers {@code <= compactedUpToWalSeq}
     * for {@code regionKey} after deduplicated {@code .lca} compaction succeeds.
     */
    public void markRegionCompacted(final RegionKey regionKey, final long compactedUpToWalSeq) {
        Objects.requireNonNull(regionKey, "regionKey");
        synchronized (this.ioLock) {
            final Integer wcId = this.worldCatToId.get(
                new WorldCatKey(regionKey.worldId(), regionKey.storageCategory())
            );
            long remainingBytes = 0L;
            if (wcId != null) {
                final var it = this.latestChunkIndex.entrySet().iterator();
                while (it.hasNext()) {
                    final Map.Entry<RegionChunkKey, LatestChunkPointer> entry = it.next();
                    final RegionChunkKey k = entry.getKey();
                    if (k.worldCatId() == wcId && k.rx() == regionKey.regionX() && k.rz() == regionKey.regionZ()) {
                        if (entry.getValue().walSeq() <= compactedUpToWalSeq) {
                            it.remove();
                        } else {
                            remainingBytes += RECORD_HEADER_BYTES + entry.getValue().payloadLen();
                        }
                    }
                }
            }
            if (remainingBytes > 0L) {
                this.regionPendingBytes.put(regionKey, remainingBytes);
            } else {
                this.regionPendingBytes.remove(regionKey);
            }
        }
    }

    /** Returns the minimum uncompacted {@code walSeq - 1} across all regions, or {@link #lastWalSeq()} if clean. */
    public long safeCompactionCursorSeq() {
        synchronized (this.ioLock) {
            long minPendingSeq = Long.MAX_VALUE;
            for (final Map.Entry<RegionChunkKey, LatestChunkPointer> entry : this.latestChunkIndex.entrySet()) {
                final WorldCatKey wc = this.idToWorldCat.get(entry.getKey().worldCatId());
                if (wc == null) {
                    continue;
                }
                final RegionKey rKey = new RegionKey(
                    wc.worldId(), wc.storageCategory(), entry.getKey().rx(), entry.getKey().rz()
                );
                if (this.regionPendingBytes.getOrDefault(rKey, 0L) > 0L) {
                    minPendingSeq = Math.min(minPendingSeq, entry.getValue().walSeq());
                }
            }
            return minPendingSeq == Long.MAX_VALUE ? this.lastWalSeq : Math.max(0L, minPendingSeq - 1L);
        }
    }

    /** Returns total on-disk bytes across all currently retained WAL segments. */
    public long totalWalDiskBytes() {
        synchronized (this.ioLock) {
            long total = 0L;
            for (final SegmentSummary seg : this.segments.values()) {
                total += seg.sizeBytes;
            }
            return total;
        }
    }

    /**
     * Unlinks rotated segments whose {@code maxWalSeq <= safeReclaimWalSeq} so archiver cursors
     * never lose unarchived history while keeping WAL disk usage bounded ({@code STORAGE-05}).
     */
    public int reclaimSegmentsUpTo(final long safeReclaimWalSeq) throws IOException {
        synchronized (this.ioLock) {
            ensureOpenLocked();
            if (safeReclaimWalSeq > this.lastCompactedSeq) {
                this.lastCompactedSeq = safeReclaimWalSeq;
                writeCheckpointLocked();
            }
            final List<Long> toRemove = new ArrayList<>();
            for (final SegmentSummary seg : this.segments.values()) {
                if (seg.segmentId == this.activeSegmentId) {
                    continue;
                }
                if (seg.maxWalSeq > 0L && seg.maxWalSeq <= safeReclaimWalSeq) {
                    toRemove.add(seg.segmentId);
                }
            }
            int removed = 0;
            for (final long id : toRemove) {
                final SegmentSummary seg = this.segments.remove(id);
                if (seg != null && Files.deleteIfExists(seg.path)) {
                    removed++;
                }
            }
            if (removed > 0) {
                this.latestChunkIndex.values().removeIf(ptr -> ptr.walSeq() <= safeReclaimWalSeq);
            }
            return removed;
        }
    }

    public List<Long> segmentIds() {
        synchronized (this.ioLock) {
            return List.copyOf(this.segments.keySet());
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (this.ioLock) {
            if (this.closed) {
                return;
            }
            this.closed = true;
            IOException firstError = null;
            if (this.activeChannel != null) {
                try {
                    if (this.pendingSyncBytes > 0L) {
                        forceDataLocked(System.currentTimeMillis());
                    }
                    writeCheckpointLocked();
                } catch (final IOException ex) {
                    firstError = ex;
                } finally {
                    try {
                        this.activeChannel.close();
                    } catch (final IOException ex) {
                        if (firstError != null) {
                            firstError.addSuppressed(ex);
                        } else {
                            firstError = ex;
                        }
                    }
                    this.activeChannel = null;
                }
            }
            if (firstError != null) {
                throw firstError;
            }
        }
    }

    private void ensureOpenLocked() throws IOException {
        if (this.closed) {
            throw new IOException("SingleSegmentChunkWal is closed");
        }
    }

    private void forceDataLocked(final long nowMs) throws IOException {
        if (this.activeChannel != null) {
            this.activeChannel.force(false);
            this.fdatasyncCount.incrementAndGet();
        }
        this.pendingSyncBytes = 0L;
        this.lastSyncTimeMs = nowMs;
        writeCheckpointLocked();
    }

    private void rotateSegmentLocked(final long nowMs) throws IOException {
        if (this.activeChannel != null) {
            if (this.pendingSyncBytes > 0L) {
                forceDataLocked(nowMs);
            }
            this.activeChannel.close();
            this.activeChannel = null;
        }
        this.activeSegmentId++;
        openActiveSegmentLocked(this.activeSegmentId);
        writeCheckpointLocked();
    }

    private void openActiveSegmentLocked(final long segId) throws IOException {
        final Path segPath = segmentPath(segId);
        // Never preallocate segment files (STORAGE-04, ADR-043 E3-A btrfs WAF guard).
        final FileChannel ch = FileChannel.open(
            segPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        );
        try {
            final long offset = ch.size();
            this.activeChannel = ch;
            this.activeSegmentOffset = offset;
            this.activeSegmentId = segId;
            this.segments.computeIfAbsent(segId, id -> new SegmentSummary(id, segPath)).sizeBytes = offset;
        } catch (final IOException | RuntimeException ex) {
            try {
                ch.close();
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    private RecoveryReport recoverAndIndexSegmentsLocked() throws IOException {
        final List<Long> foundIds = new ArrayList<>();
        try (var stream = Files.list(this.walDir)) {
            stream.forEach(p -> {
                final String name = p.getFileName().toString();
                if (name.startsWith("seg-") && name.endsWith(".wal")) {
                    try {
                        foundIds.add(Long.parseLong(name.substring(4, name.length() - 4)));
                    } catch (final NumberFormatException ex) {
                        LOGGER.warn("[GoldLeaf-WAL S-004] Skipping non-numeric WAL filename '{}': {}", name, ex.getMessage());
                    }
                }
            });
        }
        Collections.sort(foundIds);
        if (foundIds.isEmpty()) {
            this.activeSegmentId = Math.max(1L, this.activeSegmentId);
            return new RecoveryReport(0, 0L, 0, 0L, this.activeSegmentId);
        }

        long recovered = 0L;
        int truncatedTails = 0;
        for (final long segId : foundIds) {
            final Path path = segmentPath(segId);
            final SegmentSummary summary = new SegmentSummary(segId, path);
            try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                final long fileSize = ch.size();
                long pos = 0L;
                final ByteBuffer hdr = ByteBuffer.allocate(RECORD_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
                boolean torn = false;
                while (pos < fileSize) {
                    if (pos + RECORD_HEADER_BYTES > fileSize) {
                        torn = true;
                        break;
                    }
                    hdr.clear();
                    if (readFully(ch, hdr, pos) < RECORD_HEADER_BYTES) {
                        torn = true;
                        break;
                    }
                    hdr.flip();
                    final int magic = hdr.getInt();
                    final byte recordKind = hdr.get();
                    final byte flags = hdr.get();
                    final int wcId = hdr.getShort() & 0xFFFF;
                    final long seq = hdr.getLong();
                    hdr.getLong(); // regionKeyHash
                    final int rx = hdr.getInt();
                    final int rz = hdr.getInt();
                    final int chunkIdx = hdr.getShort() & 0xFFFF;
                    hdr.getShort(); // reserved
                    final long contentHash = hdr.getLong();
                    final int payloadLen = hdr.getInt();
                    final int expectedCrc = hdr.getInt();
                    if (magic != RECORD_MAGIC
                        || !LeafSubstrateFormat.isValidGwalRecordKind(recordKind)
                        || flags != 0
                        || seq <= 0L
                        || payloadLen < 1
                        || payloadLen > MAX_WAL_PAYLOAD_BYTES
                        || pos + RECORD_HEADER_BYTES + payloadLen > fileSize) {
                        torn = true;
                        break;
                    }
                    final byte[] payload = new byte[payloadLen];
                    if (readFully(ch, ByteBuffer.wrap(payload), pos + RECORD_HEADER_BYTES) < payloadLen) {
                        torn = true;
                        break;
                    }
                    final CRC32C crc = new CRC32C();
                    crc.update(hdr.array(), 0, RECORD_HEADER_BYTES - 4);
                    crc.update(payload, 0, payload.length);
                    if ((int) crc.getValue() != expectedCrc) {
                        torn = true;
                        break;
                    }
                    summary.minWalSeq = Math.min(summary.minWalSeq, seq);
                    summary.maxWalSeq = Math.max(summary.maxWalSeq, seq);
                    if (seq > this.lastWalSeq) {
                        this.lastWalSeq = seq;
                    }
                    this.appendedCountByKind[recordKind].incrementAndGet();
                    if (recordKind == KIND_LCA_DELTA && chunkIdx != NON_CHUNK_INDEX_SENTINEL) {
                        final RegionChunkKey key = new RegionChunkKey(wcId, rx, rz, chunkIdx);
                        final LatestChunkPointer prev = this.latestChunkIndex.get(key);
                        if (prev == null || seq > prev.walSeq()) {
                            this.latestChunkIndex.put(
                                key,
                                new LatestChunkPointer(segId, pos, seq, contentHash, payloadLen)
                            );
                        }
                        if (seq > this.lastCompactedSeq) {
                            final WorldCatKey wc = this.idToWorldCat.get(wcId);
                            if (wc != null) {
                                final RegionKey rKey = new RegionKey(wc.worldId(), wc.storageCategory(), rx, rz);
                                this.regionPendingBytes.merge(
                                    rKey,
                                    (long) (RECORD_HEADER_BYTES + payloadLen),
                                    Long::sum
                                );
                            }
                        }
                    }
                    pos += RECORD_HEADER_BYTES + payloadLen;
                    recovered++;
                }
                if (torn) {
                    LOGGER.warn(
                        "[GoldLeaf-WAL STORAGE-07 S-004] Truncating torn GWAL tail in {} from {} -> {} bytes",
                        path.getFileName(),
                        fileSize,
                        pos
                    );
                    ch.truncate(pos);
                    ch.force(true);
                    truncatedTails++;
                }
                summary.sizeBytes = pos;
            }
            this.segments.put(segId, summary);
        }
        this.activeSegmentId = foundIds.get(foundIds.size() - 1);
        return new RecoveryReport(foundIds.size(), recovered, truncatedTails, this.lastWalSeq, this.activeSegmentId);
    }

    private int getOrRegisterWorldCatLocked(final String worldId, final String storageCategory) throws IOException {
        final WorldCatKey key = new WorldCatKey(worldId, storageCategory);
        final Integer existing = this.worldCatToId.get(key);
        if (existing != null) {
            return existing;
        }
        final int nextId = this.worldCatToId.size() + 1;
        if (nextId > 65_535) {
            throw new IOException("GWAL worldCatId table exhausted (> 65535)");
        }
        this.worldCatToId.put(key, nextId);
        this.idToWorldCat.put(nextId, key);
        writeWorldCatTableLocked();
        return nextId;
    }

    private void loadWorldCatTableLocked() throws IOException {
        final Path path = this.walDir.resolve(WORLDCAT_FILE);
        if (!Files.exists(path)) {
            return;
        }
        final byte[] raw = Files.readAllBytes(path);
        if (raw.length < 8) {
            throw new IOException("Truncated GWAL worldcat-table.meta (S-004)");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            final int expectedCrc = in.readInt();
            final byte[] body = Arrays.copyOfRange(raw, 4, raw.length);
            if (LcpArchiveFormat.crc32c(body, 0, body.length) != expectedCrc) {
                throw new IOException("CRC-32C mismatch in GWAL worldcat-table.meta (S-004)");
            }
            final int count = in.readInt();
            for (int i = 0; i < count; i++) {
                final int id = in.readUnsignedShort();
                final String w = in.readUTF();
                final String c = in.readUTF();
                final WorldCatKey k = new WorldCatKey(w, c);
                this.worldCatToId.put(k, id);
                this.idToWorldCat.put(id, k);
            }
        }
    }

    private void writeWorldCatTableLocked() throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(body)) {
            out.writeInt(this.idToWorldCat.size());
            for (final Map.Entry<Integer, WorldCatKey> e : this.idToWorldCat.entrySet()) {
                out.writeShort(e.getKey());
                out.writeUTF(e.getValue().worldId());
                out.writeUTF(e.getValue().storageCategory());
            }
        }
        final byte[] bodyBytes = body.toByteArray();
        final ByteArrayOutputStream full = new ByteArrayOutputStream(4 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(full)) {
            out.writeInt(LcpArchiveFormat.crc32c(bodyBytes, 0, bodyBytes.length));
            out.write(bodyBytes);
        }
        LcpArchiveFormat.writeAtomicFile(this.walDir.resolve(WORLDCAT_FILE), full.toByteArray());
    }

    private void loadCheckpointLocked() throws IOException {
        final Path path = this.walDir.resolve(CHECKPOINT_FILE);
        if (!Files.exists(path)) {
            return;
        }
        final byte[] raw = Files.readAllBytes(path);
        if (raw.length != 20) {
            throw new IOException("Corrupt GWAL wal-checkpoint.meta length: " + raw.length);
        }
        final ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        final long compacted = buf.getLong();
        final long activeSeg = buf.getLong();
        final int expectedCrc = buf.getInt();
        if (LcpArchiveFormat.crc32c(raw, 0, 16) != expectedCrc) {
            throw new IOException("CRC-32C mismatch in GWAL wal-checkpoint.meta (S-004)");
        }
        this.lastCompactedSeq = compacted;
        this.activeSegmentId = Math.max(1L, activeSeg);
    }

    private void writeCheckpointLocked() throws IOException {
        final ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
        buf.putLong(this.lastCompactedSeq);
        buf.putLong(this.activeSegmentId);
        buf.putInt(LcpArchiveFormat.crc32c(buf.array(), 0, 16));
        LcpArchiveFormat.writeAtomicFile(this.walDir.resolve(CHECKPOINT_FILE), buf.array());
    }

    private Path segmentPath(final long segId) {
        return this.walDir.resolve(String.format("seg-%08d.wal", segId));
    }

    private static long hashRegionKey(
        final String worldId,
        final String storageCategory,
        final int rx,
        final int rz
    ) {
        long h = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < worldId.length(); i++) {
            h = splitMix64(h ^ worldId.charAt(i));
        }
        for (int i = 0; i < storageCategory.length(); i++) {
            h = splitMix64(h ^ ((long) storageCategory.charAt(i) << 16));
        }
        h = splitMix64(h ^ (((long) rx << 32) | (rz & 0xFFFFFFFFL)));
        return h;
    }

    private static long splitMix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static void writeFully(final FileChannel ch, final ByteBuffer src, final long startOffset)
        throws IOException {
        long pos = startOffset;
        while (src.hasRemaining()) {
            final int n = ch.write(src, pos);
            if (n <= 0) {
                throw new IOException("Zero-byte write to GWAL channel at offset " + pos);
            }
            pos += n;
        }
    }

    private static int readFully(final FileChannel ch, final ByteBuffer dst, final long startOffset)
        throws IOException {
        long pos = startOffset;
        int total = 0;
        while (dst.hasRemaining()) {
            final int n = ch.read(dst, pos);
            if (n < 0) {
                break;
            }
            pos += n;
            total += n;
        }
        return total;
    }
}
