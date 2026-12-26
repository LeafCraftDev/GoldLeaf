package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.lifecycle.HibernationLifecycleSpi;
import io.github.dailystruggle.anvil.pitr.LcaPitrCli;
import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.PitrConfig;
import io.github.dailystruggle.anvil.pitr.LcpCompactor;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.CoordKey;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.MapEntry;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.SkipKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Off-tick standalone lossless 4D spatiotemporal snapshot service backed by
 * {@link LcpArchiveEngine} ({@code goldleaf-ADR-054}, {@code PITR-01..06}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Uses a single {@code volatile boolean active} fast-path guard so disabled deployments incur
 * {@code ~0 ns} overhead on {@link LcaRegionStorageProvider} flushes. Coalesces intra-epoch chunk
 * and layer updates in memory before committing atomic {@code LCP-ICD-1.0} epochs on a bounded
 * off-tick daemon worker, registers a {@link HibernationLifecycleSpi} pre-hibernation flush hook,
 * and fails closed if a clustered {@code storage-daemon} already owns the same archive root
 * ({@code PITR-05}).</p>
 *
 * @governedBy goldleaf-ADR-054, goldleaf-ADR-043
 * @trace REQ-GL-STOR-010, S-002, S-004, S-005
 */
public final class GoldLeafPitrService implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafPitrService.class);
    private static final String UNDO_EPOCHS_FILE_NAME = "undo-epochs.tsv";
    private static final int MAX_STAGED_CHUNKS = 8_192;
    private static final int MAX_ENROLLED_CHUNK_CACHE = 262_144;
    private static final long MIN_STAGED_BYTES_WATERMARK = 16L << 20;
    private static final long MAX_STAGED_BYTES_WATERMARK = 128L << 20;
    private static final GoldLeafPitrService GLOBAL = new GoldLeafPitrService();

    private static final Comparator<ChunkKey> REGION_LOCALITY_ORDER = (a, b) -> {
        final int worldCmp = a.worldId().compareTo(b.worldId());
        if (worldCmp != 0) {
            return worldCmp;
        }
        final int rxCmp = Integer.compare(a.chunkX() >> 5, b.chunkX() >> 5);
        if (rxCmp != 0) {
            return rxCmp;
        }
        final int rzCmp = Integer.compare(a.chunkZ() >> 5, b.chunkZ() >> 5);
        if (rzCmp != 0) {
            return rzCmp;
        }
        final int cxCmp = Integer.compare(a.chunkX(), b.chunkX());
        return cxCmp != 0 ? cxCmp : Integer.compare(a.chunkZ(), b.chunkZ());
    };

    /**
     * Memory-compact chunk voxel snapshot storing uniform sections as a single {@code int} state
     * ID ({@code 4 B}) instead of dense {@code int[4096]} ({@code 16 KiB}), cutting idle/air-heavy
     * staging footprint without lossy compression ({@code goldleaf-ADR-054}).
     */
    static final class CompactVoxelChunk {
        private final int[] uniformStates;
        private final int[] @Nullable [] nonUniformSections;
        private final int estimatedBytes;

        private CompactVoxelChunk(
            final int[] uniformStates,
            final int[] @Nullable [] nonUniformSections,
            final int estimatedBytes
        ) {
            this.uniformStates = uniformStates;
            this.nonUniformSections = nonUniformSections;
            this.estimatedBytes = estimatedBytes;
        }

        static CompactVoxelChunk compress(final int[][] dense) {
            final int count = dense.length;
            final int[] uniform = new int[count];
            final int[][] nonUniform = new int[count][];
            int bytes = 48 + (count * 8);
            for (int s = 0; s < count; s++) {
                final int[] sec = dense[s];
                if (sec == null || sec.length == 0) {
                    uniform[s] = 0;
                    continue;
                }
                final int first = sec[0];
                boolean allSame = true;
                for (int i = 1; i < sec.length; i++) {
                    if (sec[i] != first) {
                        allSame = false;
                        break;
                    }
                }
                if (allSame) {
                    uniform[s] = first;
                } else {
                    uniform[s] = -1;
                    nonUniform[s] = sec;
                    bytes += 16 + (sec.length * 4);
                }
            }
            return new CompactVoxelChunk(uniform, nonUniform, bytes);
        }

        int estimatedBytes() {
            return this.estimatedBytes;
        }

        int[][] expand() {
            final int count = this.uniformStates.length;
            final int[][] out = new int[count][4096];
            for (int s = 0; s < count; s++) {
                final int[] nonUni = this.nonUniformSections[s];
                if (nonUni != null) {
                    System.arraycopy(nonUni, 0, out[s], 0, Math.min(4096, nonUni.length));
                } else {
                    final int state = this.uniformStates[s];
                    if (state != 0) {
                        Arrays.fill(out[s], state);
                    }
                }
            }
            return out;
        }
    }

    static long computeStagedBytesWatermark(final long maxHeapBytes) {
        final long sixth = Math.max(0L, maxHeapBytes) / 16L;
        return Math.max(MIN_STAGED_BYTES_WATERMARK, Math.min(MAX_STAGED_BYTES_WATERMARK, sixth));
    }

    /** Snapshot health and telemetry summary surfaced by {@code /goldleaf history status}. */
    public record StatusSummary(
        String mode,
        boolean enabled,
        @Nullable Path archiveDir,
        int epochCount,
        long bytesUsed,
        long maxArchiveBytes,
        long oldestWallTimeMs,
        long newestWallTimeMs,
        long stagedChunks,
        long stagedDrops,
        long secDedRepairsTotal,
        long quarantineFaultsTotal
    ) {
    }

    private record ChunkKey(String worldId, int chunkX, int chunkZ) {
    }

    private record LayerKey(int layerId, String worldId, int rx, int rz, int localIdx) {
    }

    private record CachedArchiveStats(
        int epochCount,
        long bytesUsed,
        long oldestWallTimeMs,
        long newestWallTimeMs
    ) {
        private static final CachedArchiveStats EMPTY = new CachedArchiveStats(0, 0L, 0L, 0L);
    }

    /**
     * Non-blocking post-commit handoff listener invoked under {@code engineLock} immediately after
     * an epoch commits ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-055}). Implementations must
     * strictly perform lock-free enqueueing (never acquiring external service locks) so PITR epoch
     * ordering stays strictly FIFO without lock-order inversion.
     */
    @FunctionalInterface
    public interface EpochCommitListener {
        void onEpochCommitted(long previousEpochId, long committedEpochId);
    }

    /**
     * Lock-free supplier consulted outside {@code engineLock} before periodic Hot-tier flushes to
     * determine whether {@code SUB-06} strict-audit elision is eligible and obtain the current
     * strict audit tick ({@code goldleaf-ADR-058}).
     */
    @FunctionalInterface
    public interface StrictAuditElisionContext {
        /**
         * Returns the latest strict audit tick ({@code > 0L}) when strict audit is active and
         * retains strict segments for at least {@code snapshotHotRetentionHours}, or {@code -1L}
         * when Hot-tier elision must not engage.
         */
        long currentStrictAuditTickIfEligible(int snapshotHotRetentionHours);
    }

    /**
     * Off-tick resolver invoked outside {@code engineLock} when a Hot-tier chunk entry is elided to
     * strict {@code .lcau} ({@code goldleaf-ADR-058} {@code SUB-06}, zero AB-BA lock nesting).
     */
    @FunctionalInterface
    public interface ElidedEpochChunkResolver {
        int @Nullable [][] resolveElidedChunkOffTick(
            LcpArchiveEngine pitrEngine,
            String worldId,
            int chunkX,
            int chunkZ,
            EpochSnapshot snapshot,
            long parentAnchorTick,
            int minSectionY,
            LcpArchiveEngine.@Nullable BaseChunkVoxelProvider baseProvider
        ) throws IOException;
    }

    private final Object engineLock = new Object();
    private final ConcurrentHashMap<ChunkKey, CompactVoxelChunk> stagedVoxels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, Boolean> stagedDirtyChunks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, CompactVoxelChunk> stagedFirstEditBaselines = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, Boolean> enrolledChunks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<LayerKey, Map<String, byte[]>> stagedLayerNbt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> undoEpochIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> epochAuditTicks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicInteger> activeViewPins = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastWorldMetaFingerprint = new ConcurrentHashMap<>();
    private final AtomicLong stagedDrops = new AtomicLong();
    private final AtomicLong stagedCompactBytes = new AtomicLong();
    private final AtomicBoolean asyncPressureFlushPending = new AtomicBoolean(false);
    private final AtomicLong secDedRepairsTotal = new AtomicLong();
    private final AtomicLong quarantineFaultsTotal = new AtomicLong();
    private final AtomicLong hotChunksElidedTotal = new AtomicLong();
    private final AtomicBoolean workerRunning = new AtomicBoolean(false);

    private volatile boolean active = false;
    private volatile String activeMode = "disabled";
    private volatile @Nullable Path archiveRoot;
    private volatile GoldLeafConfig.History.@Nullable Snapshots activeConfig;
    private volatile @Nullable LcpArchiveEngine engine;
    private volatile @Nullable ScheduledExecutorService scheduler;
    private volatile long latestCommittedEpochId = 0L;
    private volatile @Nullable EpochSnapshot latestCommittedSnapshot;
    private volatile long lastMaterializedEpochWallMs = 0L;
    private volatile CachedArchiveStats cachedArchiveStats = CachedArchiveStats.EMPTY;
    private volatile @Nullable EpochCommitListener epochCommitListener;
    private volatile LcpArchiveEngine.@Nullable BaseChunkVoxelProvider liveBaseChunkProvider;
    private volatile @Nullable StrictAuditElisionContext strictAuditElisionContext;
    private volatile @Nullable ElidedEpochChunkResolver elidedEpochChunkResolver;
    private volatile java.util.function.@Nullable Supplier<@Nullable Path> worldRootDirSupplier;

    public static GoldLeafPitrService global() {
        return GLOBAL;
    }

    public GoldLeafPitrService() {
    }

    /** Single volatile read fast-path for storage hooks ({@code ~0 ns} when disabled). */
    public boolean isActive() {
        return this.active;
    }

    public String activeMode() {
        return this.activeMode;
    }

    public @Nullable Path archiveRoot() {
        return this.archiveRoot;
    }

    /** Returns the most recently committed PITR epoch ID, or {@code 0L} if no epoch exists yet. */
    public long latestCommittedEpochId() {
        return this.latestCommittedEpochId;
    }

    /** Registers a non-blocking lock-free listener for committed PITR epochs. */
    public void setEpochCommitListener(final @Nullable EpochCommitListener listener) {
        this.epochCommitListener = listener;
    }

    /**
     * Reconfigures this service from {@link GoldLeafConfig}. 4D PITR snapshots are always active
     * as part of GoldLeaf's storage layer: when {@code storageDaemonOwnsArchive} is {@code true},
     * local standalone archival cleanly delegates to {@code storage-daemon} without dual-writer
     * contention ({@code PITR-05}, {@code S-004}).
     */
    @SuppressWarnings("java:S2095") // opened LcpArchiveEngine ownership transfers to this.engine (closed on shutdown)
    public synchronized void configure(
        final @Nullable GoldLeafConfig config,
        final Path baseDir,
        final boolean storageDaemonOwnsArchive
    ) throws IOException {
        Objects.requireNonNull(baseDir, "baseDir");
        shutdownInternal();

        if (storageDaemonOwnsArchive) {
            this.activeMode = "storage-daemon";
            this.active = false;
            io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
            return;
        }

        if (config == null || config.history == null || config.history.snapshots == null) {
            this.activeMode = "disabled";
            this.active = false;
            io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
            return;
        }

        final GoldLeafConfig.History.Snapshots snapCfg = config.history.snapshots;

        final Path resolvedRoot = baseDir.resolve(snapCfg.archiveDir).normalize();
        final PitrConfig pitrConfig = toPitrConfig(snapCfg);
        final LcpArchiveEngine opened = LcpArchiveEngine.openWritable(resolvedRoot, pitrConfig);
        try {
            final List<Long> existingIds = opened.listEpochIds();

            this.archiveRoot = resolvedRoot;
            this.activeConfig = snapCfg;
            this.engine = opened;
            this.latestCommittedEpochId = existingIds.isEmpty() ? 0L : existingIds.get(existingIds.size() - 1);
            synchronized (this.engineLock) {
                refreshCachedArchiveStatsLocked(opened, resolvedRoot);
            }
            this.activeMode = "standalone";
            this.active = true;
            loadUndoEpochs(resolvedRoot);
            io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
        } catch (final Throwable ex) {
            this.engine = null;
            this.active = false;
            try {
                opened.close();
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            if (ex instanceof RuntimeException rtEx) {
                throw rtEx;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("GoldLeaf PITR startup failed", ex);
        }

        final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            final Thread t = new Thread(r, "GoldLeaf-PitrWorker");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = exec;
        this.workerRunning.set(true);
        final long intervalSec = Math.max(60L, snapCfg.hotEpochIntervalSeconds);
        exec.scheduleAtFixedRate(this::scheduledFlushAndCompactSafe, intervalSec, intervalSec, TimeUnit.SECONDS);

        HibernationLifecycleSpi.Registry.global().register(new HibernationLifecycleSpi() {
            @Override
            public String id() {
                return "goldleaf-pitr-snapshots";
            }

            @Override
            public void beforeHibernate() throws Exception {
                flushStagedEpochWithAuditContext(System.currentTimeMillis(), EpochTier.HOT);
            }

            @Override
            public void afterWake() {
                // Append-only engine remains open and ready on wake.
            }
        });
    }

    /** Returns estimated retained heap bytes across compact in-memory staged voxel snapshots. */
    public long stagedCompactBytes() {
        return Math.max(0L, this.stagedCompactBytes.get());
    }

    /**
     * Records a dirty chunk coordinate already persisted in {@code .lca} so the periodic PITR
     * worker reads and encodes it once in region-grouped batch order without retaining uncompressed
     * {@code int[24][4096]} arrays on heap between epochs ({@code goldleaf-ADR-054}, {@code S-005}).
     */
    public boolean stageDirtyChunkOffTick(
        final String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        if (!this.active || worldId == null) {
            return false;
        }
        final ChunkKey key = new ChunkKey(worldId, chunkX, chunkZ);
        if (this.stagedDirtyChunks.containsKey(key)) {
            return true;
        }
        if (this.stagedDirtyChunks.size() + this.stagedVoxels.size() >= MAX_STAGED_CHUNKS) {
            this.stagedDrops.incrementAndGet();
            return false;
        }
        this.stagedDirtyChunks.put(key, Boolean.TRUE);
        return true;
    }

    /**
     * Non-blocking post-flush tap invoked strictly on off-tick I/O workers ({@code S-005}).
     * Coalesces intra-epoch writes per chunk in compact uniform-section form before hitting disk.
     */
    public boolean stageChunkVoxelsOffTick(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int[][] sections
    ) {
        if (!this.active || worldId == null || sections == null) {
            return false;
        }
        final ChunkKey key = new ChunkKey(worldId, chunkX, chunkZ);
        if (!this.stagedVoxels.containsKey(key)
            && (this.stagedVoxels.size() + this.stagedDirtyChunks.size()) >= MAX_STAGED_CHUNKS) {
            this.stagedDrops.incrementAndGet();
            return false;
        }
        final CompactVoxelChunk compact = CompactVoxelChunk.compress(sections);
        final CompactVoxelChunk prev = this.stagedVoxels.put(key, compact);
        this.stagedDirtyChunks.remove(key);
        final long delta = compact.estimatedBytes() - (prev != null ? prev.estimatedBytes() : 0L);
        if (delta != 0L) {
            this.stagedCompactBytes.addAndGet(delta);
        }
        maybeSchedulePressureFlush();
        return true;
    }

    private void maybeSchedulePressureFlush() {
        final long watermark = computeStagedBytesWatermark(Runtime.getRuntime().maxMemory());
        if (this.stagedCompactBytes.get() < watermark) {
            return;
        }
        final ScheduledExecutorService exec = this.scheduler;
        if (exec == null || !this.active || !this.asyncPressureFlushPending.compareAndSet(false, true)) {
            return;
        }
        try {
            exec.execute(() -> {
                try {
                    scheduledFlushAndCompactSafe();
                } finally {
                    this.asyncPressureFlushPending.set(false);
                }
            });
        } catch (final RuntimeException ex) {
            this.asyncPressureFlushPending.set(false);
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed scheduling pressure flush", ex);
        }
    }

    /** Stages Layer 1..3 lossless dictionary-coded NBT payloads (block entities, entities, poi, playerdata). */
    public boolean stageLayerNbtOffTick(
        final int layerId,
        final String worldId,
        final int rx,
        final int rz,
        final int localIdx,
        final Map<String, byte[]> entries
    ) {
        if (!this.active || worldId == null || entries == null || entries.isEmpty()) {
            return false;
        }
        this.stagedLayerNbt.compute(
            new LayerKey(layerId, worldId, rx, rz, localIdx),
            (ignored, existing) -> {
                final Map<String, byte[]> merged = existing != null
                    ? new LinkedHashMap<>(existing)
                    : new LinkedHashMap<>(entries.size());
                merged.putAll(entries);
                return merged;
            }
        );
        return true;
    }

    /** Registers an optional off-tick supplier resolving the primary world root for {@code level.dat} and {@code data/*.dat} snapshots. */
    public void setWorldRootDirSupplier(final java.util.function.@Nullable Supplier<@Nullable Path> supplier) {
        this.worldRootDirSupplier = supplier;
    }

    /**
     * Captures changed {@code level.dat} and {@code data/*.dat} files strictly off-tick ({@code S-005})
     * using length + {@code CRC-32C} deduplication so unchanged files consume {@code 0 B}, staging
     * changes into Layer 3 under {@link LcaPitrCli#WORLD_META_WORLD_ID}.
     */
    public int captureWorldMetaOffTick(final @Nullable Path worldRoot) {
        if (!this.active || worldRoot == null || !Files.isDirectory(worldRoot)) {
            return 0;
        }
        final Map<String, byte[]> changed = new LinkedHashMap<>();
        try {
            final Path levelDat = worldRoot.resolve("level.dat");
            if (Files.isRegularFile(levelDat)) {
                collectWorldMetaIfChanged("level.dat", levelDat, changed);
            }
            final Path dataDir = worldRoot.resolve("data");
            if (Files.isDirectory(dataDir)) {
                try (java.util.stream.Stream<Path> files = Files.list(dataDir)) {
                    for (final Path p : files.toList()) {
                        if (!Files.isRegularFile(p) || p.getFileName() == null) {
                            continue;
                        }
                        final String name = p.getFileName().toString();
                        if (!name.endsWith(".dat")) {
                            continue;
                        }
                        collectWorldMetaIfChanged("data/" + name, p, changed);
                    }
                }
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed scanning world-meta files under {}", worldRoot, ex);
        }
        if (changed.isEmpty()) {
            return 0;
        }
        stageLayerNbtOffTick(
            LcpArchiveFormat.LAYER_PLAYERDATA,
            LcaPitrCli.WORLD_META_WORLD_ID,
            0,
            0,
            0,
            changed
        );
        return changed.size();
    }

    private void collectWorldMetaIfChanged(
        final String key,
        final Path file,
        final Map<String, byte[]> out
    ) throws IOException {
        final long size = Files.size(file);
        if (size <= 0L || size > 4L * 1024L * 1024L) {
            return;
        }
        final byte[] rawDiskBytes = Files.readAllBytes(file);
        final byte[] canonicalBytes = stripGzipIfPresent(rawDiskBytes);
        final int crc = LcpArchiveFormat.crc32c(canonicalBytes, 0, canonicalBytes.length);
        final long fp = (((long) canonicalBytes.length) << 32) | (crc & 0xFFFF_FFFFL);
        final Long prev = this.lastWorldMetaFingerprint.get(key);
        if (prev != null && prev == fp) {
            return;
        }
        this.lastWorldMetaFingerprint.put(key, fp);
        out.put(key, canonicalBytes);
    }

    /**
     * Unwraps vanilla GZIP framing ({@code 0x1F 0x8B}) off-tick so Layer 3 stores canonical
     * uncompressed NBT for {@code LcpDictNbtCodec} structural diffing (bounded {@code 16 MiB}
     * guard, {@code S-004}). Returns {@code bytes} unchanged if already uncompressed or non-GZIP.
     */
    public static byte[] stripGzipIfPresent(final byte[] bytes) {
        if (bytes == null || bytes.length < 2
            || (bytes[0] & 0xFF) != 0x1F || (bytes[1] & 0xFF) != 0x8B) {
            return bytes;
        }
        try (java.util.zip.GZIPInputStream gzin =
                 new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes))) {
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(bytes.length * 2);
            final byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = gzin.read(buf)) >= 0) {
                total += n;
                if (total > LcpArchiveFormat.MAX_SLAB_BYTES) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Refused oversized GZIP Layer 3 blob (>{} bytes); keeping raw",
                        LcpArchiveFormat.MAX_SLAB_BYTES);
                    return bytes;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed unwrapping GZIP Layer 3 blob; keeping raw bytes", ex);
            return bytes;
        }
    }

    /**
     * Wraps canonical uncompressed NBT ({@code TAG_Compound} prefix {@code 0x0A}) in vanilla GZIP
     * framing when exporting {@code .dat} files to disk; passes legacy GZIP or synthetic non-NBT
     * payloads through unchanged.
     */
    public static byte[] ensureGzipForVanillaDat(final byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 3) {
            return bytes;
        }
        if ((bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) {
            return bytes;
        }
        // Raw named root TAG_Compound starts with 0x0A followed by 2-byte big-endian name length.
        if (bytes[0] != 0x0A) {
            return bytes;
        }
        final java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(Math.min(bytes.length, 4096));
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(baos)) {
            gz.write(bytes);
        }
        return baos.toByteArray();
    }

    /** Registers the optional live {@code .lca} voxel provider for {@code SUB-06} copy-on-first-edit fallback. */
    public void setLiveBaseChunkProvider(
        final LcpArchiveEngine.@Nullable BaseChunkVoxelProvider provider
    ) {
        this.liveBaseChunkProvider = provider;
    }

    public LcpArchiveEngine.@Nullable BaseChunkVoxelProvider liveBaseChunkProvider() {
        return this.liveBaseChunkProvider;
    }

    /** Registers the optional strict-audit elision context for periodic Hot-tier flushes ({@code SUB-06}). */
    public void setStrictAuditElisionContext(final @Nullable StrictAuditElisionContext context) {
        this.strictAuditElisionContext = context;
    }

    /** Registers the optional off-tick resolver for Hot-tier elided chunks ({@code SUB-06}). */
    public void setElidedEpochChunkResolver(final @Nullable ElidedEpochChunkResolver resolver) {
        this.elidedEpochChunkResolver = resolver;
    }

    /** Returns {@code true} when copy-on-first-edit baseline anchoring is active ({@code SUB-06}). */
    public boolean isCopyOnFirstEditEnabled() {
        final GoldLeafConfig.History.Snapshots cfg = this.activeConfig;
        return this.active && cfg != null && cfg.copyOnFirstEdit;
    }

    /**
     * Returns whether {@code (worldId, chunkX, chunkZ)} already has a baseline enrolled in
     * {@code .lcp} (or staged for enrollment). Used by {@link LcaRegionStorageProvider} off-tick to
     * capture pre-mutation voxels strictly once per chunk ({@code SUB-06}).
     */
    public boolean isChunkEnrolled(final String worldId, final int chunkX, final int chunkZ) {
        if (!this.active || worldId == null) {
            return true;
        }
        final ChunkKey key = new ChunkKey(worldId, chunkX, chunkZ);
        if (this.enrolledChunks.containsKey(key) || this.stagedFirstEditBaselines.containsKey(key)) {
            return true;
        }
        final long latestId = this.latestCommittedEpochId;
        if (latestId <= 0L) {
            return false;
        }
        final EpochSnapshot latestSnap = this.latestCommittedSnapshot;
        if (latestSnap != null
            && latestSnap.epochId() >= latestId
            && latestSnap.skipKind() != SkipKind.WARM_1H_REVERSE_DIFF
            && latestSnap.baseEpochId() <= 0L) {
            final int rx = Math.floorDiv(chunkX, 32);
            final int rz = Math.floorDiv(chunkZ, 32);
            final int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
            final CoordKey coordKey = new CoordKey(LcpArchiveFormat.LAYER_VOXEL, worldId, rx, rz, localIdx, 0);
            final MapEntry direct = latestSnap.entries().get(coordKey);
            if (direct != null && !direct.isTombstone()) {
                markChunkEnrolled(key);
                return true;
            }
            return false;
        }
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = this.engine;
            if (!this.active || eng == null || this.latestCommittedEpochId <= 0L) {
                return false;
            }
            try {
                final EpochSnapshot latest = eng.loadEpoch(this.latestCommittedEpochId);
                if (eng.resolveChunkVoxelEntry(latest, worldId, chunkX, chunkZ) != null) {
                    markChunkEnrolled(key);
                    return true;
                }
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-PITR S-004] Failed checking chunk enrollment for {} ({},{})", worldId, chunkX, chunkZ, ex);
            }
        }
        return false;
    }

    private void markChunkEnrolled(final ChunkKey key) {
        if (this.enrolledChunks.size() < MAX_ENROLLED_CHUNK_CACHE) {
            this.enrolledChunks.put(key, Boolean.TRUE);
        }
    }

    public long hotChunksElidedTotal() {
        return this.hotChunksElidedTotal.get();
    }

    /** Returns the recorded audit tick at the time {@code epochId} was committed, or {@code 0L} if unrecorded. */
    public long auditTickForEpoch(final long epochId) {
        final Long cached = this.epochAuditTicks.get(epochId);
        if (cached != null) {
            return cached;
        }
        final LcpArchiveEngine eng = this.engine;
        if (eng != null && this.active) {
            synchronized (this.engineLock) {
                if (this.engine != null && this.active) {
                    final var entry = this.engine.findIndexEntry(epochId);
                    if (entry != null && entry.anchorTick() >= 0L) {
                        return entry.anchorTick();
                    }
                }
            }
        }
        return 0L;
    }

    /**
     * Stages a pre-mutation chunk baseline strictly once for {@code SUB-06} copy-on-first-edit
     * anchoring when {@code history.snapshots.copy-on-first-edit = true}.
     */
    public boolean stageCopyOnFirstEditBaselineOffTick(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int[][] preMutationSections
    ) {
        final GoldLeafConfig.History.Snapshots cfg = this.activeConfig;
        if (!this.active || cfg == null || !cfg.copyOnFirstEdit || worldId == null || preMutationSections == null) {
            return false;
        }
        final ChunkKey key = new ChunkKey(worldId, chunkX, chunkZ);
        if (!this.stagedFirstEditBaselines.containsKey(key) && this.stagedFirstEditBaselines.size() >= MAX_STAGED_CHUNKS) {
            this.stagedDrops.incrementAndGet();
            return false;
        }
        final CompactVoxelChunk compact = CompactVoxelChunk.compress(preMutationSections);
        if (this.stagedFirstEditBaselines.putIfAbsent(key, compact) == null) {
            this.stagedCompactBytes.addAndGet(compact.estimatedBytes());
            maybeSchedulePressureFlush();
            return true;
        }
        return false;
    }

    /**
     * Drains and commits pending dirty {@code .lca} chunk keys belonging to {@code worldId} before
     * that world's {@link LcaRegionStorageProvider} closes during server shutdown ({@code S-002},
     * {@code S-005}).
     */
    public int flushDirtyChunksForWorldOffTick(
        final String worldId,
        final LcpArchiveEngine.BaseChunkVoxelProvider provider
    ) {
        if (!this.active || worldId == null || provider == null || this.stagedDirtyChunks.isEmpty()) {
            return 0;
        }
        final List<ChunkKey> keys = new ArrayList<>();
        for (final ChunkKey key : List.copyOf(this.stagedDirtyChunks.keySet())) {
            if (worldId.equals(key.worldId()) && this.stagedDirtyChunks.remove(key) != null) {
                keys.add(key);
            }
        }
        if (keys.isEmpty()) {
            return 0;
        }
        keys.sort(REGION_LOCALITY_ORDER);
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = this.engine;
            if (!this.active || eng == null) {
                return 0;
            }
            int committedCount = 0;
            try {
                final LcpArchiveEngine.EpochBuilder builder = eng.beginEpoch(System.currentTimeMillis(), EpochTier.HOT);
                for (final ChunkKey key : keys) {
                    final int[][] sections = provider.readLiveChunkVoxels(key.worldId(), key.chunkX(), key.chunkZ());
                    if (sections != null) {
                        builder.putChunkVoxels(key.worldId(), key.chunkX(), key.chunkZ(), sections);
                        markChunkEnrolled(key);
                        committedCount++;
                    }
                }
                if (committedCount > 0) {
                    final EpochSnapshot committed = builder.commit();
                    this.lastMaterializedEpochWallMs = Math.max(
                        this.lastMaterializedEpochWallMs,
                        committed.wallTimeMillis()
                    );
                    recordCommittedEpochLocked(committed);
                }
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-PITR S-004] Failed draining dirty PITR chunks for closing world {}", worldId, ex);
            }
            return committedCount;
        }
    }

    /**
     * Atomically commits all currently staged chunks and layers into a new {@code LCP-ICD-1.0}
     * epoch checkpoint. Returns {@code null} if inactive or nothing is staged.
     */
    public @Nullable EpochSnapshot flushStagedEpochNow(
        final long wallTimeMillis,
        final EpochTier tier
    ) throws IOException {
        return flushStagedEpochCoCompressedNow(wallTimeMillis, tier, false, -1L);
    }

    /**
     * Commits staged chunks using the attached {@link StrictAuditElisionContext} (queried outside
     * {@code engineLock} to avoid cross-service lock nesting) so periodic Hot-tier flushes apply
     * {@code SUB-06} sparse Merkle elision whenever strict audit is active and compatible.
     */
    public @Nullable EpochSnapshot flushStagedEpochWithAuditContext(
        final long wallTimeMillis,
        final EpochTier tier
    ) throws IOException {
        long auditTick = -1L;
        final GoldLeafConfig.History.Snapshots cfg = this.activeConfig;
        final StrictAuditElisionContext ctx = this.strictAuditElisionContext;
        if (tier == EpochTier.HOT && cfg != null && cfg.hotElisionWithStrictAudit && ctx != null) {
            auditTick = ctx.currentStrictAuditTickIfEligible(cfg.hotRetentionHours);
        }
        return flushStagedEpochCoCompressedNow(wallTimeMillis, tier, auditTick > 0L, auditTick);
    }

    /**
     * Atomically commits staged chunks with optional {@code SUB-06} copy-on-first-edit baseline
     * enrollment and Hot-tier strict-{@code .lcau} Merkle-slab elision ({@code goldleaf-ADR-058}).
     */
    public @Nullable EpochSnapshot flushStagedEpochCoCompressedNow(
        final long wallTimeMillis,
        final EpochTier tier,
        final boolean strictAuditActive,
        final long currentAuditTick
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = this.engine;
            final GoldLeafConfig.History.Snapshots cfg = this.activeConfig;
            if (!this.active || eng == null) {
                return null;
            }
            if (this.stagedVoxels.isEmpty()
                && this.stagedDirtyChunks.isEmpty()
                && this.stagedFirstEditBaselines.isEmpty()
                && this.stagedLayerNbt.isEmpty()) {
                return null;
            }
            final Map<ChunkKey, CompactVoxelChunk> firstEditBatch = new LinkedHashMap<>();
            for (final ChunkKey key : List.copyOf(this.stagedFirstEditBaselines.keySet())) {
                final CompactVoxelChunk sec = this.stagedFirstEditBaselines.remove(key);
                if (sec != null) {
                    this.stagedCompactBytes.addAndGet(-sec.estimatedBytes());
                    firstEditBatch.put(key, sec);
                }
            }
            final Map<ChunkKey, CompactVoxelChunk> voxelBatch = new LinkedHashMap<>();
            for (final ChunkKey key : List.copyOf(this.stagedVoxels.keySet())) {
                final CompactVoxelChunk sec = this.stagedVoxels.remove(key);
                if (sec != null) {
                    this.stagedCompactBytes.addAndGet(-sec.estimatedBytes());
                    voxelBatch.put(key, sec);
                }
            }
            final List<ChunkKey> dirtyKeys = new ArrayList<>();
            for (final ChunkKey key : List.copyOf(this.stagedDirtyChunks.keySet())) {
                if (this.stagedDirtyChunks.remove(key) != null && !voxelBatch.containsKey(key)) {
                    dirtyKeys.add(key);
                }
            }
            dirtyKeys.sort(REGION_LOCALITY_ORDER);
            final Map<LayerKey, Map<String, byte[]>> nbtBatch = new LinkedHashMap<>();
            for (final LayerKey key : List.copyOf(this.stagedLayerNbt.keySet())) {
                final Map<String, byte[]> data = this.stagedLayerNbt.remove(key);
                if (data != null) {
                    nbtBatch.put(key, data);
                }
            }
            if (firstEditBatch.isEmpty() && voxelBatch.isEmpty() && dirtyKeys.isEmpty() && nbtBatch.isEmpty()) {
                return null;
            }

            // If copy-on-first-edit baselines exist, commit them first so T < T_first_edit captures exact pre-edit state.
            if (!firstEditBatch.isEmpty()) {
                final LcpArchiveEngine.EpochBuilder baseBuilder = eng.beginEpoch(Math.max(0L, wallTimeMillis - 1L), tier);
                if (currentAuditTick > 0L) {
                    baseBuilder.withAnchorTick(currentAuditTick - 1L);
                }
                boolean enrolledAny = false;
                for (final Map.Entry<ChunkKey, CompactVoxelChunk> e : firstEditBatch.entrySet()) {
                    if (baseBuilder.putCopyOnFirstEditBaselineIfUnenrolled(
                        e.getKey().worldId(), e.getKey().chunkX(), e.getKey().chunkZ(), e.getValue().expand()
                    )) {
                        markChunkEnrolled(e.getKey());
                        enrolledAny = true;
                    }
                }
                if (enrolledAny) {
                    final EpochSnapshot baseCommitted = baseBuilder.commit();
                    this.lastMaterializedEpochWallMs = Math.max(this.lastMaterializedEpochWallMs, baseCommitted.wallTimeMillis());
                    recordCommittedEpochLocked(baseCommitted);
                }
            }

            if (voxelBatch.isEmpty() && dirtyKeys.isEmpty() && nbtBatch.isEmpty()) {
                return this.latestCommittedEpochId > 0L ? eng.loadEpoch(this.latestCommittedEpochId) : null;
            }

            // Materialize at least one full checkpoint per warm-epoch-interval-minutes so sparse
            // servers always produce materialized Hot epochs eligible for Warm/Cold promotion.
            final long warmIntervalMs = cfg != null ? cfg.warmEpochIntervalMinutes * 60_000L : 3_600_000L;
            final boolean warmBoundaryDue = this.lastMaterializedEpochWallMs > 0L
                && wallTimeMillis - this.lastMaterializedEpochWallMs >= warmIntervalMs;
            final boolean elisionEnabled = tier == EpochTier.HOT
                && !warmBoundaryDue
                && cfg != null
                && cfg.hotElisionWithStrictAudit
                && strictAuditActive
                && currentAuditTick >= 0L;
            final int maxElisionVoxels = cfg != null
                ? cfg.hotElisionMaxVoxelsPerSection
                : LcpArchiveEngine.DEFAULT_HOT_ELISION_MAX_MUTATED_VOXELS_PER_SECTION;
            final EpochSnapshot prevSnap = elisionEnabled && this.latestCommittedEpochId > 0L
                ? eng.loadEpoch(this.latestCommittedEpochId)
                : null;

            final LcpArchiveEngine.EpochBuilder builder = eng.beginEpoch(wallTimeMillis, tier);
            if (currentAuditTick >= 0L) {
                builder.withAnchorTick(currentAuditTick);
            }
            int elidedInThisEpoch = 0;
            boolean wroteAnyVoxelChunk = false;
            for (final Map.Entry<ChunkKey, CompactVoxelChunk> e : voxelBatch.entrySet()) {
                final ChunkKey ck = e.getKey();
                final int[][] sections = e.getValue().expand();
                wroteAnyVoxelChunk = true;
                if (putOrElideVoxelChunkLocked(
                    eng, builder, prevSnap, ck, sections, elisionEnabled, maxElisionVoxels, currentAuditTick
                )) {
                    elidedInThisEpoch++;
                }
            }
            final LcpArchiveEngine.BaseChunkVoxelProvider baseProvider = this.liveBaseChunkProvider;
            if (!dirtyKeys.isEmpty() && baseProvider != null) {
                for (final ChunkKey ck : dirtyKeys) {
                    final int[][] sections;
                    try {
                        sections = baseProvider.readLiveChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ());
                    } catch (final IOException ex) {
                        LOGGER.warn(
                            "[GoldLeaf-PITR S-004] Failed reading dirty .lca chunk {} ({},{}) during epoch flush",
                            ck.worldId(), ck.chunkX(), ck.chunkZ(), ex
                        );
                        continue;
                    }
                    if (sections == null) {
                        continue;
                    }
                    wroteAnyVoxelChunk = true;
                    if (putOrElideVoxelChunkLocked(
                        eng, builder, prevSnap, ck, sections, elisionEnabled, maxElisionVoxels, currentAuditTick
                    )) {
                        elidedInThisEpoch++;
                    }
                }
            }
            final EpochSnapshot prevLayerSnap = !nbtBatch.isEmpty() && this.latestCommittedEpochId > 0L
                ? (prevSnap != null ? prevSnap : eng.loadEpoch(this.latestCommittedEpochId))
                : null;
            for (final Map.Entry<LayerKey, Map<String, byte[]>> e : nbtBatch.entrySet()) {
                final LayerKey k = e.getKey();
                Map<String, byte[]> payload = e.getValue();
                if (prevLayerSnap != null
                    && (k.layerId() == LcpArchiveFormat.LAYER_ENTITY_POI
                        || k.layerId() == LcpArchiveFormat.LAYER_PLAYERDATA)) {
                    final Map<String, byte[]> prior = eng.checkoutLayerNbt(
                        k.layerId(), k.worldId(), k.rx(), k.rz(), k.localIdx(), prevLayerSnap
                    );
                    if (prior != null && !prior.isEmpty()) {
                        final Map<String, byte[]> merged = new LinkedHashMap<>(prior);
                        merged.putAll(payload);
                        payload = merged;
                    }
                }
                builder.putLayerNbt(k.layerId(), k.worldId(), k.rx(), k.rz(), k.localIdx(), payload);
            }
            if (!wroteAnyVoxelChunk && nbtBatch.isEmpty()) {
                return this.latestCommittedEpochId > 0L ? eng.loadEpoch(this.latestCommittedEpochId) : null;
            }
            final EpochSnapshot committed = builder.commit();
            if (elidedInThisEpoch == 0 && wroteAnyVoxelChunk) {
                this.lastMaterializedEpochWallMs = Math.max(this.lastMaterializedEpochWallMs, wallTimeMillis);
            }
            if (currentAuditTick >= 0L) {
                this.epochAuditTicks.put(committed.epochId(), currentAuditTick);
            }
            recordCommittedEpochLocked(committed);
            return committed;
        }
    }

    private boolean putOrElideVoxelChunkLocked(
        final LcpArchiveEngine eng,
        final LcpArchiveEngine.EpochBuilder builder,
        final @Nullable EpochSnapshot prevSnap,
        final ChunkKey ck,
        final int[][] sections,
        final boolean elisionEnabled,
        final int maxElisionVoxels,
        final long currentAuditTick
    ) throws IOException {
        if (elisionEnabled && prevSnap != null && builder.hasChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ())) {
            final long prevRootId = eng.resolveChunkRootId(prevSnap, ck.worldId(), ck.chunkX(), ck.chunkZ());
            if (prevRootId > 0L) {
                final int[][] prevSections = eng.checkoutChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ(), prevSnap);
                if (io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine.shouldElideHotChunk(
                    prevSections, sections, true, maxElisionVoxels
                )) {
                    builder.putChunkVoxelsElidedToAudit(ck.worldId(), ck.chunkX(), ck.chunkZ(), currentAuditTick);
                    this.hotChunksElidedTotal.incrementAndGet();
                    return true;
                }
            }
        }
        builder.putChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ(), sections);
        markChunkEnrolled(ck);
        return false;
    }

    /**
     * Commits an automatic pre-operation undo checkpoint bound to {@code undoId} so any live
     * {@code rewind} or {@code rollback} is itself reversible via {@code /goldleaf history undo}
     * ({@code PITR-07}).
     */
    public EpochSnapshot commitUndoCheckpoint(
        final UUID undoId,
        final String worldId,
        final Map<Long, int[][]> preOpChunksByChunkKey,
        final long wallTimeMillis
    ) throws IOException {
        Objects.requireNonNull(undoId, "undoId");
        Objects.requireNonNull(worldId, "worldId");
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = requireEngineLocked();
            final LcpArchiveEngine.EpochBuilder builder = eng.beginEpoch(wallTimeMillis, EpochTier.HOT);
            for (final Map.Entry<Long, int[][]> e : preOpChunksByChunkKey.entrySet()) {
                final long packed = e.getKey();
                final int cx = (int) packed;
                final int cz = (int) (packed >>> 32);
                builder.putChunkVoxels(worldId, cx, cz, e.getValue());
            }
            final EpochSnapshot snap = builder.commit();
            this.undoEpochIndex.put(undoId, snap.epochId());
            persistUndoEpochsLocked();
            recordCommittedEpochLocked(snap);
            return snap;
        }
    }

    public @Nullable Long resolveUndoEpochId(final UUID undoId) {
        return this.undoEpochIndex.get(undoId);
    }

    /** Atomically persists the canonical {@code state-palette.tsv} manifest into the snapshot archive. */
    public void writeStatePaletteManifest(final Map<Integer, String> idToSpec) {
        final Path root = this.archiveRoot;
        if (!this.active || root == null || idToSpec == null || idToSpec.isEmpty()) {
            return;
        }
        try {
            LcaPitrCli.writeStatePalette(root, idToSpec);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed writing state-palette.tsv under {}", root, ex);
        }
    }

    /** Computes the block bounding box covered by {@code targetEpochId} in {@code worldId}, or {@code null}. */
    public int @Nullable [] resolveEpochBlockBounds(final String worldId, final long targetEpochId) throws IOException {
        synchronized (this.engineLock) {
            final EpochSnapshot snap = requireEngineLocked().loadEpoch(targetEpochId);
            int minCx = Integer.MAX_VALUE;
            int maxCx = Integer.MIN_VALUE;
            int minCz = Integer.MAX_VALUE;
            int maxCz = Integer.MIN_VALUE;
            for (final CoordKey key : snap.entries().keySet()) {
                if (key.layerId() != LcpArchiveFormat.LAYER_VOXEL || !worldId.equals(key.worldId())) {
                    continue;
                }
                final int cx = (key.rx() << 5) | (key.localIdx() & 31);
                final int cz = (key.rz() << 5) | ((key.localIdx() >>> 5) & 31);
                if (cx < minCx) {
                    minCx = cx;
                }
                if (cx > maxCx) {
                    maxCx = cx;
                }
                if (cz < minCz) {
                    minCz = cz;
                }
                if (cz > maxCz) {
                    maxCz = cz;
                }
            }
            if (minCx > maxCx) {
                return null;
            }
            return new int[]{minCx << 4, -64, minCz << 4, (maxCx << 4) + 15, 319, (maxCz << 4) + 15};
        }
    }

    private void loadUndoEpochs(final Path root) {
        this.undoEpochIndex.clear();
        final Path file = root.resolve(UNDO_EPOCHS_FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                final int tab = line.indexOf('\t');
                if (tab <= 0 || tab + 1 >= line.length()) {
                    continue;
                }
                try {
                    final UUID id = UUID.fromString(line.substring(0, tab).trim());
                    final long epochId = Long.parseLong(line.substring(tab + 1).trim());
                    this.undoEpochIndex.put(id, epochId);
                } catch (final IllegalArgumentException ex) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Ignoring malformed undo-epoch line in {}", file, ex);
                }
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed loading persisted undo epochs from {}", file, ex);
        }
    }

    private void persistUndoEpochsLocked() {
        final Path root = this.archiveRoot;
        if (root == null) {
            return;
        }
        try {
            Files.createDirectories(root);
            final StringBuilder sb = new StringBuilder(this.undoEpochIndex.size() * 48);
            for (final Map.Entry<UUID, Long> e : this.undoEpochIndex.entrySet()) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            final Path tmp = root.resolve(UNDO_EPOCHS_FILE_NAME + ".tmp");
            final Path dest = root.resolve(UNDO_EPOCHS_FILE_NAME);
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException fallback) {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed persisting undo epochs under {}", root, ex);
        }
    }

    /** Lists all committed snapshots in ascending epoch order. */
    public List<EpochSnapshot> listSnapshots() throws IOException {
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = requireEngineLocked();
            final List<Long> ids = eng.listEpochIds();
            final List<EpochSnapshot> out = new ArrayList<>(ids.size());
            for (final long id : ids) {
                final EpochSnapshot snap = eng.loadEpoch(id);
                if (snap.secDedRepairsOnLoad() > 0) {
                    this.secDedRepairsTotal.addAndGet(snap.secDedRepairsOnLoad());
                }
                out.add(snap);
            }
            return out;
        }
    }

    /** Resolves the nearest committed epoch {@code <= targetWallTimeMillis} in {@code O(log E)}, or {@code null}. */
    public @Nullable EpochSnapshot resolveSnapshotAtOrBefore(final long targetWallTimeMillis) throws IOException {
        synchronized (this.engineLock) {
            final EpochSnapshot snap = requireEngineLocked().resolveSnapshotAtOrBeforeWallTime(targetWallTimeMillis);
            if (snap != null && snap.secDedRepairsOnLoad() > 0) {
                this.secDedRepairsTotal.addAndGet(snap.secDedRepairsOnLoad());
            }
            return snap;
        }
    }

    /** Resolves the nearest tick-stamped committed epoch {@code <= targetTick} in {@code O(log E)}, or {@code null}. */
    public @Nullable EpochSnapshot resolveSnapshotAtOrBeforeTick(final long targetTick) throws IOException {
        synchronized (this.engineLock) {
            final EpochSnapshot snap = requireEngineLocked().resolveSnapshotAtOrBeforeTick(targetTick);
            if (snap != null && snap.secDedRepairsOnLoad() > 0) {
                this.secDedRepairsTotal.addAndGet(snap.secDedRepairsOnLoad());
            }
            return snap;
        }
    }

    /** Resolves the UTC wall-clock timestamp for {@code epochId} in {@code O(1)} without disk I/O, or {@code -1L}. */
    public long resolveEpochWallTime(final long epochId) {
        if (!this.active) {
            return -1L;
        }
        synchronized (this.engineLock) {
            if (!this.active || this.engine == null) {
                return -1L;
            }
            final var entry = this.engine.findIndexEntry(epochId);
            return entry != null ? entry.wallTimeMillis() : -1L;
        }
    }

    /** Loads {@code epochId} in {@code O(1)} index check + single map read, or returns {@code null} if absent. */
    public @Nullable EpochSnapshot loadEpochIfPresent(final long epochId) throws IOException {
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = requireEngineLocked();
            if (eng.findIndexEntry(epochId) == null) {
                return null;
            }
            final EpochSnapshot snap = eng.loadEpoch(epochId);
            if (snap.secDedRepairsOnLoad() > 0) {
                this.secDedRepairsTotal.addAndGet(snap.secDedRepairsOnLoad());
            }
            return snap;
        }
    }

    /** Checks out Layer 0 voxels for {@code (worldId, chunkX, chunkZ)} at {@code epochId}. */
    public int @Nullable [][] checkoutChunkVoxels(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long epochId
    ) throws IOException {
        synchronized (this.engineLock) {
            return requireEngineLocked().checkoutChunkVoxels(worldId, chunkX, chunkZ, epochId);
        }
    }

    /** Loads a single {@link EpochSnapshot} metadata map for {@code epochId}. */
    public EpochSnapshot loadEpoch(final long epochId) throws IOException {
        synchronized (this.engineLock) {
            return requireEngineLocked().loadEpoch(epochId);
        }
    }

    /** Checks out Layer 0 voxels from an already-loaded {@link EpochSnapshot} without re-reading the map file. */
    public int @Nullable [][] checkoutChunkVoxels(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final EpochSnapshot snapshot
    ) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        synchronized (this.engineLock) {
            return requireEngineLocked().checkoutChunkVoxels(worldId, chunkX, chunkZ, snapshot);
        }
    }

    /**
     * Checks out Layer 0 voxels from {@code snapshot}, falling back to {@link #liveBaseChunkProvider()}
     * for untouched chunks under {@code SUB-06} copy-on-first-edit anchoring.
     */
    public int @Nullable [][] checkoutChunkVoxelsWithBaseFallback(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final EpochSnapshot snapshot
    ) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        final LcpArchiveEngine.BaseChunkVoxelProvider baseProvider = this.liveBaseChunkProvider;
        synchronized (this.engineLock) {
            return requireEngineLocked().checkoutChunkVoxelsWithBaseFallback(
                worldId, chunkX, chunkZ, snapshot, baseProvider
            );
        }
    }

    /**
     * Checks out Layer 0 voxels from {@code snapshot}, resolving materialized {@code .lcp} chunks,
     * untouched {@code copy-on-first-edit} chunks via {@link #liveBaseChunkProvider()}, and
     * Hot-tier strict-{@code .lcau} elided chunks via {@link ElidedEpochChunkResolver} outside
     * {@code engineLock} ({@code goldleaf-ADR-058} {@code SUB-06}, zero AB-BA lock nesting).
     */
    public int @Nullable [][] checkoutChunkVoxelsResolved(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final EpochSnapshot snapshot,
        final int minSectionY
    ) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        final LcpArchiveEngine.BaseChunkVoxelProvider baseProvider = this.liveBaseChunkProvider;
        final LcpArchiveEngine pitrEng;
        try {
            synchronized (this.engineLock) {
                final LcpArchiveEngine eng = requireEngineLocked();
                return eng.checkoutChunkVoxelsWithBaseFallback(worldId, chunkX, chunkZ, snapshot, baseProvider);
            }
        } catch (final LcpArchiveFormat.LcpCorruptionException elidedEx) {
            final ElidedEpochChunkResolver resolver = this.elidedEpochChunkResolver;
            pitrEng = this.engine;
            if (resolver == null || pitrEng == null || !this.active) {
                throw elidedEx;
            }
            final var entry = pitrEng.resolveChunkVoxelEntry(snapshot, worldId, chunkX, chunkZ);
            if (entry == null || !LcpArchiveEngine.isVoxelEntryElidedToAudit(entry)) {
                throw elidedEx;
            }
            final long parentAnchorTick = auditTickForEpoch(snapshot.parentEpochId());
            final int[][] resolved = resolver.resolveElidedChunkOffTick(
                pitrEng, worldId, chunkX, chunkZ, snapshot, parentAnchorTick, minSectionY, baseProvider
            );
            if (resolved == null) {
                throw elidedEx;
            }
            return resolved;
        }
    }

    /**
     * Checks out Layer 0 voxels at {@code epochId}, resolving materialized {@code .lcp} chunks,
     * untouched {@code copy-on-first-edit} chunks, and Hot-tier strict-{@code .lcau} elided chunks
     * ({@code goldleaf-ADR-058} {@code SUB-06}).
     */
    public int @Nullable [][] checkoutChunkVoxelsResolved(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long epochId,
        final int minSectionY
    ) throws IOException {
        final EpochSnapshot snapshot = loadEpoch(epochId);
        return checkoutChunkVoxelsResolved(worldId, chunkX, chunkZ, snapshot, minSectionY);
    }

    /** Checks out Layer 1..3 dictionary-coded NBT map at {@code epochId}. */
    public @Nullable Map<String, byte[]> checkoutLayerNbt(
        final int layerId,
        final String worldId,
        final int rx,
        final int rz,
        final int localIdx,
        final long epochId
    ) throws IOException {
        synchronized (this.engineLock) {
            return requireEngineLocked().checkoutLayerNbt(layerId, worldId, rx, rz, localIdx, epochId);
        }
    }

    /** Checks out Layer 1..3 dictionary-coded NBT map from an already-loaded {@link EpochSnapshot}. */
    public @Nullable Map<String, byte[]> checkoutLayerNbt(
        final int layerId,
        final String worldId,
        final int rx,
        final int rz,
        final int localIdx,
        final EpochSnapshot snapshot
    ) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        synchronized (this.engineLock) {
            return requireEngineLocked().checkoutLayerNbt(layerId, worldId, rx, rz, localIdx, snapshot);
        }
    }

    /**
     * Lock-free RAM peek for staged intra-epoch chunk voxels not yet flushed to disk
     * ({@code goldleaf-ADR-044}, {@code S-005}).
     */
    public int @Nullable [][] peekStagedChunkVoxels(
        final String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        if (!this.active || worldId == null) {
            return null;
        }
        final CompactVoxelChunk compact = this.stagedVoxels.get(new ChunkKey(worldId, chunkX, chunkZ));
        return compact != null ? compact.expand() : null;
    }

    /** Reference-counted epoch pin protecting an open {@code TemporalWorldView} from compaction ({@code S-002}). */
    public void pinEpoch(final long epochId) {
        if (epochId <= 0L) {
            return;
        }
        this.activeViewPins.compute(epochId, (ignored, count) -> {
            if (count == null) {
                return new AtomicInteger(1);
            }
            count.incrementAndGet();
            return count;
        });
    }

    /** Releases one reference-counted epoch pin previously acquired via {@link #pinEpoch(long)} ({@code S-002}). */
    public void unpinEpoch(final long epochId) {
        if (epochId <= 0L) {
            return;
        }
        this.activeViewPins.computeIfPresent(epochId, (ignored, count) -> count.decrementAndGet() <= 0 ? null : count);
    }

    /** Returns an immutable snapshot of epoch IDs currently pinned by open temporal views. */
    public Set<Long> activePinnedEpochIds() {
        return Set.copyOf(this.activeViewPins.keySet());
    }

    /** Returns total active temporal view pin references across all epochs. */
    public int activePinnedEpochCount() {
        int total = 0;
        for (final AtomicInteger count : this.activeViewPins.values()) {
            total += Math.max(0, count.get());
        }
        return total;
    }

    /** Runs tiered Hot -> Warm -> Cold retention rollover and mark-and-sweep compaction. */
    public LcpCompactor.CompactionReport compactNow(
        final long nowWallTimeMillis,
        final Set<Long> pinnedEpochIds
    ) throws IOException {
        return compactNow(nowWallTimeMillis, pinnedEpochIds, null);
    }

    /**
     * Runs tiered Hot -> Warm (1h star-reverse diff) -> Cold (24h Merkle anchor) interval-folding
     * compaction with optional audit-elided chunk materialization.
     */
    public LcpCompactor.CompactionReport compactNow(
        final long nowWallTimeMillis,
        final Set<Long> pinnedEpochIds,
        final LcpCompactor.@Nullable ElidedChunkResolver elidedResolver
    ) throws IOException {
        synchronized (this.engineLock) {
            final Set<Long> mergedPins = new HashSet<>();
            if (pinnedEpochIds != null) {
                mergedPins.addAll(pinnedEpochIds);
            }
            mergedPins.addAll(this.activeViewPins.keySet());
            final LcpArchiveEngine eng = requireEngineLocked();
            final LcpCompactor.CompactionReport report = eng.compact(nowWallTimeMillis, mergedPins, elidedResolver);
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            return report;
        }
    }

    /** Runs full {@code SEC-DED} + {@code CRC-32C} verification and updates telemetry counters. */
    public LcpArchiveEngine.VerifyReport verifyArchive() throws IOException {
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = requireEngineLocked();
            final LcpArchiveEngine.VerifyReport report = eng.verify();
            this.secDedRepairsTotal.addAndGet(report.secDedRepairs());
            this.quarantineFaultsTotal.addAndGet(report.faults().size());
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            return report;
        }
    }

    /** Exposes the underlying {@link LcpArchiveEngine} for ADR-055 state-linked elision. */
    public @Nullable LcpArchiveEngine engineForAuditLink() {
        return this.engine;
    }

    /**
     * Returns current operational status for {@code /goldleaf history status} in {@code O(1)}
     * without acquiring {@code engineLock} or scanning disk ({@code S-005}).
     */
    public StatusSummary statusSummary() {
        final Path root = this.archiveRoot;
        final GoldLeafConfig.History.Snapshots cfg = this.activeConfig;
        final long capBytes = cfg != null ? (long) cfg.maxArchiveGb * 1024L * 1024L * 1024L : 0L;
        final long totalStaged = (long) this.stagedVoxels.size() + this.stagedDirtyChunks.size();
        if (!this.active || root == null) {
            return new StatusSummary(
                this.activeMode, false, root, 0, 0L, capBytes, 0L, 0L,
                totalStaged, this.stagedDrops.get(),
                this.secDedRepairsTotal.get(), this.quarantineFaultsTotal.get()
            );
        }
        final CachedArchiveStats stats = this.cachedArchiveStats;
        return new StatusSummary(
            this.activeMode,
            true,
            root,
            stats.epochCount(),
            stats.bytesUsed(),
            capBytes,
            stats.oldestWallTimeMs(),
            stats.newestWallTimeMs(),
            totalStaged,
            this.stagedDrops.get(),
            this.secDedRepairsTotal.get(),
            this.quarantineFaultsTotal.get()
        );
    }

    /** Deterministically drains staged data, stops worker pool, and closes locks ({@code S-002}). */
    public synchronized void shutdown() {
        shutdownInternal();
    }

    @Override
    public void close() {
        shutdown();
    }

    private void shutdownInternal() {
        this.active = false;
        this.activeMode = "disabled";
        final ScheduledExecutorService exec = this.scheduler;
        this.scheduler = null;
        this.workerRunning.set(false);
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5L, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            }
        }
        synchronized (this.engineLock) {
            final LcpArchiveEngine eng = this.engine;
            this.engine = null;
            if (eng != null) {
                try {
                    if (!this.stagedFirstEditBaselines.isEmpty()) {
                        final LcpArchiveEngine.EpochBuilder baseBuilder = eng.beginEpoch(
                            Math.max(0L, System.currentTimeMillis() - 1L), EpochTier.HOT
                        );
                        boolean enrolledAny = false;
                        for (final Map.Entry<ChunkKey, CompactVoxelChunk> e : this.stagedFirstEditBaselines.entrySet()) {
                            if (baseBuilder.putCopyOnFirstEditBaselineIfUnenrolled(
                                e.getKey().worldId(), e.getKey().chunkX(), e.getKey().chunkZ(), e.getValue().expand()
                            )) {
                                enrolledAny = true;
                            }
                        }
                        if (enrolledAny) {
                            baseBuilder.commit();
                        }
                    }
                    if (!this.stagedVoxels.isEmpty() || !this.stagedDirtyChunks.isEmpty() || !this.stagedLayerNbt.isEmpty()) {
                        final LcpArchiveEngine.EpochBuilder b = eng.beginEpoch(System.currentTimeMillis(), EpochTier.HOT);
                        boolean hasData = false;
                        for (final Map.Entry<ChunkKey, CompactVoxelChunk> e : this.stagedVoxels.entrySet()) {
                            b.putChunkVoxels(e.getKey().worldId(), e.getKey().chunkX(), e.getKey().chunkZ(), e.getValue().expand());
                            hasData = true;
                        }
                        final LcpArchiveEngine.BaseChunkVoxelProvider baseProvider = this.liveBaseChunkProvider;
                        if (baseProvider != null && !this.stagedDirtyChunks.isEmpty()) {
                            final List<ChunkKey> remaining = new ArrayList<>(this.stagedDirtyChunks.keySet());
                            remaining.sort(REGION_LOCALITY_ORDER);
                            for (final ChunkKey ck : remaining) {
                                if (this.stagedVoxels.containsKey(ck)) {
                                    continue;
                                }
                                final int[][] sections = baseProvider.readLiveChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ());
                                if (sections != null) {
                                    b.putChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ(), sections);
                                    hasData = true;
                                }
                            }
                        }
                        for (final Map.Entry<LayerKey, Map<String, byte[]>> e : this.stagedLayerNbt.entrySet()) {
                            final LayerKey k = e.getKey();
                            b.putLayerNbt(k.layerId(), k.worldId(), k.rx(), k.rz(), k.localIdx(), e.getValue());
                            hasData = true;
                        }
                        if (hasData) {
                            b.commit();
                        }
                    }
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Shutdown final epoch flush failed", ex);
                } finally {
                    this.stagedVoxels.clear();
                    this.stagedDirtyChunks.clear();
                    this.stagedFirstEditBaselines.clear();
                    this.stagedCompactBytes.set(0L);
                    this.asyncPressureFlushPending.set(false);
                    this.enrolledChunks.clear();
                    this.stagedLayerNbt.clear();
                    this.epochAuditTicks.clear();
                    this.lastWorldMetaFingerprint.clear();
                    try {
                        eng.close();
                    } catch (final IOException ex) {
                        LOGGER.warn("[GoldLeaf-PITR S-002] Failed closing LcpArchiveEngine cleanly", ex);
                    }
                }
            }
        }
        this.archiveRoot = null;
        this.activeConfig = null;
        this.latestCommittedSnapshot = null;
        this.latestCommittedEpochId = 0L;
        this.lastMaterializedEpochWallMs = 0L;
        this.cachedArchiveStats = CachedArchiveStats.EMPTY;
        this.activeViewPins.clear();
        io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
    }

    private void recordCommittedEpochLocked(final EpochSnapshot committed) {
        final long committedEpochId = committed.epochId();
        final long previousEpochId = this.latestCommittedEpochId;
        this.latestCommittedSnapshot = committed;
        this.latestCommittedEpochId = committedEpochId;
        final CachedArchiveStats prev = this.cachedArchiveStats;
        final long wallMs = committed.wallTimeMillis();
        final int nextCount = prev.epochCount() + 1;
        final long nextOldest = prev.epochCount() <= 0 ? wallMs : Math.min(prev.oldestWallTimeMs(), wallMs);
        final long nextNewest = prev.epochCount() <= 0 ? wallMs : Math.max(prev.newestWallTimeMs(), wallMs);
        this.cachedArchiveStats = new CachedArchiveStats(
            nextCount, safeDirectorySizeBytes(this.archiveRoot), nextOldest, nextNewest
        );
        final EpochCommitListener listener = this.epochCommitListener;
        if (listener != null) {
            try {
                listener.onEpochCommitted(previousEpochId, committedEpochId);
            } catch (final RuntimeException ex) {
                LOGGER.warn("[GoldLeaf-PITR S-004] Epoch commit listener threw on epoch {}", committedEpochId, ex);
            }
        }
    }

    private void refreshCachedArchiveStatsLocked(final LcpArchiveEngine eng, final @Nullable Path root) {
        try {
            final List<Long> ids = eng.listEpochIds();
            final int count = ids.size();
            long oldest = 0L;
            long newest = 0L;
            if (!ids.isEmpty()) {
                final EpochSnapshot first = eng.loadEpoch(ids.get(0));
                if (first.secDedRepairsOnLoad() > 0) {
                    this.secDedRepairsTotal.addAndGet(first.secDedRepairsOnLoad());
                }
                oldest = first.wallTimeMillis();
                if (ids.size() == 1) {
                    newest = oldest;
                    this.latestCommittedSnapshot = first;
                } else {
                    final EpochSnapshot last = eng.loadEpoch(ids.get(ids.size() - 1));
                    if (last.secDedRepairsOnLoad() > 0) {
                        this.secDedRepairsTotal.addAndGet(last.secDedRepairsOnLoad());
                    }
                    newest = last.wallTimeMillis();
                    this.latestCommittedSnapshot = last;
                }
            } else {
                this.latestCommittedSnapshot = null;
            }
            this.cachedArchiveStats = new CachedArchiveStats(count, safeDirectorySizeBytes(root), oldest, newest);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed refreshing cached snapshot status summary", ex);
        }
    }

    private static long safeDirectorySizeBytes(final @Nullable Path root) {
        if (root == null) {
            return 0L;
        }
        try {
            return directorySizeBytes(root);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Failed computing snapshot archive size", ex);
            return 0L;
        }
    }

    private void scheduledFlushAndCompactSafe() {
        if (!this.active || !this.workerRunning.get()) {
            return;
        }
        try {
            final java.util.function.Supplier<@Nullable Path> rootSup = this.worldRootDirSupplier;
            if (rootSup != null) {
                captureWorldMetaOffTick(rootSup.get());
            }
            final long now = System.currentTimeMillis();
            flushStagedEpochWithAuditContext(now, EpochTier.HOT);
            compactNow(now, Set.of());
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-PITR S-004] Scheduled snapshot epoch commit/compaction failed", t);
        }
    }

    private LcpArchiveEngine requireEngineLocked() throws IOException {
        final LcpArchiveEngine eng = this.engine;
        if (!this.active || eng == null) {
            throw new IOException("GoldLeaf PITR snapshots are not active");
        }
        return eng;
    }

    public static PitrConfig toPitrConfig(final GoldLeafConfig.History.Snapshots cfg) {
        return new PitrConfig(
            cfg.hotEpochIntervalSeconds,
            cfg.hotRetentionHours,
            cfg.warmEpochIntervalMinutes,
            cfg.warmRetentionDays,
            cfg.coldRetentionDays,
            cfg.maxArchiveGb,
            cfg.maxWriteMbps,
            cfg.flushBatchKb,
            cfg.segmentMaxMb,
            cfg.compactDeadRatio,
            ContainerPolicy.parse(cfg.defaultContainerPolicy)
        );
    }

    private static long directorySizeBytes(final Path root) throws IOException {
        if (!Files.exists(root)) {
            return 0L;
        }
        final AtomicLong sum = new AtomicLong();
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                try {
                    sum.addAndGet(Files.size(p));
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Failed reading snapshot archive file size for {}", p, ex);
                }
            });
        }
        return sum.get();
    }
}
