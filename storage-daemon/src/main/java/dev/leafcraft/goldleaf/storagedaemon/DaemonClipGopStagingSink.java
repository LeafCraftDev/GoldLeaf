package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Clustered {@code S_storage} durable staging sink for {@code SUB-05} {@code GWAL}
 * {@code 0x04 LCTK_GOP} kinematic clip GOP fragments running under {@link StorageDaemonLock}
 * ({@code goldleaf-ADR-058} {@code SUB-05}, {@code goldleaf-ADR-057}, {@code S-002}, {@code S-004}).
 *
 * <p>Consumes committed {@link SingleSegmentChunkWal#KIND_LCTK_GOP} records from the unified
 * sequential {@code GWAL} write barrier, enforces per-region monotonic {@code leaseEpoch} fencing,
 * persists {@code CRC-32C}-verified GOP fragments atomically under
 * {@code <storage-root>/history/clips/staging/<clipId>/gop-<idx>.lcgp}, and maintains an atomic
 * {@code clip-wal-cursor.meta} so WAL segment reclamation never drops unarchived clip GOPs.</p>
 *
 * @governedBy goldleaf-ADR-058, goldleaf-ADR-057, goldleaf-ADR-043
 * @trace REQ-GL-SHARD-008, S-002, S-004
 */
public final class DaemonClipGopStagingSink implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(DaemonClipGopStagingSink.class);

    public static final int WAL_CLIP_GOP_MAGIC = LeafSubstrateFormat.MAGIC_LCGP; // 0x4C434750 ("LCGP")
    public static final int MAX_GOP_FRAGMENT_BYTES = 4 * 1024 * 1024;
    private static final String CURSOR_FILE = "clip-wal-cursor.meta";

    /** Result of polling {@link SingleSegmentChunkWal} for {@code 0x04 LCTK_GOP} fragments. */
    public record ClipIngestCycleReport(
        int walRecordsScanned,
        int gopsStaged,
        int staleLeaseRejected,
        long lastArchivedWalSeq
    ) {
    }

    /** Decoded staged GOP fragment read back from disk with {@code CRC-32C} verification. */
    public record StagedGopFragment(
        UUID clipId,
        int gopIndex,
        String originNodeId,
        long leaseEpoch,
        long startTick,
        long endTick,
        byte[] gopPayload
    ) {
        public StagedGopFragment {
            Objects.requireNonNull(clipId, "clipId");
            Objects.requireNonNull(originNodeId, "originNodeId");
            gopPayload = gopPayload != null ? Arrays.copyOf(gopPayload, gopPayload.length) : new byte[0];
        }

        @Override
        public byte[] gopPayload() {
            return Arrays.copyOf(this.gopPayload, this.gopPayload.length);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof StagedGopFragment other)) {
                return false;
            }
            return this.gopIndex == other.gopIndex
                && this.leaseEpoch == other.leaseEpoch
                && this.startTick == other.startTick
                && this.endTick == other.endTick
                && this.clipId.equals(other.clipId)
                && this.originNodeId.equals(other.originNodeId)
                && Arrays.equals(this.gopPayload, other.gopPayload);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.clipId, this.gopIndex, this.originNodeId, this.leaseEpoch, this.startTick, this.endTick
            );
            return 31 * result + Arrays.hashCode(this.gopPayload);
        }

        @Override
        public String toString() {
            return "StagedGopFragment[clipId=" + this.clipId
                + ", gopIndex=" + this.gopIndex
                + ", originNodeId=" + this.originNodeId
                + ", leaseEpoch=" + this.leaseEpoch
                + ", startTick=" + this.startTick
                + ", endTick=" + this.endTick
                + ", gopPayload=" + Arrays.toString(this.gopPayload) + "]";
        }
    }

    private record RegionKey(String worldId, int rx, int rz) {
    }

    private final SingleSegmentChunkWal wal;
    private final Path stagingRoot;
    private final Path cursorPath;
    private final Object lock = new Object();

    private final Map<RegionKey, Long> regionLeaseWatermarks = new LinkedHashMap<>();
    private final AtomicLong totalGopsStaged = new AtomicLong(0L);
    private final AtomicLong staleLeaseRejectedTotal = new AtomicLong(0L);
    private long lastArchivedWalSeq = 0L;
    private boolean closed = false;

    public DaemonClipGopStagingSink(
        final StorageDaemonConfig daemonConfig,
        final StorageDaemonLock daemonLock,
        final SingleSegmentChunkWal wal
    ) throws IOException {
        Objects.requireNonNull(daemonConfig, "daemonConfig");
        Objects.requireNonNull(daemonLock, "daemonLock");
        Objects.requireNonNull(wal, "wal");
        if (!daemonLock.isHeld()) {
            throw new IllegalStateException(
                "StorageDaemonLock must be held before opening DaemonClipGopStagingSink (SUB-05)"
            );
        }
        this.wal = wal;
        this.stagingRoot = daemonConfig.resolvedStorageRoot().resolve("history").resolve("clips").resolve("staging");
        Files.createDirectories(this.stagingRoot);
        this.cursorPath = this.stagingRoot.resolve(CURSOR_FILE);
        loadCursorLocked();
    }

    /** Encodes a {@code 0x04 LCTK_GOP} payload envelope for unified {@code GWAL} ingestion. */
    public static byte[] encodeWalClipGopPayload(
        final UUID clipId,
        final int gopIndex,
        final String originNodeId,
        final long leaseEpoch,
        final long startTick,
        final long endTick,
        final byte[] gopPayload
    ) throws IOException {
        Objects.requireNonNull(clipId, "clipId");
        Objects.requireNonNull(originNodeId, "originNodeId");
        Objects.requireNonNull(gopPayload, "gopPayload");
        if (gopIndex < 0) {
            throw new IllegalArgumentException("gopIndex must be >= 0, got: " + gopIndex);
        }
        if (leaseEpoch <= 0L) {
            throw new IllegalArgumentException("leaseEpoch must be > 0, got: " + leaseEpoch);
        }
        if (gopPayload.length == 0 || gopPayload.length > MAX_GOP_FRAGMENT_BYTES) {
            throw new IllegalArgumentException("gopPayload length out of [1, 4 MiB]: " + gopPayload.length);
        }
        if (LeafSubstrateFormat.containsForbiddenSolidStreamMagic(gopPayload, 0, gopPayload.length)) {
            throw new IllegalArgumentException("Forbidden solid-stream magic in LCTK GOP payload (SUB-01, LCTK-01)");
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + gopPayload.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeInt(WAL_CLIP_GOP_MAGIC);
            out.writeLong(clipId.getMostSignificantBits());
            out.writeLong(clipId.getLeastSignificantBits());
            out.writeInt(gopIndex);
            out.writeUTF(originNodeId);
            out.writeLong(leaseEpoch);
            out.writeLong(startTick);
            out.writeLong(endTick);
            out.writeInt(gopPayload.length);
            out.write(gopPayload);
        }
        return buf.toByteArray();
    }

    /**
     * Drains newly committed {@code GWAL} records, staging {@code 0x04 LCTK_GOP} payloads atomically
     * and advancing {@code clip-wal-cursor.meta} across all scanned sequences so non-clip traffic
     * never blocks WAL reclamation ({@code SUB-05}).
     */
    public ClipIngestCycleReport archivePendingFromWal(final int maxWalRecords) throws IOException {
        synchronized (this.lock) {
            ensureOpenLocked();
            final List<SingleSegmentChunkWal.WalRecord> records =
                this.wal.readRecordsAfter(this.lastArchivedWalSeq, maxWalRecords);
            if (records.isEmpty()) {
                return new ClipIngestCycleReport(0, 0, 0, this.lastArchivedWalSeq);
            }

            int staged = 0;
            int staleRejected = 0;
            long maxSeqSeen = this.lastArchivedWalSeq;
            for (final SingleSegmentChunkWal.WalRecord rec : records) {
                maxSeqSeen = Math.max(maxSeqSeen, rec.walSeq());
                if (rec.recordKind() != SingleSegmentChunkWal.KIND_LCTK_GOP) {
                    continue;
                }
                final StagedGopFragment frag = decodeWalClipGopPayload(rec.payload());
                final RegionKey rk = new RegionKey(rec.worldId(), rec.regionX(), rec.regionZ());
                final Long prevLease = this.regionLeaseWatermarks.get(rk);
                if (prevLease != null && frag.leaseEpoch() < prevLease) {
                    staleRejected++;
                    this.staleLeaseRejectedTotal.incrementAndGet();
                    LOGGER.warn(
                        "[GoldLeaf-ClipSink S-004] Rejected stale LCTK GOP for clip={} gop={} (lease {} < active {})",
                        frag.clipId(), frag.gopIndex(), frag.leaseEpoch(), prevLease
                    );
                    continue;
                }
                this.regionLeaseWatermarks.put(rk, frag.leaseEpoch());
                persistFragmentLocked(frag, rec.payload());
                staged++;
                this.totalGopsStaged.incrementAndGet();
            }

            this.lastArchivedWalSeq = maxSeqSeen;
            writeCursorLocked();
            return new ClipIngestCycleReport(records.size(), staged, staleRejected, this.lastArchivedWalSeq);
        }
    }

    /** Reads and {@code CRC-32C}-verifies a staged GOP fragment from disk, or returns {@code null} if absent. */
    public @Nullable StagedGopFragment readStagedGop(final UUID clipId, final int gopIndex) throws IOException {
        Objects.requireNonNull(clipId, "clipId");
        synchronized (this.lock) {
            ensureOpenLocked();
            final Path path = fragmentPath(clipId, gopIndex);
            if (!Files.exists(path)) {
                return null;
            }
            final byte[] raw = Files.readAllBytes(path);
            if (raw.length < 8) {
                throw new IOException("Truncated staged LCTK GOP file: " + path + " (S-004)");
            }
            final ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            final int expectedCrc = bb.getInt(raw.length - 4);
            final int actualCrc = LeafSubstrateFormat.crc32c(raw, 0, raw.length - 4);
            if (actualCrc != expectedCrc) {
                throw new IOException("CRC-32C mismatch on staged LCTK GOP file: " + path + " (S-004)");
            }
            return decodeWalClipGopPayload(Arrays.copyOf(raw, raw.length - 4));
        }
    }

    public long lastArchivedWalSeq() {
        synchronized (this.lock) {
            return this.lastArchivedWalSeq;
        }
    }

    public long totalGopsStaged() {
        return this.totalGopsStaged.get();
    }

    public long staleLeaseRejectedTotal() {
        return this.staleLeaseRejectedTotal.get();
    }

    @Override
    public void close() throws IOException {
        synchronized (this.lock) {
            if (this.closed) {
                return;
            }
            this.closed = true;
            writeCursorLocked();
        }
    }

    private void ensureOpenLocked() throws IOException {
        if (this.closed) {
            throw new IOException("DaemonClipGopStagingSink is closed");
        }
    }

    private Path fragmentPath(final UUID clipId, final int gopIndex) {
        return this.stagingRoot.resolve(clipId.toString()).resolve(String.format("gop-%06d.lcgp", gopIndex));
    }

    private void persistFragmentLocked(final StagedGopFragment frag, final byte[] envelopeBytes) throws IOException {
        final Path path = fragmentPath(frag.clipId(), frag.gopIndex());
        final Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final byte[] framed = new byte[envelopeBytes.length + 4];
        System.arraycopy(envelopeBytes, 0, framed, 0, envelopeBytes.length);
        final int crc = LeafSubstrateFormat.crc32c(envelopeBytes, 0, envelopeBytes.length);
        ByteBuffer.wrap(framed, envelopeBytes.length, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc);
        LeafSubstrateFormat.writeAtomicFile(path, framed);
    }

    private void loadCursorLocked() throws IOException {
        if (!Files.exists(this.cursorPath)) {
            return;
        }
        final byte[] raw = Files.readAllBytes(this.cursorPath);
        if (raw.length < 16) {
            throw new IOException("Truncated clip-wal-cursor.meta (S-004)");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            final int expectedCrc = in.readInt();
            if (LeafSubstrateFormat.crc32c(raw, 4, raw.length - 4) != expectedCrc) {
                throw new IOException("CRC-32C mismatch in clip-wal-cursor.meta (S-004)");
            }
            this.lastArchivedWalSeq = in.readLong();
            final int count = in.readInt();
            for (int i = 0; i < count; i++) {
                final String w = in.readUTF();
                final int rx = in.readInt();
                final int rz = in.readInt();
                final long lease = in.readLong();
                this.regionLeaseWatermarks.put(new RegionKey(w, rx, rz), lease);
            }
        }
    }

    private void writeCursorLocked() throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(body)) {
            out.writeLong(this.lastArchivedWalSeq);
            out.writeInt(this.regionLeaseWatermarks.size());
            for (final Map.Entry<RegionKey, Long> e : this.regionLeaseWatermarks.entrySet()) {
                out.writeUTF(e.getKey().worldId());
                out.writeInt(e.getKey().rx());
                out.writeInt(e.getKey().rz());
                out.writeLong(e.getValue());
            }
        }
        final byte[] bodyBytes = body.toByteArray();
        final ByteArrayOutputStream full = new ByteArrayOutputStream(4 + bodyBytes.length);
        try (DataOutputStream out = new DataOutputStream(full)) {
            out.writeInt(LeafSubstrateFormat.crc32c(bodyBytes, 0, bodyBytes.length));
            out.write(bodyBytes);
        }
        LeafSubstrateFormat.writeAtomicFile(this.cursorPath, full.toByteArray());
    }

    private static StagedGopFragment decodeWalClipGopPayload(final byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final int magic = in.readInt();
            if (magic != WAL_CLIP_GOP_MAGIC) {
                throw new IOException("Invalid LCTK GOP WAL magic: 0x" + Integer.toHexString(magic) + " (S-004)");
            }
            final UUID clipId = new UUID(in.readLong(), in.readLong());
            final int gopIndex = in.readInt();
            final String origin = in.readUTF();
            final long lease = in.readLong();
            final long startTick = in.readLong();
            final long endTick = in.readLong();
            final int len = in.readInt();
            if (gopIndex < 0 || lease <= 0L || len < 1 || len > MAX_GOP_FRAGMENT_BYTES) {
                throw new IOException("Invalid LCTK GOP WAL metadata bounds (S-004)");
            }
            final byte[] payload = in.readNBytes(len);
            if (payload.length != len || in.available() != 0) {
                throw new IOException("Truncated or trailing bytes in LCTK GOP WAL payload (S-004)");
            }
            if (LeafSubstrateFormat.containsForbiddenSolidStreamMagic(payload, 0, payload.length)) {
                throw new IOException("Forbidden solid-stream magic in LCTK GOP payload (SUB-01, S-004)");
            }
            return new StagedGopFragment(clipId, gopIndex, origin, lease, startTick, endTick, payload);
        }
    }
}
