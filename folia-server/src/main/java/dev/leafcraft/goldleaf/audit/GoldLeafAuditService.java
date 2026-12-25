package dev.leafcraft.goldleaf.audit;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.lifecycle.HibernationLifecycleSpi;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.storage.GoldLeafPitrService;
import io.github.dailystruggle.anvil.audit.LcauArchiveEngine;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.CaptureMode;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.ConflictPolicy;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.LodConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.SidecarMode;
import io.github.dailystruggle.anvil.audit.LcauHopperCondenser;
import io.github.dailystruggle.anvil.audit.LcauLodCompactor;
import io.github.dailystruggle.anvil.pitr.LcaPitrCli;
import io.github.dailystruggle.anvil.pitr.LcpArchiveEngine;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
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
 * Off-tick zero-Zstd Causal Action DAG action-history service backed by {@link RegionAuditRing}
 * and {@link LcauArchiveEngine} ({@code goldleaf-ADR-055}, {@code AUDIT-01..08}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Uses a single {@code volatile boolean active} guard so disabled servers incur {@code ~0 ns}
 * overhead, enforces primary-only {@link RegionShardFence} capture (avoiding duplicate events on
 * {@code 0x17}/{@code 0x1E} offload shards), links automatically to {@link GoldLeafPitrService}
 * when {@code history.actions.link-snapshots = true}, registers a {@link HibernationLifecycleSpi}
 * pre-hibernation ring drain hook, and closes deterministically on server shutdown.</p>
 *
 * @governedBy goldleaf-ADR-055, goldleaf-ADR-054, goldleaf-ADR-043
 * @trace REQ-GL-STOR-011, S-002, S-004, S-005, F-001
 */
public final class GoldLeafAuditService implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafAuditService.class);
    private static final String ACTORS_FILE_NAME = "actors.tsv";
    private static final GoldLeafAuditService GLOBAL = new GoldLeafAuditService();

    /** Action-history operational summary surfaced by {@code /goldleaf history status}. */
    public record StatusSummary(
        String mode,
        boolean enabled,
        boolean linkedToSnapshots,
        String sidecarMode,
        @Nullable Path archiveDir,
        int segmentCount,
        long bytesUsed,
        long maxArchiveBytes,
        long ringDropsTotal,
        long sidecarFallbacksTotal,
        long secDedRepairsTotal,
        long lodCompactedSegmentsTotal,
        long burstFoldedEventsTotal
    ) {
        /** Backwards-compatible constructor without LOD/burst telemetry counters. */
        public StatusSummary(
            final String mode,
            final boolean enabled,
            final boolean linkedToSnapshots,
            final String sidecarMode,
            final @Nullable Path archiveDir,
            final int segmentCount,
            final long bytesUsed,
            final long maxArchiveBytes,
            final long ringDropsTotal,
            final long sidecarFallbacksTotal,
            final long secDedRepairsTotal
        ) {
            this(
                mode, enabled, linkedToSnapshots, sidecarMode, archiveDir, segmentCount, bytesUsed,
                maxArchiveBytes, ringDropsTotal, sidecarFallbacksTotal, secDedRepairsTotal, 0L, 0L
            );
        }
    }

    private record RegionKey(String worldId, int rx, int rz) {
    }

    private record PitrEpochTransition(long previousEpochId, long committedEpochId) {
    }

    private record CachedArchiveStats(int segmentCount, long bytesUsed) {
        private static final CachedArchiveStats EMPTY = new CachedArchiveStats(0, 0L);
    }

    /**
     * Reusable per-region off-tick SoA staging buffer guarded strictly by {@link #engineLock}
     * ({@code goldleaf-ADR-055}, {@code goldleaf-ADR-043}, {@code Rule D-011}).
     */
    private static final class StagedRegionSoa {
        private static final int INITIAL_CAP = 256;
        private static final int SHRINK_THRESHOLD = 65_536;
        private static final int SHRUNK_CAP = 4_096;

        long[] ticks = new long[INITIAL_CAP];
        int[] xs = new int[INITIAL_CAP];
        int[] ys = new int[INITIAL_CAP];
        int[] zs = new int[INITIAL_CAP];
        int[] actors = new int[INITIAL_CAP];
        byte[] actions = new byte[INITIAL_CAP];
        int[] oldStates = new int[INITIAL_CAP];
        int[] newStates = new int[INITIAL_CAP];
        int[] amounts = new int[INITIAL_CAP];
        int[] metaIds = new int[INITIAL_CAP];
        long[] causeIds = new long[INITIAL_CAP];
        int size = 0;
        long firstStagedNanos = 0L;
        long startPitrEpochId = 0L;

        void ensureAdditional(final int add) {
            final int needed = this.size + add;
            if (needed <= this.ticks.length) {
                return;
            }
            int next = this.ticks.length;
            while (next < needed) {
                next = Math.max(needed, next << 1);
            }
            this.ticks = Arrays.copyOf(this.ticks, next);
            this.xs = Arrays.copyOf(this.xs, next);
            this.ys = Arrays.copyOf(this.ys, next);
            this.zs = Arrays.copyOf(this.zs, next);
            this.actors = Arrays.copyOf(this.actors, next);
            this.actions = Arrays.copyOf(this.actions, next);
            this.oldStates = Arrays.copyOf(this.oldStates, next);
            this.newStates = Arrays.copyOf(this.newStates, next);
            this.amounts = Arrays.copyOf(this.amounts, next);
            this.metaIds = Arrays.copyOf(this.metaIds, next);
            this.causeIds = Arrays.copyOf(this.causeIds, next);
        }

        void resetAfterFlush() {
            this.size = 0;
            this.firstStagedNanos = 0L;
            this.startPitrEpochId = 0L;
            if (this.ticks.length > SHRINK_THRESHOLD) {
                this.ticks = new long[SHRUNK_CAP];
                this.xs = new int[SHRUNK_CAP];
                this.ys = new int[SHRUNK_CAP];
                this.zs = new int[SHRUNK_CAP];
                this.actors = new int[SHRUNK_CAP];
                this.actions = new byte[SHRUNK_CAP];
                this.oldStates = new int[SHRUNK_CAP];
                this.newStates = new int[SHRUNK_CAP];
                this.amounts = new int[SHRUNK_CAP];
                this.metaIds = new int[SHRUNK_CAP];
                this.causeIds = new long[SHRUNK_CAP];
            }
        }
    }

    private static final long RING_DRAIN_INTERVAL_SECONDS = 2L;
    private static final long CHUNK_SAVE_QUIET_WINDOW_NANOS = 10_000_000_000L;
    private static final long MIN_COALESCED_AGE_NANOS = 30_000_000_000L;
    private static final int CHUNK_SAVE_WAVE_CHUNK_THRESHOLD = 32;
    private static final int MIN_COALESCED_EVENTS = 256;
    private static final int GLOBAL_MAX_STAGED_EVENTS = 65_536;
    private static final int HOPPER_RAM_CONDENSE_THRESHOLD = 2_048;
    private static final int MAX_IDLE_STAGED_REGION_ENTRIES = 64;
    private static final long RETENTION_CHECK_INTERVAL_NANOS = 60_000_000_000L;
    private static final long TICKS_PER_DAY = 86_400L * 20L;

    private static final class ChunkSaveWave {
        final AtomicInteger savedChunks = new AtomicInteger(0);
        final AtomicLong lastSaveNanos = new AtomicLong(0L);
    }

    private final Object engineLock = new Object();
    private final RegionAuditRing.SoaAuditBatch drainBatch = new RegionAuditRing.SoaAuditBatch(256);
    private final Map<RegionKey, StagedRegionSoa> stagedRegions = new HashMap<>();
    private final ConcurrentHashMap<RegionKey, RegionAuditRing> rings = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionKey, Boolean> pendingSavedRegions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionKey, ChunkSaveWave> pendingChunkSaveWaves = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<PitrEpochTransition> pendingPitrTransitions = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<String, Integer> actorNameToId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> actorIdToName = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> actorUuidToId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, UUID> actorIdToUuid = new ConcurrentHashMap<>();
    private final AtomicInteger nextActorId = new AtomicInteger(1);
    private final AtomicBoolean actorsDirty = new AtomicBoolean(false);
    private final AtomicLong nextRootCauseId = new AtomicLong(1L);
    private final AtomicLong sidecarFallbacksTotal = new AtomicLong(0L);
    private final AtomicLong secDedRepairsTotal = new AtomicLong(0L);
    private final AtomicLong lodCompactedSegmentsTotal = new AtomicLong(0L);
    private final AtomicLong burstFoldedEventsTotal = new AtomicLong(0L);
    private final AtomicLong hopperStaticDroppedTotal = new AtomicLong(0L);
    private final AtomicLong hopperMonotonicCondensedTotal = new AtomicLong(0L);
    private final AtomicLong hopperClockCondensedTotal = new AtomicLong(0L);
    private final AtomicLong hopperRngDroppedTotal = new AtomicLong(0L);
    private final AtomicBoolean urgentDrainScheduled = new AtomicBoolean(false);
    private final Runnable urgentDrainTask = this::urgentDrainRingsSafe;
    private volatile long lastBurstWarnNanos = 0L;

    private volatile boolean active = false;
    private volatile String activeMode = "disabled";
    private volatile int ringSlots = 4_096;
    private volatile @Nullable Path archiveRoot;
    private volatile GoldLeafConfig.History.@Nullable Actions activeConfig;
    private volatile @Nullable LcauArchiveEngine engine;
    private volatile @Nullable GoldLeafPitrService linkedPitrService;
    private volatile @Nullable ScheduledExecutorService scheduler;
    private volatile boolean linkedToSnapshots = false;
    private volatile CachedArchiveStats cachedArchiveStats = CachedArchiveStats.EMPTY;
    private long trackedPitrEpochId = 0L;
    private long lastRetentionCheckNanos = 0L;

    public static GoldLeafAuditService global() {
        return GLOBAL;
    }

    public GoldLeafAuditService() {
    }

    /** Single volatile fast-path check for tick-thread hooks ({@code ~0 ns} when disabled). */
    public boolean isActive() {
        return this.active;
    }

    public String activeMode() {
        return this.activeMode;
    }

    public @Nullable Path archiveRoot() {
        return this.archiveRoot;
    }

    /** Returns {@code true} when standalone action capture is active in strict mode ({@code AUDIT-01}). */
    public boolean isStrictCaptureModeActive() {
        final GoldLeafConfig.History.Actions cfg = this.activeConfig;
        return this.active && cfg != null && "strict".equalsIgnoreCase(cfg.captureMode);
    }

    /**
     * Returns {@code true} when strict action capture is active and retains strict Hot segments at
     * least as long as {@code snapshotHotRetentionHours}, preventing Hot-tier {@code SUB-06} elided
     * epochs from outliving their strict audit window ({@code goldleaf-ADR-058}).
     */
    public boolean isStrictHotRetentionCompatibleWith(final int snapshotHotRetentionHours) {
        final GoldLeafConfig.History.Actions cfg = this.activeConfig;
        if (!this.active || cfg == null || !"strict".equalsIgnoreCase(cfg.captureMode)) {
            return false;
        }
        return cfg.compaction == null
            || !cfg.compaction.enabled
            || cfg.compaction.hotStrictHours >= snapshotHotRetentionHours;
    }

    /** Allocates a monotonic causal root ID (e.g., TNT explosion, WorldEdit fill, hopper burst). */
    public long allocateRootCauseId() {
        return this.nextRootCauseId.getAndIncrement();
    }

    /** Registers or resolves a compact integer actor ID for a named/system actor (e.g. {@code #tnt}). */
    public int resolveOrRegisterActor(final @Nullable UUID uuid, final String name) {
        Objects.requireNonNull(name, "name");
        if (uuid != null) {
            final Integer byUuid = this.actorUuidToId.get(uuid);
            if (byUuid != null) {
                return byUuid;
            }
        }
        final String norm = name.trim().toLowerCase(Locale.ROOT);
        final int id = this.actorNameToId.computeIfAbsent(norm, ignored -> {
            final int assigned = this.nextActorId.getAndIncrement();
            this.actorIdToName.put(assigned, name);
            this.actorsDirty.set(true);
            return assigned;
        });
        if (uuid != null && this.actorUuidToId.putIfAbsent(uuid, id) == null) {
            this.actorIdToUuid.putIfAbsent(id, uuid);
            this.actorsDirty.set(true);
        }
        return id;
    }

    public @Nullable Integer findActorIdByName(final String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return this.actorNameToId.get(name.trim().toLowerCase(Locale.ROOT));
    }

    public String resolveActorName(final int actorId) {
        return this.actorIdToName.getOrDefault(actorId, "actor#" + actorId);
    }

    /**
     * Reconfigures this service from {@link GoldLeafConfig}, optionally linking to
     * {@code pitrService} for ADR-054 state-linked elision and failing closed on dual-writer
     * conflicts with {@code storage-daemon} ({@code AUDIT-07}, {@code S-004}).
     */
    public synchronized void configure(
        final @Nullable GoldLeafConfig config,
        final Path baseDir,
        final @Nullable GoldLeafPitrService pitrService,
        final boolean storageDaemonOwnsArchive
    ) throws IOException {
        Objects.requireNonNull(baseDir, "baseDir");
        shutdownInternal();

        if (config == null || config.history == null || config.history.actions == null
            || !config.history.actions.enabled) {
            this.activeMode = storageDaemonOwnsArchive ? "storage-daemon" : "disabled";
            this.active = false;
            io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
            return;
        }

        final GoldLeafConfig.History.Actions actCfg = config.history.actions;
        if (storageDaemonOwnsArchive) {
            throw new IllegalStateException(
                "GoldLeaf Audit dual-writer conflict: storage-daemon owns actions while "
                    + "history.actions.enabled=true in standalone JVM (AUDIT-07, S-004)"
            );
        }

        final Path resolvedRoot = baseDir.resolve(actCfg.archiveDir).normalize();
        final LcpArchiveEngine linkedPitr = (actCfg.linkSnapshots && pitrService != null && pitrService.isActive())
            ? pitrService.engineForAuditLink()
            : null;
        final AuditConfig auditConfig = toAuditConfig(actCfg, linkedPitr != null);
        final LcauArchiveEngine opened = LcauArchiveEngine.openWritable(resolvedRoot, auditConfig, linkedPitr);

        loadActorsTable(resolvedRoot);
        this.archiveRoot = resolvedRoot;
        this.activeConfig = actCfg;
        this.ringSlots = actCfg.regionRingSlots;
        this.engine = opened;
        this.linkedPitrService = linkedPitr != null ? pitrService : null;
        this.linkedToSnapshots = linkedPitr != null;
        synchronized (this.engineLock) {
            this.trackedPitrEpochId = linkedPitr != null && pitrService != null
                ? pitrService.latestCommittedEpochId()
                : 0L;
            this.lastRetentionCheckNanos = System.nanoTime();
            refreshCachedArchiveStatsLocked(opened, resolvedRoot);
        }
        this.activeMode = "standalone";
        this.active = true;
        io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();

        final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            final Thread t = new Thread(r, "GoldLeaf-AuditWorker");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = exec;
        exec.scheduleAtFixedRate(
            this::scheduledMaintenanceSafe,
            RING_DRAIN_INTERVAL_SECONDS,
            RING_DRAIN_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        );

        HibernationLifecycleSpi.Registry.global().register(new HibernationLifecycleSpi() {
            @Override
            public String id() {
                return "goldleaf-audit-actions";
            }

            @Override
            public void beforeHibernate() throws Exception {
                drainAllRingsNow(0L, 0L);
            }

            @Override
            public void afterWake() {
                // Append-only audit archive remains ready on wake.
            }
        });
    }

    /**
     * Zero-allocation tick-thread capture entry point ({@code AUDIT-04}, {@code S-005}).
     * Enforces primary-only {@link RegionShardFence} ownership so {@code 0x17}/{@code 0x1E}
     * offload shards never record duplicate mutations.
     */
    public boolean recordActionOnRegionThread(
        final String worldId,
        final long tick,
        final int x,
        final int y,
        final int z,
        final int actorId,
        final int action,
        final int oldState,
        final int newState,
        final int amount,
        final long rootCauseId
    ) {
        return recordActionWithMetaOnRegionThread(
            worldId, tick, x, y, z, actorId, action, oldState, newState, amount, rootCauseId, null
        );
    }

    /**
     * Tick-thread capture entry point with optional UTF-8/NBT metadata payload (e.g. chat,
     * command, or sign lines). Hot block/hopper paths pass {@code metaBytes == null} for strictly
     * {@code 0} heap allocations ({@code AUDIT-04}, {@code S-005}).
     */
    public boolean recordActionWithMetaOnRegionThread(
        final String worldId,
        final long tick,
        final int x,
        final int y,
        final int z,
        final int actorId,
        final int action,
        final int oldState,
        final int newState,
        final int amount,
        final long rootCauseId,
        final byte @Nullable [] metaBytes
    ) {
        if (!this.active) {
            return false;
        }
        final int chunkX = x >> 4;
        final int chunkZ = z >> 4;
        final RegionShardFence fence = RegionShardFence.get();
        if (fence != null && fence.isRemoteLeasedSection(null, chunkX >> 4, chunkZ >> 4)) {
            return false;
        }
        final int rx = chunkX >> 5;
        final int rz = chunkZ >> 5;
        final RegionAuditRing ring = getOrCreateRing(worldId, rx, rz);
        final boolean offered =
            ring.offerWithMeta(tick, x, y, z, actorId, action, oldState, newState, amount, rootCauseId, metaBytes);
        if (ring.pendingCount() >= (this.ringSlots >>> 1)) {
            triggerUrgentRingDrainAsync();
        }
        return offered;
    }

    private void triggerUrgentRingDrainAsync() {
        final ScheduledExecutorService exec = this.scheduler;
        if (exec != null && !exec.isShutdown() && this.urgentDrainScheduled.compareAndSet(false, true)) {
            try {
                exec.execute(this.urgentDrainTask);
            } catch (final java.util.concurrent.RejectedExecutionException ignored) {
                this.urgentDrainScheduled.set(false);
            }
        }
    }

    private void urgentDrainRingsSafe() {
        this.urgentDrainScheduled.set(false);
        if (!this.active) {
            return;
        }
        try {
            int totalStaged = 0;
            synchronized (this.engineLock) {
                final LcauArchiveEngine eng = this.engine;
                if (!this.active || eng == null) {
                    return;
                }
                drainRingsToRamStagingLocked(eng);
                for (final StagedRegionSoa staged : this.stagedRegions.values()) {
                    totalStaged += staged.size;
                }
            }
            if (totalStaged >= GLOBAL_MAX_STAGED_EVENTS) {
                runCoalescedMaintenanceNow();
            }
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-Audit S-004] Urgent high-water ring drain failed", t);
        }
    }

    /**
     * Non-blocking off-tick signal that an individual chunk was written inside region
     * {@code (worldId, rx, rz)}, recording chunk-save wave activity without forcing an immediate
     * 2-second micro-flush ({@code goldleaf-ADR-043}, {@code goldleaf-ADR-055}, {@code S-005}).
     */
    public void notifyChunkSavedOffTick(final @Nullable String worldId, final int rx, final int rz) {
        notifyChunkSavedOffTickAtNanos(worldId, rx, rz, System.nanoTime());
    }

    void notifyChunkSavedOffTickAtNanos(
        final @Nullable String worldId,
        final int rx,
        final int rz,
        final long nowNanos
    ) {
        if (!this.active || worldId == null) {
            return;
        }
        final RegionKey key = new RegionKey(worldId, rx, rz);
        final ChunkSaveWave wave = this.pendingChunkSaveWaves.computeIfAbsent(key, ignored -> new ChunkSaveWave());
        wave.savedChunks.incrementAndGet();
        wave.lastSaveNanos.set(nowNanos);
    }

    /**
     * Non-blocking off-tick signal that a full region save wave completed (e.g., {@code /save-all}
     * or region flush), scheduling its staged audit SoA buffer to flush immediately on the next
     * maintenance pass ({@code goldleaf-ADR-043}, {@code goldleaf-ADR-055}, {@code S-005}).
     */
    public void notifyRegionSavedOffTick(final @Nullable String worldId, final int rx, final int rz) {
        if (!this.active || worldId == null) {
            return;
        }
        final RegionKey key = new RegionKey(worldId, rx, rz);
        this.pendingSavedRegions.put(key, Boolean.TRUE);
        this.pendingChunkSaveWaves.remove(key);
    }

    /**
     * Lock-free FIFO handoff invoked from {@link GoldLeafPitrService} immediately after a PITR
     * epoch commits so live {@code LCAU-StateLinked} flushes receive exact ordered epoch boundaries
     * without lock-order inversion ({@code goldleaf-ADR-054}, {@code goldleaf-ADR-055}).
     */
    public void enqueuePitrEpochCommitted(final long previousEpochId, final long committedEpochId) {
        if (!this.active || committedEpochId <= 0L) {
            return;
        }
        this.pendingPitrTransitions.add(new PitrEpochTransition(previousEpochId, committedEpochId));
    }

    /** Returns the number of events currently held in off-tick RAM SoA staging buffers. */
    public int stagedEventCount() {
        synchronized (this.engineLock) {
            int total = 0;
            for (final StagedRegionSoa staged : this.stagedRegions.values()) {
                total += staged.size;
            }
            return total;
        }
    }

    /** Returns or allocates the bounded primitive {@link RegionAuditRing} for {@code (worldId, rx, rz)}. */
    public RegionAuditRing getOrCreateRing(final String worldId, final int rx, final int rz) {
        final RegionKey key = new RegionKey(worldId, rx, rz);
        RegionAuditRing ring = this.rings.get(key);
        if (ring != null) {
            return ring;
        }
        return this.rings.computeIfAbsent(key, ignored -> new RegionAuditRing(worldId, rx, rz, this.ringSlots));
    }

    /**
     * Lock-free, non-destructive RAM peek into the owning region's {@link RegionAuditRing} for block
     * state at {@code (worldId, x, y, z)} at {@code targetTick} ({@code goldleaf-ADR-044}, {@code S-005}).
     */
    public RegionAuditRing.PeekResult peekRecentBlockStateInRam(
        final String worldId,
        final int x,
        final int y,
        final int z,
        final long targetTick
    ) {
        if (!this.active || worldId == null) {
            return RegionAuditRing.INCONCLUSIVE_RESULT;
        }
        final RegionAuditRing ring = this.rings.get(new RegionKey(worldId, x >> 9, z >> 9));
        if (ring == null) {
            return RegionAuditRing.INCONCLUSIVE_RESULT;
        }
        return ring.peekBlockStateAtTick(x, y, z, targetTick, 0L);
    }

    /**
     * Drains all per-region primitive rings and staged RAM SoA buffers into immutable
     * {@code LCAU-1.0} segments off-tick. Invoked on explicit flush, before {@code 0x20}
     * {@code EPOCH_CUTOVER}, before hibernation, before rollback planning, and on shutdown
     * ({@code AUDIT-04}, {@code S-002}).
     */
    public int drainAllRingsNow(final long pitrStartEpochId, final long pitrEndEpochId) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = this.engine;
            if (!this.active || eng == null) {
                return 0;
            }
            drainRingsToRamStagingLocked(eng);
            final int totalFlushed = flushAllStagedToDiskLocked(eng, pitrStartEpochId, pitrEndEpochId);
            this.pendingSavedRegions.clear();
            this.pendingChunkSaveWaves.clear();
            eng.syncDurably();
            persistActorsTableIfDirtyLocked();
            return totalFlushed;
        }
    }

    /**
     * Drains all per-region rings into off-tick RAM SoA staging buffers and flushes any regions
     * due via PITR epoch commit, region chunk/entity save coalescing, high-water mark, or epoch
     * interval ({@code goldleaf-ADR-043}, {@code goldleaf-ADR-055}).
     */
    public int runCoalescedMaintenanceNow() throws IOException {
        return runCoalescedMaintenanceAtNanos(System.nanoTime());
    }

    int runCoalescedMaintenanceAtNanos(final long nowNanos) throws IOException {
        return runCoalescedMaintenanceAtNanos(nowNanos, -1);
    }

    int runCoalescedMaintenanceAtNanos(final long nowNanos, final int globalCapOverride) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = this.engine;
            if (!this.active || eng == null) {
                return 0;
            }
            drainRingsToRamStagingLocked(eng);
            int flushed = 0;

            // Stage 2a: FIFO PITR epoch commit transitions activate live LCAU-StateLinked elision.
            PitrEpochTransition lastTransition = null;
            PitrEpochTransition next;
            while ((next = this.pendingPitrTransitions.poll()) != null) {
                lastTransition = next;
                if (next.committedEpochId() > this.trackedPitrEpochId) {
                    this.trackedPitrEpochId = next.committedEpochId();
                }
            }
            if (lastTransition != null) {
                final long targetEndEpoch = lastTransition.committedEpochId();
                for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                    final StagedRegionSoa staged = entry.getValue();
                    if (staged.size > 0 && staged.startPitrEpochId < targetEndEpoch) {
                        flushed += flushRegionToDiskLocked(
                            eng,
                            entry.getKey(),
                            staged,
                            lastTransition.previousEpochId(),
                            targetEndEpoch
                        );
                        this.pendingSavedRegions.remove(entry.getKey());
                        this.pendingChunkSaveWaves.remove(entry.getKey());
                    }
                }
            }

            // Stage 2b-1: Explicit full-region flush signals (e.g., /save-all or region flush).
            if (!this.pendingSavedRegions.isEmpty()) {
                for (final RegionKey key : List.copyOf(this.pendingSavedRegions.keySet())) {
                    if (this.pendingSavedRegions.remove(key) != null) {
                        this.pendingChunkSaveWaves.remove(key);
                        final StagedRegionSoa staged = this.stagedRegions.get(key);
                        if (staged != null && staged.size > 0) {
                            flushed += flushRegionToDiskLocked(eng, key, staged, 0L, 0L);
                        }
                    }
                }
            }

            // Stage 2b-2: Debounced per-chunk save waves prevent 2-second micro-flushes on stray
            // chunk unloads while still coalescing audit writes with real region save waves.
            if (!this.pendingChunkSaveWaves.isEmpty()) {
                for (final RegionKey key : List.copyOf(this.pendingChunkSaveWaves.keySet())) {
                    final ChunkSaveWave wave = this.pendingChunkSaveWaves.get(key);
                    if (wave == null) {
                        continue;
                    }
                    final StagedRegionSoa staged = this.stagedRegions.get(key);
                    if (staged == null || staged.size <= 0) {
                        if (nowNanos - wave.lastSaveNanos.get() >= CHUNK_SAVE_QUIET_WINDOW_NANOS) {
                            this.pendingChunkSaveWaves.remove(key, wave);
                        }
                        continue;
                    }
                    final boolean waveReady =
                        wave.savedChunks.get() >= CHUNK_SAVE_WAVE_CHUNK_THRESHOLD
                            || (nowNanos - wave.lastSaveNanos.get()) >= CHUNK_SAVE_QUIET_WINDOW_NANOS;
                    final boolean batchOrAgeReady =
                        staged.size >= MIN_COALESCED_EVENTS
                            || (nowNanos - staged.firstStagedNanos) >= MIN_COALESCED_AGE_NANOS;
                    if (waveReady && batchOrAgeReady) {
                        this.pendingChunkSaveWaves.remove(key, wave);
                        flushed += flushRegionToDiskLocked(eng, key, staged, 0L, 0L);
                    }
                }
            }

            // Stage 2c: High-water mark or epochIntervalSeconds floor prevents unbounded RAM staging.
            final GoldLeafConfig.History.Actions cfg = this.activeConfig;
            final int highWaterEvents = cfg != null ? Math.max(4_096, cfg.flushBatchKb * 16) : 16_384;
            final long intervalNanos = (cfg != null ? Math.max(10L, cfg.epochIntervalSeconds) : 300L)
                * 1_000_000_000L;
            int totalStaged = 0;
            for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                final StagedRegionSoa staged = entry.getValue();
                if (staged.size <= 0) {
                    continue;
                }
                if (staged.size >= highWaterEvents || (nowNanos - staged.firstStagedNanos) >= intervalNanos) {
                    this.pendingChunkSaveWaves.remove(entry.getKey());
                    flushed += flushRegionToDiskLocked(eng, entry.getKey(), staged, 0L, 0L);
                } else {
                    totalStaged += staged.size;
                }
            }

            // Stage 2d: Global staged-RAM cap across all active regions (4 GiB OS-RAM envelope guard).
            // Evicts the largest staged region first so disk flushes stay large and well-compressed.
            final int globalMaxEvents = globalCapOverride > 0
                ? globalCapOverride
                : Math.max(highWaterEvents * 4, GLOBAL_MAX_STAGED_EVENTS);
            if (totalStaged > globalMaxEvents) {
                final int targetEvents = Math.max(0, (globalMaxEvents * 3) / 4);
                while (totalStaged > targetEvents) {
                    Map.Entry<RegionKey, StagedRegionSoa> largest = null;
                    for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                        final StagedRegionSoa candidate = entry.getValue();
                        if (candidate.size <= 0) {
                            continue;
                        }
                        if (largest == null
                            || candidate.size > largest.getValue().size
                            || (candidate.size == largest.getValue().size
                                && candidate.firstStagedNanos < largest.getValue().firstStagedNanos)) {
                            largest = entry;
                        }
                    }
                    if (largest == null) {
                        break;
                    }
                    final int regionEvents = largest.getValue().size;
                    this.pendingChunkSaveWaves.remove(largest.getKey());
                    flushed += flushRegionToDiskLocked(eng, largest.getKey(), largest.getValue(), 0L, 0L);
                    totalStaged = Math.max(0, totalStaged - regionEvents);
                }
            }

            // Reclaim empty StagedRegionSoa wrappers when player spread creates many sparse regions.
            if (this.stagedRegions.size() > MAX_IDLE_STAGED_REGION_ENTRIES) {
                this.stagedRegions.values().removeIf(staged -> staged.size <= 0);
            }

            persistActorsTableIfDirtyLocked();

            boolean retentionPurged = false;
            if (nowNanos - this.lastRetentionCheckNanos >= RETENTION_CHECK_INTERVAL_NANOS) {
                this.lastRetentionCheckNanos = nowNanos;
                retentionPurged = enforceRetentionAndCapLocked(eng);
            }
            if (flushed > 0 || retentionPurged) {
                refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            }
            return flushed;
        }
    }

    /** Directly appends an explicit event batch (used by CoreProtect bridge and tests). */
    public LcauArchiveEngine.AppendReport appendEventsOffTick(
        final String worldId,
        final int rx,
        final int rz,
        final List<AuditEvent> events,
        final long pitrStartEpochId,
        final long pitrEndEpochId
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            final LcauArchiveEngine.AppendReport report = eng.appendRegionEpoch(
                worldId, rx, rz, events, pitrStartEpochId, pitrEndEpochId
            );
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            return report;
        }
    }

    public LcauArchiveEngine.QueryResult inspectBlockOffTick(
        final String worldId,
        final int x,
        final int y,
        final int z,
        final long minTick,
        final long maxTick,
        final boolean merkleGuidedNetOnly
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            final LcauArchiveEngine.QueryResult diskRes = eng.inspectBlock(
                worldId, x, y, z, minTick, maxTick, merkleGuidedNetOnly
            );
            this.sidecarFallbacksTotal.addAndGet(diskRes.sidecarFallbacks());
            final RegionKey rk = new RegionKey(worldId, x >> 9, z >> 9);
            final StagedRegionSoa staged = this.stagedRegions.get(rk);
            if (staged == null || staged.size == 0) {
                return diskRes;
            }
            final List<AuditEvent> merged = new ArrayList<>(diskRes.events());
            appendMatchingStagedLocked(eng, rk, staged, merged, x, x, y, y, z, z, null, minTick, maxTick);
            return new LcauArchiveEngine.QueryResult(
                merged,
                diskRes.segmentsScanned(),
                diskRes.chunksSkippedBySidecar(),
                diskRes.chunksSkippedByMerkle(),
                diskRes.sidecarFallbacks(),
                diskRes.chunksDecoded()
            );
        }
    }

    /**
     * Executes Tier 5 {@code .lca} section recovery atomically over {@code Disk U RAM} audit state
     * under {@code engineLock} without flushing tiny segments ({@code goldleaf-ADR-058},
     * {@code SUB-03}, {@code S-004}, {@code S-005}).
     */
    public io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine.SectionRecoveryResult
        recoverLcaSectionAtomicOffTick(
        final io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine recoveryEngine,
        final io.github.dailystruggle.anvil.pitr.LcpArchiveEngine pitrEngine,
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int sectionY,
        final int minSectionY
    ) throws IOException {
        Objects.requireNonNull(recoveryEngine, "recoveryEngine");
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = this.engine;
            final List<AuditEvent> stagedEvents = new ArrayList<>();
            final boolean strictMode;
            if (eng != null && this.active) {
                drainRingsToRamStagingLocked(eng);
                final RegionKey rk = new RegionKey(worldId, Math.floorDiv(chunkX, 32), Math.floorDiv(chunkZ, 32));
                final StagedRegionSoa staged = this.stagedRegions.get(rk);
                if (staged != null && staged.size > 0) {
                    final int minX = chunkX << 4;
                    final int minY = sectionY << 4;
                    final int minZ = chunkZ << 4;
                    appendMatchingStagedLocked(
                        eng, rk, staged, stagedEvents,
                        minX, minX + 15, minY, minY + 15, minZ, minZ + 15,
                        null, Long.MIN_VALUE, Long.MAX_VALUE
                    );
                }
                strictMode = eng.config().captureMode() == LcauArchiveFormat.CaptureMode.STRICT;
            } else {
                strictMode = false;
            }
            return recoveryEngine.recoverCorruptLcaSection(
                worldId,
                chunkX,
                chunkZ,
                sectionY,
                minSectionY,
                Long.MIN_VALUE,
                pitrEngine,
                eng,
                stagedEvents,
                strictMode
            );
        }
    }

    /**
     * Executes {@code SUB-06} {@code 50 ms} single-tick PITR chunk checkout atomically over
     * {@code Disk U RAM} audit state under {@code engineLock} ({@code goldleaf-ADR-058},
     * {@code SUB-06}, {@code S-004}, {@code S-005}).
     */
    public io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine.SingleTickCheckoutResult
        checkoutChunkAtTickAtomicOffTick(
        final io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine recoveryEngine,
        final io.github.dailystruggle.anvil.pitr.@Nullable LcpArchiveEngine pitrEngine,
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long anchorEpochId,
        final long anchorTick,
        final long targetTick,
        final int minSectionY,
        final io.github.dailystruggle.anvil.pitr.LcpArchiveEngine.@Nullable BaseChunkVoxelProvider liveBaseProvider
    ) throws IOException {
        Objects.requireNonNull(recoveryEngine, "recoveryEngine");
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = this.engine;
            final List<AuditEvent> stagedEvents = new ArrayList<>();
            final boolean strictMode;
            if (eng != null && this.active) {
                drainRingsToRamStagingLocked(eng);
                final RegionKey rk = new RegionKey(worldId, Math.floorDiv(chunkX, 32), Math.floorDiv(chunkZ, 32));
                final StagedRegionSoa staged = this.stagedRegions.get(rk);
                if (staged != null && staged.size > 0) {
                    final int minX = chunkX << 4;
                    final int minZ = chunkZ << 4;
                    appendMatchingStagedLocked(
                        eng, rk, staged, stagedEvents,
                        minX, minX + 15, Integer.MIN_VALUE, Integer.MAX_VALUE, minZ, minZ + 15,
                        null, anchorTick + 1L, targetTick
                    );
                }
                strictMode = eng.config().captureMode() == LcauArchiveFormat.CaptureMode.STRICT;
            } else {
                strictMode = false;
            }
            return recoveryEngine.checkoutChunkAtTick(
                worldId,
                chunkX,
                chunkZ,
                anchorEpochId,
                anchorTick,
                targetTick,
                minSectionY,
                pitrEngine,
                eng,
                stagedEvents,
                strictMode,
                liveBaseProvider
            );
        }
    }

    /**
     * Resolves an elided {@code SUB-06} Hot-tier PITR epoch chunk atomically over {@code Disk U RAM}
     * audit state under {@code engineLock} ({@code goldleaf-ADR-058}, {@code SUB-06}, {@code S-004}).
     */
    public io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine.SingleTickCheckoutResult
        checkoutElidedEpochChunkAtomicOffTick(
        final io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine recoveryEngine,
        final io.github.dailystruggle.anvil.pitr.@Nullable LcpArchiveEngine pitrEngine,
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final long epochId,
        final long anchorTick,
        final int minSectionY,
        final io.github.dailystruggle.anvil.pitr.LcpArchiveEngine.@Nullable BaseChunkVoxelProvider liveBaseProvider
    ) throws IOException {
        Objects.requireNonNull(recoveryEngine, "recoveryEngine");
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = this.engine;
            final List<AuditEvent> stagedEvents = new ArrayList<>();
            final boolean strictMode;
            if (eng != null && this.active) {
                drainRingsToRamStagingLocked(eng);
                final RegionKey rk = new RegionKey(worldId, Math.floorDiv(chunkX, 32), Math.floorDiv(chunkZ, 32));
                final StagedRegionSoa staged = this.stagedRegions.get(rk);
                if (staged != null && staged.size > 0) {
                    final int minX = chunkX << 4;
                    final int minZ = chunkZ << 4;
                    appendMatchingStagedLocked(
                        eng, rk, staged, stagedEvents,
                        minX, minX + 15, Integer.MIN_VALUE, Integer.MAX_VALUE, minZ, minZ + 15,
                        null, anchorTick + 1L, Long.MAX_VALUE
                    );
                }
                strictMode = eng.config().captureMode() == LcauArchiveFormat.CaptureMode.STRICT;
            } else {
                strictMode = false;
            }
            return recoveryEngine.checkoutElidedEpochChunk(
                worldId,
                chunkX,
                chunkZ,
                epochId,
                anchorTick,
                minSectionY,
                pitrEngine,
                eng,
                stagedEvents,
                strictMode,
                liveBaseProvider
            );
        }
    }

    public LcauArchiveEngine.QueryResult lookupRadiusOffTick(
        final String worldId,
        final int centerX,
        final int centerY,
        final int centerZ,
        final int radius,
        final @Nullable Integer actorFilter,
        final long minTick,
        final long maxTick
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            final LcauArchiveEngine.QueryResult diskRes = eng.lookupRadius(
                worldId, centerX, centerY, centerZ, radius, actorFilter, minTick, maxTick
            );
            final int minX = centerX - radius;
            final int maxX = centerX + radius;
            final int minY = centerY - radius;
            final int maxY = centerY + radius;
            final int minZ = centerZ - radius;
            final int maxZ = centerZ + radius;
            final List<AuditEvent> merged = new ArrayList<>(diskRes.events());
            for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                final RegionKey rk = entry.getKey();
                final StagedRegionSoa staged = entry.getValue();
                if (staged.size == 0 || !worldId.equals(rk.worldId())) {
                    continue;
                }
                appendMatchingStagedLocked(
                    eng, rk, staged, merged, minX, maxX, minY, maxY, minZ, maxZ, actorFilter, minTick, maxTick
                );
            }
            return new LcauArchiveEngine.QueryResult(
                merged,
                diskRes.segmentsScanned(),
                diskRes.chunksSkippedBySidecar(),
                diskRes.chunksSkippedByMerkle(),
                diskRes.sidecarFallbacks(),
                diskRes.chunksDecoded()
            );
        }
    }

    public LcauArchiveEngine.QueryResult lookupActorOffTick(
        final int actorId,
        final long minTick,
        final long maxTick
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            final LcauArchiveEngine.QueryResult diskRes = eng.lookupActor(actorId, minTick, maxTick);
            final List<AuditEvent> merged = new ArrayList<>(diskRes.events());
            for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                final StagedRegionSoa staged = entry.getValue();
                if (staged.size == 0) {
                    continue;
                }
                appendMatchingStagedLocked(
                    eng,
                    entry.getKey(),
                    staged,
                    merged,
                    Integer.MIN_VALUE,
                    Integer.MAX_VALUE,
                    Integer.MIN_VALUE,
                    Integer.MAX_VALUE,
                    Integer.MIN_VALUE,
                    Integer.MAX_VALUE,
                    actorId,
                    minTick,
                    maxTick
                );
            }
            return new LcauArchiveEngine.QueryResult(
                merged,
                diskRes.segmentsScanned(),
                diskRes.chunksSkippedBySidecar(),
                diskRes.chunksSkippedByMerkle(),
                diskRes.sidecarFallbacks(),
                diskRes.chunksDecoded()
            );
        }
    }

    /**
     * Reverse-chronological bounded recent lookup merging in-RAM staged events with
     * {@link LcauArchiveEngine#lookupRecent} ({@code O(k)} on hot tail without full-archive scan).
     */
    public LcauArchiveEngine.QueryResult lookupRecentOffTick(
        final String worldId,
        final int minX,
        final int maxX,
        final int minY,
        final int maxY,
        final int minZ,
        final int maxZ,
        final @Nullable Integer actorFilter,
        final long minTick,
        final long maxTick,
        final int limit
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            final List<AuditEvent> ramMatches = new ArrayList<>();
            for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                final RegionKey rk = entry.getKey();
                final StagedRegionSoa staged = entry.getValue();
                if (staged.size == 0 || !worldId.equals(rk.worldId())) {
                    continue;
                }
                appendMatchingStagedLocked(
                    eng, rk, staged, ramMatches, minX, maxX, minY, maxY, minZ, maxZ, actorFilter, minTick, maxTick
                );
            }
            ramMatches.sort((a, b) -> Long.compare(b.tick(), a.tick()));
            if (ramMatches.size() >= limit) {
                return new LcauArchiveEngine.QueryResult(
                    new ArrayList<>(ramMatches.subList(0, limit)), 0, 0, 0, 0, 0
                );
            }
            final int remaining = Math.max(0, limit - ramMatches.size());
            final LcauArchiveEngine.QueryResult diskRes = eng.lookupRecent(
                worldId, minX, maxX, minY, maxY, minZ, maxZ, actorFilter, minTick, maxTick, remaining
            );
            final List<AuditEvent> merged = new ArrayList<>(ramMatches.size() + diskRes.events().size());
            merged.addAll(ramMatches);
            merged.addAll(diskRes.events());
            return new LcauArchiveEngine.QueryResult(
                merged,
                diskRes.segmentsScanned(),
                diskRes.chunksSkippedBySidecar(),
                diskRes.chunksSkippedByMerkle(),
                diskRes.sidecarFallbacks(),
                diskRes.chunksDecoded()
            );
        }
    }

    public List<AuditEvent> readAllEventsOffTick() throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            final List<AuditEvent> all = new ArrayList<>(eng.readAllEvents());
            for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
                final StagedRegionSoa staged = entry.getValue();
                if (staged.size == 0) {
                    continue;
                }
                appendMatchingStagedLocked(
                    eng,
                    entry.getKey(),
                    staged,
                    all,
                    Integer.MIN_VALUE,
                    Integer.MAX_VALUE,
                    Integer.MIN_VALUE,
                    Integer.MAX_VALUE,
                    Integer.MIN_VALUE,
                    Integer.MAX_VALUE,
                    null,
                    Long.MIN_VALUE,
                    Long.MAX_VALUE
                );
            }
            return all;
        }
    }

    public LcauArchiveEngine.RollbackPlan planPlayerRollbackOffTick(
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
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            flushAllStagedToDiskLocked(eng, 0L, 0L);
            return eng.planPlayerRollback(
                worldId, targetActorId, minX, minY, minZ, maxX, maxY, maxZ, minTick, maxTick, policy
            );
        }
    }

    public LcauArchiveEngine.RollbackPlan planFilteredRollbackOffTick(
        final String worldId,
        final Set<Integer> includeActorIds,
        final Set<Integer> excludeActorIds,
        final int actionMask,
        final @Nullable Predicate<AuditEvent> extraFilter,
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
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            flushAllStagedToDiskLocked(eng, 0L, 0L);
            return eng.planFilteredRollback(
                worldId, includeActorIds, excludeActorIds, actionMask, extraFilter,
                minX, minY, minZ, maxX, maxY, maxZ, minTick, maxTick, policy
            );
        }
    }

    public LcauArchiveEngine.RollbackPlan planCausalUndoOffTick(
        final String worldId,
        final long rootCauseId,
        final ConflictPolicy policy
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            drainRingsToRamStagingLocked(eng);
            flushAllStagedToDiskLocked(eng, 0L, 0L);
            return eng.planCausalUndo(worldId, rootCauseId, policy);
        }
    }

    public int rebuildSidecarsOffTick(final SidecarMode mode) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            final int rebuilt = eng.rebuildSidecars(mode);
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            return rebuilt;
        }
    }

    public int purgeOlderThanOffTick(final long minTickExclusive) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            final int purged = eng.purgeSegmentsOlderThan(minTickExclusive);
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            return purged;
        }
    }

    /** Returns the latest game tick observed in committed audit segments or RAM staging, or {@code 0L}. */
    public long latestRecordedTick() {
        synchronized (this.engineLock) {
            if (!this.active || this.engine == null) {
                return 0L;
            }
            drainRingsToRamStagingLocked(this.engine);
            return latestRecordedTickLocked(this.engine);
        }
    }

    /** Resolves a registered actor display name by UUID, or {@code null} if unknown. */
    public @Nullable String resolveActorNameByUuid(final @Nullable UUID actorUuid) {
        if (actorUuid == null) {
            return null;
        }
        final Integer id = this.actorUuidToId.get(actorUuid);
        return id != null ? this.actorIdToName.get(id) : null;
    }

    /** Atomically persists the canonical {@code state-palette.tsv} manifest into the actions archive. */
    public void writeStatePaletteManifest(final Map<Integer, String> idToSpec) {
        final Path root = this.archiveRoot;
        if (!this.active || root == null || idToSpec == null || idToSpec.isEmpty()) {
            return;
        }
        try {
            LcaPitrCli.writeStatePalette(root, idToSpec);
        } catch (final IOException ex) {
            LOGGER.warn("[GoldLeaf-Audit S-004] Failed writing state-palette.tsv under {}", root, ex);
        }
    }

    /** Computes the block bounding box covered by committed action segments in {@code worldId}, or {@code null}. */
    public int @Nullable [] resolveArchiveBlockBounds(final String worldId) {
        synchronized (this.engineLock) {
            if (!this.active || this.engine == null) {
                return null;
            }
            drainRingsToRamStagingLocked(this.engine);
            int minRx = Integer.MAX_VALUE;
            int maxRx = Integer.MIN_VALUE;
            int minRz = Integer.MAX_VALUE;
            int maxRz = Integer.MIN_VALUE;
            for (final io.github.dailystruggle.anvil.audit.LcauZoneMap.ZoneEntry entry : this.engine.zoneEntries()) {
                if (!worldId.equals(entry.worldId())) {
                    continue;
                }
                if (entry.rx() < minRx) {
                    minRx = entry.rx();
                }
                if (entry.rx() > maxRx) {
                    maxRx = entry.rx();
                }
                if (entry.rz() < minRz) {
                    minRz = entry.rz();
                }
                if (entry.rz() > maxRz) {
                    maxRz = entry.rz();
                }
            }
            for (final Map.Entry<RegionKey, StagedRegionSoa> e : this.stagedRegions.entrySet()) {
                final RegionKey rk = e.getKey();
                if (e.getValue().size <= 0 || !worldId.equals(rk.worldId())) {
                    continue;
                }
                if (rk.rx() < minRx) {
                    minRx = rk.rx();
                }
                if (rk.rx() > maxRx) {
                    maxRx = rk.rx();
                }
                if (rk.rz() < minRz) {
                    minRz = rk.rz();
                }
                if (rk.rz() > maxRz) {
                    maxRz = rk.rz();
                }
            }
            if (minRx > maxRx) {
                return null;
            }
            return new int[]{minRx << 9, -64, minRz << 9, (maxRx << 9) + 511, 319, (maxRz << 9) + 511};
        }
    }

    public LcauArchiveEngine.VerifyReport verifyArchive() throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            final LcauArchiveEngine.VerifyReport report = eng.verify();
            this.secDedRepairsTotal.addAndGet(report.secDedRepairs());
            this.sidecarFallbacksTotal.addAndGet(report.sidecarFaults());
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            return report;
        }
    }

    Object engineLockForTest() {
        return this.engineLock;
    }

    public long totalRingDrops() {
        long drops = 0L;
        for (final RegionAuditRing ring : this.rings.values()) {
            drops += ring.droppedEvents();
        }
        return drops;
    }

    /**
     * Lock-free region-ring saturation check ({@code >= 90%} full) used as an emergency circuit
     * breaker for pathological lag-machine plain-{@code #hopper} floods ({@code S-002}, {@code S-005}).
     */
    public boolean isRegionRingNearSaturation(final String worldId, final int blockX, final int blockZ) {
        if (!this.active || worldId == null) {
            return false;
        }
        final RegionAuditRing ring = this.rings.get(new RegionKey(worldId, blockX >> 9, blockZ >> 9));
        return ring != null && (long) ring.pendingCount() * 10L >= (long) ring.capacity() * 9L;
    }

    public long hopperStaticDroppedTotal() {
        return this.hopperStaticDroppedTotal.get();
    }

    public long hopperMonotonicCondensedTotal() {
        return this.hopperMonotonicCondensedTotal.get();
    }

    public long hopperClockCondensedTotal() {
        return this.hopperClockCondensedTotal.get();
    }

    public long hopperRngDroppedTotal() {
        return this.hopperRngDroppedTotal.get();
    }

    /**
     * Returns current operational status for {@code /goldleaf history status} in {@code O(1)}
     * without acquiring {@code engineLock} or scanning disk ({@code S-005}).
     */
    public StatusSummary statusSummary() {
        final GoldLeafConfig.History.Actions cfg = this.activeConfig;
        final Path root = this.archiveRoot;
        final long capBytes = cfg != null ? (long) cfg.maxArchiveGb * 1024L * 1024L * 1024L : 0L;
        final String scMode = cfg != null ? cfg.sidecarMode : "none";
        if (!this.active || root == null) {
            return new StatusSummary(
                this.activeMode, false, false, scMode, root, 0, 0L, capBytes,
                totalRingDrops(), this.sidecarFallbacksTotal.get(), this.secDedRepairsTotal.get(),
                this.lodCompactedSegmentsTotal.get(), this.burstFoldedEventsTotal.get()
            );
        }
        final CachedArchiveStats stats = this.cachedArchiveStats;
        return new StatusSummary(
            this.activeMode,
            true,
            this.linkedToSnapshots,
            scMode,
            root,
            stats.segmentCount(),
            stats.bytesUsed(),
            capBytes,
            totalRingDrops(),
            this.sidecarFallbacksTotal.get(),
            this.secDedRepairsTotal.get(),
            this.lodCompactedSegmentsTotal.get(),
            this.burstFoldedEventsTotal.get()
        );
    }

    public synchronized void shutdown() {
        shutdownInternal();
    }

    @Override
    public void close() {
        shutdown();
    }

    private void shutdownInternal() {
        final ScheduledExecutorService exec = this.scheduler;
        this.scheduler = null;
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
            final LcauArchiveEngine eng = this.engine;
            if (eng != null) {
                try {
                    if (this.active) {
                        drainAllRingsNow(0L, 0L);
                    } else {
                        persistActorsTableIfDirtyLocked();
                    }
                } catch (final IOException ex) {
                    LOGGER.warn("[GoldLeaf-Audit S-004] Final ring drain failed on shutdown", ex);
                } finally {
                    this.engine = null;
                    try {
                        eng.close();
                    } catch (final IOException ex) {
                        LOGGER.warn("[GoldLeaf-Audit S-002] Failed closing LcauArchiveEngine cleanly", ex);
                    }
                    this.stagedRegions.clear();
                    this.trackedPitrEpochId = 0L;
                }
            }
        }
        this.active = false;
        this.activeMode = "disabled";
        this.linkedToSnapshots = false;
        this.linkedPitrService = null;
        this.rings.clear();
        this.pendingSavedRegions.clear();
        this.pendingChunkSaveWaves.clear();
        this.pendingPitrTransitions.clear();
        this.archiveRoot = null;
        this.activeConfig = null;
        this.cachedArchiveStats = CachedArchiveStats.EMPTY;
        GoldLeafNativeBridge.shutdownLcauScratch();
        io.papermc.paper.spi.PaperHistorySpi.refreshActiveFlags();
    }

    private void loadActorsTable(final Path root) {
        this.actorNameToId.clear();
        this.actorIdToName.clear();
        this.actorUuidToId.clear();
        this.actorIdToUuid.clear();
        this.nextActorId.set(1);
        this.actorsDirty.set(false);
        final Path actorsFile = root.resolve(ACTORS_FILE_NAME);
        if (!Files.isRegularFile(actorsFile)) {
            return;
        }
        int maxId = 0;
        try {
            for (final String line : Files.readAllLines(actorsFile, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                final String[] parts = line.split("\t", 3);
                if (parts.length < 2) {
                    continue;
                }
                final int id = Integer.parseInt(parts[0].trim());
                final String name = parts[1];
                if (id <= 0 || name.isBlank()) {
                    continue;
                }
                this.actorIdToName.put(id, name);
                this.actorNameToId.put(name.trim().toLowerCase(Locale.ROOT), id);
                if (parts.length >= 3 && !parts[2].isBlank()) {
                    try {
                        final UUID uuid = UUID.fromString(parts[2].trim());
                        this.actorUuidToId.put(uuid, id);
                        this.actorIdToUuid.put(id, uuid);
                    } catch (final IllegalArgumentException ex) {
                        LOGGER.warn("[GoldLeaf-Audit S-004] Ignoring malformed actor UUID '{}' for id={} in {}", parts[2], id, actorsFile, ex);
                    }
                }
                if (id > maxId) {
                    maxId = id;
                }
            }
            this.nextActorId.set(maxId + 1);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("[GoldLeaf-Audit S-004] Failed loading persisted actor table from {}", actorsFile, ex);
        }
    }

    private void persistActorsTableIfDirtyLocked() {
        final Path root = this.archiveRoot;
        if (root == null || !this.actorsDirty.compareAndSet(true, false)) {
            return;
        }
        try {
            Files.createDirectories(root);
            final Path tmp = root.resolve(ACTORS_FILE_NAME + ".tmp");
            final Path dest = root.resolve(ACTORS_FILE_NAME);
            final TreeMap<Integer, String> ordered = new TreeMap<>(this.actorIdToName);
            final StringBuilder sb = new StringBuilder(ordered.size() * 48);
            for (final Map.Entry<Integer, String> entry : ordered.entrySet()) {
                final int id = entry.getKey();
                final String safeName = entry.getValue().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
                final UUID uuid = this.actorIdToUuid.get(id);
                sb.append(id).append('\t').append(safeName).append('\t');
                if (uuid != null) {
                    sb.append(uuid);
                }
                sb.append('\n');
            }
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException atomicFallback) {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException ex) {
            this.actorsDirty.set(true);
            LOGGER.warn("[GoldLeaf-Audit S-004] Failed persisting actor table under {}", root, ex);
        }
    }

    private void drainRingsToRamStagingLocked(final LcauArchiveEngine eng) {
        final RegionAuditRing.SoaAuditBatch batch = this.drainBatch;
        final long currentPitrEpoch = currentPitrEpochIdLocked();
        for (final RegionAuditRing ring : this.rings.values()) {
            final int drained = ring.drainToSoa(batch, ring.capacity(), 0L);
            if (drained <= 0) {
                continue;
            }
            final RegionKey key = new RegionKey(ring.worldId(), ring.regionX(), ring.regionZ());
            final StagedRegionSoa staged = this.stagedRegions.computeIfAbsent(key, ignored -> new StagedRegionSoa());
            if (staged.size == 0) {
                staged.firstStagedNanos = System.nanoTime();
                staged.startPitrEpochId = currentPitrEpoch;
            }
            staged.ensureAdditional(drained);
            final int dst = staged.size;
            System.arraycopy(batch.ticks, 0, staged.ticks, dst, drained);
            System.arraycopy(batch.xs, 0, staged.xs, dst, drained);
            System.arraycopy(batch.ys, 0, staged.ys, dst, drained);
            System.arraycopy(batch.zs, 0, staged.zs, dst, drained);
            System.arraycopy(batch.actors, 0, staged.actors, dst, drained);
            System.arraycopy(batch.actions, 0, staged.actions, dst, drained);
            System.arraycopy(batch.oldStates, 0, staged.oldStates, dst, drained);
            System.arraycopy(batch.newStates, 0, staged.newStates, dst, drained);
            System.arraycopy(batch.amounts, 0, staged.amounts, dst, drained);
            System.arraycopy(batch.causeIds, 0, staged.causeIds, dst, drained);
            for (int i = 0; i < drained; i++) {
                final byte[] rawMeta = batch.rawMetaPayloads[i];
                if (rawMeta != null && rawMeta.length > 0) {
                    staged.metaIds[dst + i] = eng.metaPool().intern(rawMeta);
                    batch.rawMetaPayloads[i] = null;
                } else {
                    staged.metaIds[dst + i] = batch.metaIds[i];
                }
            }
            staged.size = dst + drained;
            if (staged.size >= HOPPER_RAM_CONDENSE_THRESHOLD) {
                condenseStagedHoppersLocked(staged);
            }
        }
    }

    private void condenseStagedHoppersLocked(final StagedRegionSoa staged) {
        if (staged.size <= 0) {
            return;
        }
        final Integer hopperActorId = this.actorNameToId.get("#hopper");
        if (hopperActorId == null || hopperActorId <= 0) {
            return;
        }
        final LcauHopperCondenser.SoaCondenseResult res = LcauHopperCondenser.condenseSoa(
            staged.size,
            staged.ticks,
            staged.xs,
            staged.ys,
            staged.zs,
            staged.actors,
            staged.actions,
            staged.oldStates,
            staged.newStates,
            staged.amounts,
            staged.metaIds,
            staged.causeIds,
            hopperActorId
        );
        staged.size = res.newSize();
        final LcauHopperCondenser.CondenseStats stats = res.stats();
        if (stats.staticZeroNetDropped() > 0) {
            this.hopperStaticDroppedTotal.addAndGet(stats.staticZeroNetDropped());
        }
        if (stats.monotonicEventsCondensed() > 0) {
            this.hopperMonotonicCondensedTotal.addAndGet(stats.monotonicEventsCondensed());
        }
        if (stats.periodicClockEventsCondensed() > 0) {
            this.hopperClockCondensedTotal.addAndGet(stats.periodicClockEventsCondensed());
        }
        if (stats.rngChatterDropped() > 0) {
            this.hopperRngDroppedTotal.addAndGet(stats.rngChatterDropped());
        }
    }

    private int flushAllStagedToDiskLocked(
        final LcauArchiveEngine eng,
        final long explicitStartEpoch,
        final long explicitEndEpoch
    ) throws IOException {
        int totalFlushed = 0;
        for (final Map.Entry<RegionKey, StagedRegionSoa> entry : this.stagedRegions.entrySet()) {
            final StagedRegionSoa staged = entry.getValue();
            if (staged.size > 0) {
                totalFlushed += flushRegionToDiskLocked(
                    eng, entry.getKey(), staged, explicitStartEpoch, explicitEndEpoch
                );
            }
        }
        if (totalFlushed > 0) {
            refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
        }
        return totalFlushed;
    }

    private int flushRegionToDiskLocked(
        final LcauArchiveEngine eng,
        final RegionKey key,
        final StagedRegionSoa staged,
        final long explicitStartEpoch,
        final long explicitEndEpoch
    ) throws IOException {
        if (staged.size <= 0) {
            return 0;
        }
        condenseStagedHoppersLocked(staged);
        final int count = staged.size;
        if (count <= 0) {
            staged.resetAfterFlush();
            return 0;
        }
        final long pitrStart;
        final long pitrEnd;
        if (explicitStartEpoch > 0L || explicitEndEpoch > 0L) {
            pitrStart = explicitStartEpoch > 0L ? explicitStartEpoch : staged.startPitrEpochId;
            pitrEnd = explicitEndEpoch > 0L ? explicitEndEpoch : currentPitrEpochIdLocked();
        } else if (this.linkedToSnapshots) {
            final long latest = currentPitrEpochIdLocked();
            pitrStart = staged.startPitrEpochId > 0L ? staged.startPitrEpochId : latest;
            pitrEnd = latest;
        } else {
            pitrStart = 0L;
            pitrEnd = 0L;
        }
        final LodConfig lodCfg = toLodConfig(this.activeConfig);
        if (lodCfg.enabled() && lodCfg.adaptiveBurstCoalesce() && count > lodCfg.burstActorChunkThreshold()) {
            final List<AuditEvent> stagedEvents = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final int metaId = staged.metaIds[i];
                final byte[] metaBytes = metaId > 0 ? eng.metaPool().resolve(metaId) : null;
                stagedEvents.add(new AuditEvent(
                    staged.ticks[i],
                    key.worldId(),
                    staged.xs[i],
                    staged.ys[i],
                    staged.zs[i],
                    staged.actors[i],
                    staged.actions[i] & 0xFF,
                    staged.oldStates[i],
                    staged.newStates[i],
                    staged.amounts[i],
                    metaBytes,
                    staged.causeIds[i]
                ));
            }
            final LcauLodCompactor.BurstCoalesceResult folded =
                LcauLodCompactor.coalesceBurstActors(stagedEvents, lodCfg.burstActorChunkThreshold());
            if (folded.flaggedActorChunks() > 0) {
                this.burstFoldedEventsTotal.addAndGet(folded.eventsCollapsed());
                final long nowNanos = System.nanoTime();
                if (nowNanos - this.lastBurstWarnNanos >= 30_000_000_000L) {
                    this.lastBurstWarnNanos = nowNanos;
                    LOGGER.warn(
                        "[GoldLeaf-Audit AUDIT-10/S-004] Adaptive anti-flood burst coalescing folded {} event(s) "
                            + "across {} (actor,chunk) pair(s) in {} ({},{})",
                        folded.eventsCollapsed(), folded.flaggedActorChunks(), key.worldId(), key.rx(), key.rz()
                    );
                }
                if (!folded.events().isEmpty()) {
                    eng.appendRegionEpoch(key.worldId(), key.rx(), key.rz(), folded.events(), 0L, 0L);
                }
                staged.resetAfterFlush();
                return count;
            }
        }
        eng.appendRegionEpochSoa(
            key.worldId(),
            key.rx(),
            key.rz(),
            count,
            staged.ticks,
            staged.xs,
            staged.ys,
            staged.zs,
            staged.actors,
            staged.actions,
            staged.oldStates,
            staged.newStates,
            staged.amounts,
            staged.metaIds,
            staged.causeIds,
            pitrStart,
            pitrEnd
        );
        staged.resetAfterFlush();
        return count;
    }

    private long currentPitrEpochIdLocked() {
        final GoldLeafPitrService pitr = this.linkedPitrService;
        if (!this.linkedToSnapshots || pitr == null || !pitr.isActive()) {
            return 0L;
        }
        final long latest = pitr.latestCommittedEpochId();
        if (latest > this.trackedPitrEpochId) {
            this.trackedPitrEpochId = latest;
        }
        return this.trackedPitrEpochId;
    }

    private static void appendMatchingStagedLocked(
        final LcauArchiveEngine eng,
        final RegionKey key,
        final StagedRegionSoa staged,
        final List<AuditEvent> target,
        final int minX,
        final int maxX,
        final int minY,
        final int maxY,
        final int minZ,
        final int maxZ,
        final @Nullable Integer actorFilter,
        final long minTick,
        final long maxTick
    ) throws IOException {
        final int n = staged.size;
        for (int i = 0; i < n; i++) {
            final long t = staged.ticks[i];
            if (t < minTick || t > maxTick) {
                continue;
            }
            if (actorFilter != null && staged.actors[i] != actorFilter) {
                continue;
            }
            final int x = staged.xs[i];
            final int y = staged.ys[i];
            final int z = staged.zs[i];
            if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) {
                continue;
            }
            final int metaId = staged.metaIds[i];
            final byte[] metaBytes = metaId > 0 ? eng.metaPool().resolve(metaId) : null;
            target.add(new AuditEvent(
                t,
                key.worldId(),
                x,
                y,
                z,
                staged.actors[i],
                staged.actions[i] & 0xFF,
                staged.oldStates[i],
                staged.newStates[i],
                staged.amounts[i],
                metaBytes,
                staged.causeIds[i]
            ));
        }
    }

    private long latestRecordedTickLocked(final LcauArchiveEngine eng) {
        long maxTick = 0L;
        for (final io.github.dailystruggle.anvil.audit.LcauZoneMap.ZoneEntry entry : eng.zoneEntries()) {
            if (entry.maxTick() > maxTick) {
                maxTick = entry.maxTick();
            }
        }
        for (final StagedRegionSoa staged : this.stagedRegions.values()) {
            for (int i = 0; i < staged.size; i++) {
                if (staged.ticks[i] > maxTick) {
                    maxTick = staged.ticks[i];
                }
            }
        }
        return maxTick;
    }

    /** Runs one explicit off-tick LOD compaction pass (used by maintenance and Gate 1 tests). */
    public LcauArchiveEngine.LodCompactionReport runLodCompactionNow(
        final long nowTick,
        final boolean aggressivePressureMode
    ) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            final LodConfig lodCfg = toLodConfig(this.activeConfig);
            final LcauArchiveEngine.LodCompactionReport rep =
                eng.compactLodSegments(nowTick, lodCfg, aggressivePressureMode, 32);
            if (rep.segmentsReplaced() > 0) {
                this.lodCompactedSegmentsTotal.addAndGet(rep.segmentsReplaced());
                refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            }
            return rep;
        }
    }

    boolean enforceCapForTest(final long capBytesOverride) throws IOException {
        synchronized (this.engineLock) {
            final LcauArchiveEngine eng = requireEngineLocked();
            final boolean changed = enforceRetentionAndCapLocked(eng, capBytesOverride);
            if (changed) {
                refreshCachedArchiveStatsLocked(eng, this.archiveRoot);
            }
            return changed;
        }
    }

    private boolean enforceRetentionAndCapLocked(final LcauArchiveEngine eng) throws IOException {
        final GoldLeafConfig.History.Actions cfg = this.activeConfig;
        final long capBytes = cfg != null && cfg.maxArchiveGb > 0
            ? (long) cfg.maxArchiveGb * 1024L * 1024L * 1024L
            : 0L;
        return enforceRetentionAndCapLocked(eng, capBytes);
    }

    private boolean enforceRetentionAndCapLocked(
        final LcauArchiveEngine eng,
        final long capBytes
    ) throws IOException {
        final GoldLeafConfig.History.Actions cfg = this.activeConfig;
        final Path root = this.archiveRoot;
        if (cfg == null || root == null) {
            return false;
        }
        boolean modifiedAny = false;
        final LodConfig lodCfg = toLodConfig(cfg);
        final long maxTick = latestRecordedTickLocked(eng);

        // 1. Time-scaled Warm (1h) / Cold (24h) LOD compaction (bounded per pass; AUDIT-10).
        if (lodCfg.enabled() && maxTick > 0L) {
            final LcauArchiveEngine.LodCompactionReport lodRep =
                eng.compactLodSegments(maxTick, lodCfg, false, 16);
            if (lodRep.segmentsReplaced() > 0 || lodRep.sidecarsDropped() > 0) {
                this.lodCompactedSegmentsTotal.addAndGet(lodRep.segmentsReplaced());
                modifiedAny = true;
            }
        }

        // 2. Age-based O(1) retention purge.
        if (cfg.retentionDays > 0) {
            final long retentionTicks = (long) cfg.retentionDays * TICKS_PER_DAY;
            if (maxTick > retentionTicks) {
                if (eng.purgeSegmentsOlderThan(maxTick - retentionTicks) > 0) {
                    modifiedAny = true;
                }
            }
        }

        // 3. Storage-ballooning pressure guard: proactive aggressive LOD above prune-pressure-ratio,
        //    followed by hard O(1) oldest-segment unlink above 100% of max-archive-gb (S-004).
        if (capBytes > 0L) {
            final long pressureBytes = (long) (capBytes * lodCfg.prunePressureRatio());
            final long currentBytes = directorySizeBytes(root);
            if (lodCfg.enabled() && currentBytes >= pressureBytes && maxTick > 0L) {
                LOGGER.warn(
                    "[GoldLeaf-Audit AUDIT-10/S-004] Action archive size {} B reached pressure threshold {} B "
                        + "({}% of {} B cap); running proactive aggressive LOD compaction",
                    currentBytes, pressureBytes, (int) Math.round(lodCfg.prunePressureRatio() * 100.0D), capBytes
                );
                final LcauArchiveEngine.LodCompactionReport pressureRep =
                    eng.compactLodSegments(maxTick, lodCfg, true, 32);
                if (pressureRep.segmentsReplaced() > 0 || pressureRep.sidecarsDropped() > 0) {
                    this.lodCompactedSegmentsTotal.addAndGet(pressureRep.segmentsReplaced());
                    modifiedAny = true;
                }
            }
            while (eng.zoneEntries().size() > 1 && directorySizeBytes(root) > capBytes) {
                long oldestMaxTick = Long.MAX_VALUE;
                for (final io.github.dailystruggle.anvil.audit.LcauZoneMap.ZoneEntry ze : eng.zoneEntries()) {
                    if (ze.maxTick() < oldestMaxTick) {
                        oldestMaxTick = ze.maxTick();
                    }
                }
                if (oldestMaxTick == Long.MAX_VALUE) {
                    break;
                }
                final int removed = eng.purgeSegmentsOlderThan(oldestMaxTick + 1L);
                if (removed <= 0) {
                    break;
                }
                modifiedAny = true;
            }
        }
        return modifiedAny;
    }

    private static LodConfig toLodConfig(final GoldLeafConfig.History.@Nullable Actions cfg) {
        if (cfg == null || cfg.compaction == null) {
            return LodConfig.defaults();
        }
        final GoldLeafConfig.History.Actions.Compaction l = cfg.compaction;
        return new LodConfig(
            l.enabled,
            l.hotStrictHours,
            l.warmBucketMinutes,
            l.warmRetentionDays,
            l.coldBucketHours,
            l.dropColdSidecars,
            l.adaptiveBurstCoalesce,
            l.burstActorChunkThreshold,
            l.prunePressureRatio
        );
    }

    private void refreshCachedArchiveStatsLocked(final LcauArchiveEngine eng, final @Nullable Path root) {
        final int segCount = eng.zoneEntries().size();
        long bytesUsed = 0L;
        if (root != null) {
            try {
                bytesUsed = directorySizeBytes(root);
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-Audit S-004] Failed computing action archive size", ex);
            }
        }
        this.cachedArchiveStats = new CachedArchiveStats(segCount, bytesUsed);
    }

    private void scheduledMaintenanceSafe() {
        if (!this.active) {
            return;
        }
        try {
            runCoalescedMaintenanceNow();
        } catch (final Throwable t) {
            LOGGER.warn("[GoldLeaf-Audit S-004] Scheduled audit staging/coalesced flush failed", t);
        }
    }

    private LcauArchiveEngine requireEngineLocked() throws IOException {
        final LcauArchiveEngine eng = this.engine;
        if (!this.active || eng == null) {
            throw new IOException("GoldLeaf action history is not active");
        }
        return eng;
    }

    public static SidecarMode parseSidecarMode(final String raw) {
        final String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "none" -> SidecarMode.NONE;
            case "bloom-hot", "bloom-full", "bloom-4b" -> SidecarMode.BLOOM_4B;
            case "bloom-6b" -> SidecarMode.BLOOM_6B;
            case "bloom-10b" -> SidecarMode.BLOOM_10B;
            case "exact-full", "exact-hash" -> SidecarMode.EXACT_HASH;
            default -> throw new IllegalArgumentException("Unsupported sidecar-mode: " + raw);
        };
    }

    public static ConflictPolicy parseConflictPolicy(final String raw) {
        final String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "preserve-newer" -> ConflictPolicy.PRESERVE_NEWER;
            case "overwrite-with-audit", "overwrite-all" -> ConflictPolicy.OVERWRITE_ALL;
            case "report-only" -> ConflictPolicy.REPORT_ONLY;
            default -> throw new IllegalArgumentException("Unsupported conflict-policy: " + raw);
        };
    }

    public static AuditConfig toAuditConfig(final GoldLeafConfig.History.Actions cfg, final boolean linkPitr) {
        return new AuditConfig(
            CaptureMode.parse(cfg.captureMode),
            linkPitr,
            cfg.regionRingSlots,
            cfg.flushBatchKb,
            cfg.retentionDays,
            parseSidecarMode(cfg.sidecarMode),
            parseConflictPolicy(cfg.conflictPolicy),
            cfg.coreProtectApiCompat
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
                    LOGGER.warn("[GoldLeaf-Audit S-004] Failed reading archive file size for {}", p, ex);
                }
            });
        }
        return sum.get();
    }
}
