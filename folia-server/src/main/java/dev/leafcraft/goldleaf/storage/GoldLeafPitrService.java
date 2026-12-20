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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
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
    private static final GoldLeafPitrService GLOBAL = new GoldLeafPitrService();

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

    private final Object engineLock = new Object();
    private final ConcurrentHashMap<ChunkKey, int[][]> stagedVoxels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ChunkKey, int[][]> stagedFirstEditBaselines = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<LayerKey, Map<String, byte[]>> stagedLayerNbt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> undoEpochIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> epochAuditTicks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicInteger> activeViewPins = new ConcurrentHashMap<>();
    private final AtomicLong stagedDrops = new AtomicLong();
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
    private volatile CachedArchiveStats cachedArchiveStats = CachedArchiveStats.EMPTY;
    private volatile @Nullable EpochCommitListener epochCommitListener;
    private volatile LcpArchiveEngine.@Nullable BaseChunkVoxelProvider liveBaseChunkProvider;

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
     * Reconfigures this service from {@link GoldLeafConfig}, failing closed if
     * {@code storageDaemonOwnsArchive} is {@code true} alongside local standalone writing
     * ({@code PITR-05}, {@code S-004}).
     */
    @SuppressWarnings("java:S2095") // opened LcpArchiveEngine ownership transfers to this.engine (closed on shutdown)
    public synchronized void configure(
        final @Nullable GoldLeafConfig config,
        final Path baseDir,
        final boolean storageDaemonOwnsArchive
    ) throws IOException {
        Objects.requireNonNull(baseDir, "baseDir");
        shutdownInternal();

        if (config == null || config.history == null || config.history.snapshots == null
            || !config.history.snapshots.enabled) {
            this.activeMode = storageDaemonOwnsArchive ? "storage-daemon" : "disabled";
            this.active = false;
            io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
            return;
        }

        final GoldLeafConfig.History.Snapshots snapCfg = config.history.snapshots;
        if (storageDaemonOwnsArchive) {
            throw new IllegalStateException(
                "GoldLeaf PITR dual-writer conflict: storage-daemon owns snapshots while "
                    + "history.snapshots.enabled=true in standalone JVM (PITR-05, S-004)"
            );
        }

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
                flushStagedEpochNow(System.currentTimeMillis(), EpochTier.HOT);
            }

            @Override
            public void afterWake() {
                // Append-only engine remains open and ready on wake.
            }
        });
    }

    /**
     * Non-blocking post-flush tap invoked strictly on off-tick I/O workers ({@code S-005}).
     * Coalesces intra-epoch writes per chunk so transient churn collapses before hitting disk.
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
        if (!this.stagedVoxels.containsKey(key) && this.stagedVoxels.size() >= MAX_STAGED_CHUNKS) {
            this.stagedDrops.incrementAndGet();
            return false;
        }
        this.stagedVoxels.put(key, sections);
        return true;
    }

    /** Stages Layer 1..3 lossless dictionary-coded NBT payloads (block entities, entities, playerdata). */
    public boolean stageLayerNbtOffTick(
        final int layerId,
        final String worldId,
        final int rx,
        final int rz,
        final int localIdx,
        final Map<String, byte[]> entries
    ) {
        if (!this.active || worldId == null || entries == null) {
            return false;
        }
        this.stagedLayerNbt.put(new LayerKey(layerId, worldId, rx, rz, localIdx), new LinkedHashMap<>(entries));
        return true;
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
        return this.stagedFirstEditBaselines.putIfAbsent(key, preMutationSections) == null;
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
                && this.stagedFirstEditBaselines.isEmpty()
                && this.stagedLayerNbt.isEmpty()) {
                return null;
            }
            final Map<ChunkKey, int[][]> firstEditBatch = new LinkedHashMap<>();
            for (final ChunkKey key : List.copyOf(this.stagedFirstEditBaselines.keySet())) {
                final int[][] sec = this.stagedFirstEditBaselines.remove(key);
                if (sec != null) {
                    firstEditBatch.put(key, sec);
                }
            }
            final Map<ChunkKey, int[][]> voxelBatch = new LinkedHashMap<>();
            for (final ChunkKey key : List.copyOf(this.stagedVoxels.keySet())) {
                final int[][] sec = this.stagedVoxels.remove(key);
                if (sec != null) {
                    voxelBatch.put(key, sec);
                }
            }
            final Map<LayerKey, Map<String, byte[]>> nbtBatch = new LinkedHashMap<>();
            for (final LayerKey key : List.copyOf(this.stagedLayerNbt.keySet())) {
                final Map<String, byte[]> data = this.stagedLayerNbt.remove(key);
                if (data != null) {
                    nbtBatch.put(key, data);
                }
            }
            if (firstEditBatch.isEmpty() && voxelBatch.isEmpty() && nbtBatch.isEmpty()) {
                return null;
            }

            // If copy-on-first-edit baselines exist, commit them first so T < T_first_edit captures exact pre-edit state.
            if (!firstEditBatch.isEmpty()) {
                final LcpArchiveEngine.EpochBuilder baseBuilder = eng.beginEpoch(Math.max(0L, wallTimeMillis - 1L), tier);
                if (currentAuditTick > 0L) {
                    baseBuilder.withAnchorTick(currentAuditTick - 1L);
                }
                boolean enrolledAny = false;
                for (final Map.Entry<ChunkKey, int[][]> e : firstEditBatch.entrySet()) {
                    if (baseBuilder.putCopyOnFirstEditBaselineIfUnenrolled(
                        e.getKey().worldId(), e.getKey().chunkX(), e.getKey().chunkZ(), e.getValue()
                    )) {
                        enrolledAny = true;
                    }
                }
                if (enrolledAny) {
                    final EpochSnapshot baseCommitted = baseBuilder.commit();
                    recordCommittedEpochLocked(baseCommitted);
                }
            }

            if (voxelBatch.isEmpty() && nbtBatch.isEmpty()) {
                return this.latestCommittedEpochId > 0L ? eng.loadEpoch(this.latestCommittedEpochId) : null;
            }

            final boolean elisionEnabled = tier == EpochTier.HOT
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
            for (final Map.Entry<ChunkKey, int[][]> e : voxelBatch.entrySet()) {
                final ChunkKey ck = e.getKey();
                final int[][] sections = e.getValue();
                boolean elided = false;
                if (elisionEnabled && prevSnap != null && builder.hasChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ())) {
                    final long prevRootId = eng.resolveChunkRootId(prevSnap, ck.worldId(), ck.chunkX(), ck.chunkZ());
                    if (prevRootId > 0L) {
                        final int[][] prevSections = eng.checkoutChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ(), prevSnap);
                        if (io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine.shouldElideHotChunk(
                            prevSections, sections, true, maxElisionVoxels
                        )) {
                            builder.putChunkVoxelsElidedToAudit(ck.worldId(), ck.chunkX(), ck.chunkZ(), currentAuditTick);
                            this.hotChunksElidedTotal.incrementAndGet();
                            elided = true;
                        }
                    }
                }
                if (!elided) {
                    builder.putChunkVoxels(ck.worldId(), ck.chunkX(), ck.chunkZ(), sections);
                }
            }
            for (final Map.Entry<LayerKey, Map<String, byte[]>> e : nbtBatch.entrySet()) {
                final LayerKey k = e.getKey();
                builder.putLayerNbt(k.layerId(), k.worldId(), k.rx(), k.rz(), k.localIdx(), e.getValue());
            }
            final EpochSnapshot committed = builder.commit();
            if (currentAuditTick >= 0L) {
                this.epochAuditTicks.put(committed.epochId(), currentAuditTick);
            }
            recordCommittedEpochLocked(committed);
            return committed;
        }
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
        return this.stagedVoxels.get(new ChunkKey(worldId, chunkX, chunkZ));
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
        if (!this.active || root == null) {
            return new StatusSummary(
                this.activeMode, false, root, 0, 0L, capBytes, 0L, 0L,
                this.stagedVoxels.size(), this.stagedDrops.get(),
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
            this.stagedVoxels.size(),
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
                    if (!this.stagedVoxels.isEmpty() || !this.stagedLayerNbt.isEmpty()) {
                        final LcpArchiveEngine.EpochBuilder b = eng.beginEpoch(System.currentTimeMillis(), EpochTier.HOT);
                        for (final Map.Entry<ChunkKey, int[][]> e : this.stagedVoxels.entrySet()) {
                            b.putChunkVoxels(e.getKey().worldId(), e.getKey().chunkX(), e.getKey().chunkZ(), e.getValue());
                        }
                        for (final Map.Entry<LayerKey, Map<String, byte[]>> e : this.stagedLayerNbt.entrySet()) {
                            final LayerKey k = e.getKey();
                            b.putLayerNbt(k.layerId(), k.worldId(), k.rx(), k.rz(), k.localIdx(), e.getValue());
                        }
                        b.commit();
                    }
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-PITR S-004] Shutdown final epoch flush failed", ex);
                } finally {
                    this.stagedVoxels.clear();
                    this.stagedFirstEditBaselines.clear();
                    this.stagedLayerNbt.clear();
                    this.epochAuditTicks.clear();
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
        this.latestCommittedEpochId = 0L;
        this.cachedArchiveStats = CachedArchiveStats.EMPTY;
        this.activeViewPins.clear();
        io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
    }

    private void recordCommittedEpochLocked(final EpochSnapshot committed) {
        final long committedEpochId = committed.epochId();
        final long previousEpochId = this.latestCommittedEpochId;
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
                } else {
                    final EpochSnapshot last = eng.loadEpoch(ids.get(ids.size() - 1));
                    if (last.secDedRepairsOnLoad() > 0) {
                        this.secDedRepairsTotal.addAndGet(last.secDedRepairsOnLoad());
                    }
                    newest = last.wallTimeMillis();
                }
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
            final long now = System.currentTimeMillis();
            flushStagedEpochNow(now, EpochTier.HOT);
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
