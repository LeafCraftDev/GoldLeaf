package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.zip.InflaterInputStream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Size-triggered and wake-triggered deduplicated WAL-to-{@code .lca} compactor and lock-fenced
 * region promoter/demoter for {@code :GoldLeaf:storage-daemon} ({@code goldleaf-ADR-043} §3.3,
 * §4.1, {@code STORAGE-03}, {@code STORAGE-05}, {@code STORAGE-06}, {@code S-002}, {@code S-004}).
 *
 * <p>Compacts {@link SingleSegmentChunkWal} deltas into
 * {@code <storage-root>/replicas/<world>/<category>/r.<rx>.<rz>.lca} via
 * {@link LcaRegionFileStorage} strictly on per-region WAL size ({@code wal.compact-region-mb}),
 * segment-retention pressure ({@code wal.max-retained-segments}), or explicit wake promotion—never
 * on periodic wall-clock timers. Enforces {@code replica-write-max-mbps} token-bucket pacing on
 * background compactions and {@link StorageDaemonLock} fencing on active/replica handoffs.</p>
 *
 * @governedBy goldleaf-ADR-043
 * @trace REQ-GL-SHARD-008, S-002, S-004
 */
public final class RegionWalCompactor implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionWalCompactor.class);
    private static final int MAX_INFLATED_CHUNK_BYTES = LcaRegionFileStorage.MAX_DECODED_CHUNK_NBT_BYTES;

    /** Result of compacting one region from {@code GWAL} into {@code replicas/}. */
    public record CompactionResult(
        SingleSegmentChunkWal.RegionKey regionKey,
        int uniqueChunksApplied,
        long compactedUpToWalSeq,
        long bytesWritten,
        boolean throttled
    ) {
    }

    /** Result of atomic lock-fenced {@code PROMOTE_REGION} handoff ({@code STORAGE-03}). */
    public record PromotionResult(
        boolean promotedLocal,
        int chunksCompacted,
        long bytesCopied,
        @Nullable Path replicaPath
    ) {
    }

    /** Result of atomic lock-fenced {@code DEMOTE_REGION} handoff ({@code STORAGE-03}). */
    public record DemotionResult(
        boolean demoted,
        long bytesCopied,
        Path replicaPath,
        int manifestChunkCount
    ) {
    }

    /** Merged chunk manifest {@code (chunkIndex -> contentHash64)} across {@code replicas/} + WAL. */
    public record RegionManifest(int[] chunkIndices, long[] contentHashes) {
        public RegionManifest {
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
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RegionManifest other)) {
                return false;
            }
            return Arrays.equals(this.chunkIndices, other.chunkIndices)
                && Arrays.equals(this.contentHashes, other.contentHashes);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(this.chunkIndices) + Arrays.hashCode(this.contentHashes);
        }

        @Override
        public String toString() {
            return "RegionManifest[chunkIndices=" + Arrays.toString(this.chunkIndices)
                + ", contentHashes=" + Arrays.toString(this.contentHashes) + "]";
        }
    }

    private final StorageDaemonConfig config;
    private final StorageDaemonLock lock;
    private final SingleSegmentChunkWal wal;
    private final Path replicasRoot;
    private final long compactThresholdBytes;
    private final LongSupplier nanoClock;

    private final Object ioLock = new Object();
    private final Map<String, LcaRegionFileStorage> openStorages = new LinkedHashMap<>();
    private final Set<SingleSegmentChunkWal.RegionKey> warmRegions = new LinkedHashSet<>();

    // Token-bucket write ceiling (STORAGE-06)
    private final double maxBytesPerSec;
    private final double bucketBurstBytes;
    private double availableWriteTokens;
    private long lastTokenRefillNanos;

    private final AtomicLong totalRegionsCompacted = new AtomicLong(0L);
    private final AtomicLong totalChunksCompacted = new AtomicLong(0L);
    private final AtomicLong totalBytesWritten = new AtomicLong(0L);
    private final AtomicLong totalCompactionsThrottled = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public RegionWalCompactor(
        final StorageDaemonConfig config,
        final StorageDaemonLock lock,
        final SingleSegmentChunkWal wal
    ) throws IOException {
        this(config, lock, wal, System::nanoTime);
    }

    public RegionWalCompactor(
        final StorageDaemonConfig config,
        final StorageDaemonLock lock,
        final SingleSegmentChunkWal wal,
        final LongSupplier nanoClock
    ) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.lock = Objects.requireNonNull(lock, "lock");
        this.wal = Objects.requireNonNull(wal, "wal");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.replicasRoot = config.resolvedStorageRoot().resolve("replicas").toAbsolutePath().normalize();
        Files.createDirectories(this.replicasRoot);
        this.compactThresholdBytes = Math.max(
            1L,
            Math.round(config.wal().compactRegionMb() * 1024.0D * 1024.0D)
        );
        this.maxBytesPerSec = (double) config.raid().replicaWriteMaxMbps() * 1024.0D * 1024.0D;
        this.bucketBurstBytes = Math.max(this.maxBytesPerSec, 1024.0D * 1024.0D);
        this.availableWriteTokens = this.bucketBurstBytes;
        this.lastTokenRefillNanos = this.nanoClock.getAsLong();
        synchronized (this.ioLock) {
            seedExistingReplicasLocked();
        }
    }

    /**
     * Compacts only regions eligible by size ({@code >= wal.compact-region-mb}) or segment-retention
     * pressure ({@code > wal.max-retained-segments}), respecting {@code replica-write-max-mbps}
     * ({@code STORAGE-05}, {@code STORAGE-06}).
     */
    public List<CompactionResult> compactEligibleRegions() throws IOException {
        synchronized (this.ioLock) {
            ensureOpenAndLocked();
            final Set<SingleSegmentChunkWal.RegionKey> candidates = new LinkedHashSet<>();
            candidates.addAll(this.wal.regionsMeetingPendingBytes(this.compactThresholdBytes));
            candidates.addAll(this.wal.regionsPinningExcessSegments(this.config.wal().maxRetainedSegments()));
            if (candidates.isEmpty()) {
                return List.of();
            }
            final List<CompactionResult> results = new ArrayList<>(candidates.size());
            for (final SingleSegmentChunkWal.RegionKey key : candidates) {
                results.add(compactRegionLocked(key, false));
            }
            return List.copyOf(results);
        }
    }

    /**
     * Compacts one specific region from {@code GWAL} into {@code replicas/} using deduplicated
     * latest-{@code walSeq} replay ({@code STORAGE-05}).
     */
    public CompactionResult compactRegion(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final boolean bypassPacing
    ) throws IOException {
        final String safeWorld = sanitizeSegment(worldId, "worldId");
        final String safeCat = sanitizeSegment(storageCategory, "storageCategory");
        synchronized (this.ioLock) {
            ensureOpenAndLocked();
            return compactRegionLocked(new SingleSegmentChunkWal.RegionKey(safeWorld, safeCat, regionX, regionZ), bypassPacing);
        }
    }

    /**
     * Lock-fenced wake/lease-acquire promotion ({@code STORAGE-03}, {@code STORAGE-05}): compacts
     * pending WAL deltas for the region, closes the replica handle cleanly, and atomically writes
     * the up-to-date {@code .lca} file to {@code activeTargetPath} with parent-dir {@code fsync}.
     */
    public PromotionResult promoteRegion(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path activeTargetPath
    ) throws IOException {
        Objects.requireNonNull(activeTargetPath, "activeTargetPath");
        final String safeWorld = sanitizeSegment(worldId, "worldId");
        final String safeCat = sanitizeSegment(storageCategory, "storageCategory");
        final SingleSegmentChunkWal.RegionKey key = new SingleSegmentChunkWal.RegionKey(
            safeWorld, safeCat, regionX, regionZ
        );
        synchronized (this.ioLock) {
            ensureOpenAndLocked();
            final CompactionResult compacted = compactRegionLocked(key, true);
            final Path replicaPath = resolveReplicaPath(safeWorld, safeCat, regionX, regionZ);
            if (!Files.isRegularFile(replicaPath)) {
                return new PromotionResult(false, compacted.uniqueChunksApplied(), 0L, null);
            }
            closeRegionHandleIfOpenLocked(safeWorld, safeCat, regionX, regionZ);
            final long copied = atomicCopyWithFsync(replicaPath, activeTargetPath.toAbsolutePath().normalize());
            return new PromotionResult(true, compacted.uniqueChunksApplied(), copied, replicaPath);
        }
    }

    /**
     * Lock-fenced quiesce/hibernate demotion ({@code STORAGE-03}): atomically absorbs a quiescent
     * compute JVM {@code .lca} file into {@code replicas/} under {@code .goldleaf-storage.lock} so
     * the always-on daemon continues serving and replicating it after the compute JVM sleeps.
     */
    public DemotionResult demoteRegion(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path quiescentSourcePath
    ) throws IOException {
        Objects.requireNonNull(quiescentSourcePath, "quiescentSourcePath");
        final String safeWorld = sanitizeSegment(worldId, "worldId");
        final String safeCat = sanitizeSegment(storageCategory, "storageCategory");
        final Path normalizedSrc = quiescentSourcePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalizedSrc)) {
            throw new IOException("Quiescent source region file does not exist: " + normalizedSrc + " (S-004)");
        }
        final SingleSegmentChunkWal.RegionKey key = new SingleSegmentChunkWal.RegionKey(
            safeWorld, safeCat, regionX, regionZ
        );
        synchronized (this.ioLock) {
            ensureOpenAndLocked();
            closeRegionHandleIfOpenLocked(safeWorld, safeCat, regionX, regionZ);
            final Path replicaPath = resolveReplicaPath(safeWorld, safeCat, regionX, regionZ);
            final long walWatermarkBefore = this.wal.lastWalSeq();
            final long copied = atomicCopyWithFsync(normalizedSrc, replicaPath);
            this.wal.markRegionCompacted(key, walWatermarkBefore);
            this.warmRegions.add(key);
            final RegionManifest manifest = buildRegionManifestLocked(safeWorld, safeCat, regionX, regionZ);
            return new DemotionResult(true, copied, replicaPath, manifest.chunkIndices().length);
        }
    }

    /**
     * Builds the merged {@code (chunkIndex -> contentHash64)} manifest across {@code replicas/}
     * and newer uncompacted {@code GWAL} entries for {@code 0x19} reconciliation.
     */
    public RegionManifest buildRegionManifest(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final String safeWorld = sanitizeSegment(worldId, "worldId");
        final String safeCat = sanitizeSegment(storageCategory, "storageCategory");
        synchronized (this.ioLock) {
            ensureOpenAndLocked();
            return buildRegionManifestLocked(safeWorld, safeCat, regionX, regionZ);
        }
    }

    /**
     * Reads the latest chunk payload bytes for {@code (region, chunkIndex)}, preferring uncompacted
     * {@code GWAL} entries over {@code replicas/}, or returns {@code null} if absent.
     */
    public byte @Nullable [] readLatestChunkPayload(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final int chunkIndex
    ) throws IOException {
        if (chunkIndex < 0 || chunkIndex >= DaemonStorageWireCodec.MAX_LCA_MANIFEST_ENTRIES) {
            throw new IllegalArgumentException("chunkIndex out of [0, 1023]: " + chunkIndex);
        }
        final String safeWorld = sanitizeSegment(worldId, "worldId");
        final String safeCat = sanitizeSegment(storageCategory, "storageCategory");
        synchronized (this.ioLock) {
            ensureOpenAndLocked();
            final SingleSegmentChunkWal.LatestChunkPointer walPtr = this.wal.latestChunkPointer(
                safeWorld, safeCat, regionX, regionZ, chunkIndex
            );
            if (walPtr != null) {
                return this.wal.readPayloadAt(walPtr);
            }
            final Path replicaPath = resolveReplicaPath(safeWorld, safeCat, regionX, regionZ);
            if (!Files.isRegularFile(replicaPath)) {
                return null;
            }
            final LcaRegionFileStorage storage = getOrOpenStorageLocked(safeWorld, safeCat);
            final int localX = chunkIndex & 31;
            final int localZ = (chunkIndex >>> 5) & 31;
            return storage.readChunkNbtBytes((regionX << 5) + localX, (regionZ << 5) + localZ);
        }
    }

    /** Returns the safe compacted WAL cursor sequence across all regions for WAL reclamation. */
    public long safeCompactedWalSeq() {
        return this.wal.safeCompactionCursorSeq();
    }

    /** Populates a 64-byte Bloom summary of all warm mirrored regions for {@code 0x26} heartbeats. */
    public byte[] buildWarmRegionBloom() {
        final byte[] bloom = new byte[DaemonStorageWireCodec.WARM_REGION_BLOOM_BYTES];
        synchronized (this.ioLock) {
            for (final SingleSegmentChunkWal.RegionKey key : this.warmRegions) {
                DaemonStorageWireCodec.addWarmRegionToBloom(
                    bloom, key.worldId(), key.storageCategory(), key.regionX(), key.regionZ()
                );
            }
        }
        return bloom;
    }

    public int warmRegionCount() {
        synchronized (this.ioLock) {
            return this.warmRegions.size();
        }
    }

    public Set<SingleSegmentChunkWal.RegionKey> warmRegionsSnapshot() {
        synchronized (this.ioLock) {
            return Set.copyOf(this.warmRegions);
        }
    }

    public Path resolveReplicaPath(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final String safeWorld = sanitizeSegment(worldId, "worldId");
        final String safeCat = sanitizeSegment(storageCategory, "storageCategory");
        return this.replicasRoot
            .resolve(safeWorld)
            .resolve(safeCat)
            .resolve("r." + regionX + "." + regionZ + ".lca");
    }

    public long totalRegionsCompacted() {
        return this.totalRegionsCompacted.get();
    }

    public long totalChunksCompacted() {
        return this.totalChunksCompacted.get();
    }

    public long totalBytesWritten() {
        return this.totalBytesWritten.get();
    }

    public long totalCompactionsThrottled() {
        return this.totalCompactionsThrottled.get();
    }

    @Override
    public void close() throws IOException {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (this.ioLock) {
            IOException firstError = null;
            for (final LcaRegionFileStorage storage : this.openStorages.values()) {
                try {
                    storage.close();
                } catch (final IOException ex) {
                    if (firstError == null) {
                        firstError = ex;
                    } else {
                        firstError.addSuppressed(ex);
                    }
                }
            }
            this.openStorages.clear();
            if (firstError != null) {
                throw firstError;
            }
        }
    }

    private CompactionResult compactRegionLocked(
        final SingleSegmentChunkWal.RegionKey key,
        final boolean bypassPacing
    ) throws IOException {
        final Map<Integer, SingleSegmentChunkWal.LatestChunkPointer> latest = this.wal.latestChunksForRegion(
            key.worldId(), key.storageCategory(), key.regionX(), key.regionZ(), 0L
        );
        if (latest.isEmpty()) {
            return new CompactionResult(key, 0, 0L, 0L, false);
        }
        long estimatedBytes = 0L;
        for (final SingleSegmentChunkWal.LatestChunkPointer ptr : latest.values()) {
            estimatedBytes += ptr.payloadLen();
        }
        if (!bypassPacing && !tryConsumeWriteTokensLocked(estimatedBytes)) {
            this.totalCompactionsThrottled.incrementAndGet();
            return new CompactionResult(key, 0, 0L, 0L, true);
        }

        final LcaRegionFileStorage storage = getOrOpenStorageLocked(key.worldId(), key.storageCategory());
        int applied = 0;
        long maxSeq = 0L;
        long bytesWritten = 0L;
        for (final Map.Entry<Integer, SingleSegmentChunkWal.LatestChunkPointer> entry : latest.entrySet()) {
            final int chunkIndex = entry.getKey();
            final SingleSegmentChunkWal.LatestChunkPointer ptr = entry.getValue();
            final byte[] rawPayload = this.wal.readPayloadAt(ptr);
            final byte[] uncompressedNbt = decodeChunkPayloadToUncompressedNbt(rawPayload);
            final int localX = chunkIndex & 31;
            final int localZ = (chunkIndex >>> 5) & 31;
            final int worldChunkX = (key.regionX() << 5) + localX;
            final int worldChunkZ = (key.regionZ() << 5) + localZ;
            bytesWritten += storage.writeChunkNbtBytes(worldChunkX, worldChunkZ, uncompressedNbt);
            applied++;
            if (ptr.walSeq() > maxSeq) {
                maxSeq = ptr.walSeq();
            }
        }
        storage.flushRegion(key.regionX(), key.regionZ());
        this.wal.markRegionCompacted(key, maxSeq);
        this.warmRegions.add(key);
        this.totalRegionsCompacted.incrementAndGet();
        this.totalChunksCompacted.addAndGet(applied);
        this.totalBytesWritten.addAndGet(bytesWritten);
        return new CompactionResult(key, applied, maxSeq, bytesWritten, false);
    }

    private RegionManifest buildRegionManifestLocked(
        final String safeWorld,
        final String safeCat,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final Map<Integer, Long> merged = new LinkedHashMap<>();
        final Path replicaPath = resolveReplicaPath(safeWorld, safeCat, regionX, regionZ);
        if (Files.isRegularFile(replicaPath)) {
            final LcaRegionFileStorage storage = getOrOpenStorageLocked(safeWorld, safeCat);
            storage.flushRegion(regionX, regionZ);
            final int baseX = regionX << 5;
            final int baseZ = regionZ << 5;
            for (int lz = 0; lz < 32; lz++) {
                for (int lx = 0; lx < 32; lx++) {
                    if (!storage.doesChunkExist(baseX + lx, baseZ + lz)) {
                        continue;
                    }
                    final byte[] nbt = storage.readChunkNbtBytes(baseX + lx, baseZ + lz);
                    if (nbt != null && nbt.length > 0) {
                        merged.put((lz << 5) | lx, DaemonStorageWireCodec.computeContentHash64(nbt));
                    }
                }
            }
        }
        final Map<Integer, SingleSegmentChunkWal.LatestChunkPointer> walLatest = this.wal.latestChunksForRegion(
            safeWorld, safeCat, regionX, regionZ, 0L
        );
        for (final Map.Entry<Integer, SingleSegmentChunkWal.LatestChunkPointer> entry : walLatest.entrySet()) {
            merged.put(entry.getKey(), entry.getValue().contentHash64());
        }
        final int[] indices = new int[merged.size()];
        final long[] hashes = new long[merged.size()];
        int i = 0;
        for (final Map.Entry<Integer, Long> entry : merged.entrySet()) {
            indices[i] = entry.getKey();
            hashes[i] = entry.getValue();
            i++;
        }
        return new RegionManifest(indices, hashes);
    }

    private LcaRegionFileStorage getOrOpenStorageLocked(
        final String safeWorld,
        final String safeCat
    ) throws IOException {
        final String key = safeWorld + "/" + safeCat;
        LcaRegionFileStorage existing = this.openStorages.get(key);
        if (existing != null) {
            return existing;
        }
        final Path dir = this.replicasRoot.resolve(safeWorld).resolve(safeCat);
        Files.createDirectories(dir);
        existing = new LcaRegionFileStorage(dir);
        this.openStorages.put(key, existing);
        return existing;
    }

    private void closeRegionHandleIfOpenLocked(
        final String safeWorld,
        final String safeCat,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final LcaRegionFileStorage existing = this.openStorages.get(safeWorld + "/" + safeCat);
        if (existing != null) {
            existing.closeRegion(regionX, regionZ);
        }
    }

    private boolean tryConsumeWriteTokensLocked(final long bytes) {
        final long nowNanos = this.nanoClock.getAsLong();
        final long elapsedNanos = Math.max(0L, nowNanos - this.lastTokenRefillNanos);
        this.lastTokenRefillNanos = nowNanos;
        final double refill = (elapsedNanos / 1_000_000_000.0D) * this.maxBytesPerSec;
        this.availableWriteTokens = Math.min(this.bucketBurstBytes, this.availableWriteTokens + refill);
        final double cost = Math.max(1.0D, (double) bytes);
        if (cost <= this.availableWriteTokens) {
            this.availableWriteTokens -= cost;
            return true;
        }
        // Allow oversized single regions once the bucket is completely full so progress never deadlocks.
        if (cost > this.bucketBurstBytes && this.availableWriteTokens >= this.bucketBurstBytes * 0.999D) {
            this.availableWriteTokens = 0.0D;
            return true;
        }
        return false;
    }

    private void ensureOpenAndLocked() throws IOException {
        if (this.closed.get()) {
            throw new IOException("RegionWalCompactor is closed");
        }
        if (!this.lock.isHeld()) {
            throw new IllegalStateException(
                "RegionWalCompactor requires active .goldleaf-storage.lock (STORAGE-03, S-004)"
            );
        }
    }

    private void seedExistingReplicasLocked() throws IOException {
        if (!Files.isDirectory(this.replicasRoot)) {
            return;
        }
        try (var stream = Files.walk(this.replicasRoot, 3)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                final Path rel = this.replicasRoot.relativize(path);
                if (rel.getNameCount() != 3) {
                    return;
                }
                final String world = rel.getName(0).toString();
                final String cat = rel.getName(1).toString();
                final String file = rel.getName(2).toString();
                if (!file.startsWith("r.") || !file.endsWith(".lca")) {
                    return;
                }
                final String mid = file.substring(2, file.length() - 4);
                final int dot = mid.indexOf('.');
                if (dot <= 0 || dot >= mid.length() - 1) {
                    return;
                }
                try {
                    final int rx = Integer.parseInt(mid.substring(0, dot));
                    final int rz = Integer.parseInt(mid.substring(dot + 1));
                    this.warmRegions.add(new SingleSegmentChunkWal.RegionKey(world, cat, rx, rz));
                } catch (final NumberFormatException ex) {
                    LOGGER.debug("[GoldLeaf-Compactor] Ignoring non-region file {}: {}", path, ex.getMessage());
                }
            });
        }
    }

    /**
     * Decodes a chunk delta payload into uncompressed Mojang binary NBT bytes: accepts raw
     * {@code TAG_Compound} ({@code 0x0A}) directly or inflates Zlib/Deflate payloads with an
     * explicit {@code 16 MiB} bomb cap ({@code S-004}).
     */
    static byte[] decodeChunkPayloadToUncompressedNbt(final byte[] payload) throws IOException {
        if (payload == null || payload.length == 0) {
            throw new IOException("Empty chunk payload rejected (S-004)");
        }
        if (payload[0] == 0x0A) {
            return payload;
        }
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(payload))) {
            final ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(payload.length * 2, 65_536));
            final byte[] buf = new byte[8_192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_INFLATED_CHUNK_BYTES) {
                    throw new IOException("Inflated chunk NBT exceeds 16 MiB cap (S-004)");
                }
                out.write(buf, 0, n);
            }
            final byte[] inflated = out.toByteArray();
            if (inflated.length == 0 || inflated[0] != 0x0A) {
                throw new IOException("Decoded chunk payload is not a valid TAG_Compound NBT root (S-004)");
            }
            return inflated;
        }
    }

    static long atomicCopyWithFsync(final Path source, final Path destination) throws IOException {
        final Path parent = destination.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final Path tmp = (parent != null ? parent : Path.of("."))
            .resolve(destination.getFileName() + ".handoff." + UUID.randomUUID() + ".tmp");
        final long totalBytes;
        try {
            try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ);
                 FileChannel out = FileChannel.open(
                     tmp,
                     StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE
                 )) {
                final long size = in.size();
                long pos = 0L;
                final ByteBuffer buf = ByteBuffer.allocate(65_536);
                while (pos < size) {
                    buf.clear();
                    final int read = in.read(buf, pos);
                    if (read <= 0) {
                        break;
                    }
                    buf.flip();
                    while (buf.hasRemaining()) {
                        out.write(buf);
                    }
                    pos += read;
                }
                out.force(true);
                totalBytes = pos;
            }
            try {
                Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException ex) {
                Files.move(tmp, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            fsyncParentDirectory(parent);
            return totalBytes;
        } catch (final IOException | RuntimeException ex) {
            try {
                Files.deleteIfExists(tmp);
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    static void fsyncParentDirectory(final @Nullable Path parent) {
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        try (FileChannel dirChannel = FileChannel.open(parent, StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (final IOException ex) {
            LOGGER.debug("[GoldLeaf-Compactor] Parent directory fsync unsupported on {}: {}", parent, ex.getMessage());
        }
    }

    static String sanitizeSegment(final String value, final String fieldName) {
        Objects.requireNonNull(value, fieldName);
        final String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains("/")
            || trimmed.contains("\\") || trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(
                "Invalid path segment for " + fieldName + ": '" + value + "' (S-004)"
            );
        }
        return trimmed;
    }
}
