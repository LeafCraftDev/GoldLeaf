package dev.leafcraft.goldleaf.compat;

import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperCompatStatusSpi.EntityStatusSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.RegionStatusDelta;
import io.papermc.paper.spi.PaperCompatStatusSpi.ServerMetricsSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedEntityStatus;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedServerMetrics;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Lock-free Global Status Plane ({@code goldleaf-ADR-044} §3.2, {@code COMPAT-01}, {@code COMPAT-02},
 * {@code COMPAT-03}, {@code S-005}).
 *
 * <p>Architecture highlights:</p>
 * <ul>
 *   <li>Active automatically out of the box (dormant at {@code ~0 ns}, zero allocations under
 *       {@code -Dgoldleaf.locality.strict=true} when no consumer subscribes).</li>
 *   <li>Player join handoffs synchronously seed {@link EntityStatusSnapshot} <em>before</em>
 *       publishing the player onto the immutable online roster, preventing cold-miss {@code null}s.</li>
 *   <li>Owning region threads push compact {@link RegionStatusDelta} entries into a lock-free MPSC
 *       queue drained exclusively by the single-writer global tick thread, replacing only touched
 *       entries in {@code ConcurrentHashMap<UUID, EntityStatusSnapshot>} and avoiding {@code O(N)}
 *       per-tick full-map copies.</li>
 *   <li>Online roster swaps strictly on join/quit; {@link ServerMetricsSnapshot} publishes via
 *       single-writer {@code VarHandle#setRelease} / reader {@code getAcquire} RCU.</li>
 * </ul>
 */
public final class GlobalStatusPlane implements PaperCompatStatusSpi.Provider {

    private static final double NANOS_PER_MS = 1_000_000.0D;
    private static final double TARGET_TICK_MS = 50.0D;
    public static final int ENTITY_HISTORY_RING_CAPACITY = 64;
    public static final int METRICS_HISTORY_RING_CAPACITY = 128;
    private static final VarHandle METRICS_HANDLE;
    private static final VarHandle ROSTER_HANDLE;

    static {
        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();
            METRICS_HANDLE = lookup.findVarHandle(GlobalStatusPlane.class, "metricsSnapshot", ServerMetricsSnapshot.class);
            ROSTER_HANDLE = lookup.findVarHandle(GlobalStatusPlane.class, "onlineRoster", List.class);
        } catch (final ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static final GlobalStatusPlane GLOBAL = new GlobalStatusPlane();

    private final ConcurrentHashMap<UUID, EntityStatusSnapshot> entityTable = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, EntityHistoryRing> entityHistory = new ConcurrentHashMap<>();
    private final MetricsHistoryRing metricsHistory = new MetricsHistoryRing(METRICS_HISTORY_RING_CAPACITY);
    private final ConcurrentLinkedQueue<RegionStatusDelta> deltaQueue = new ConcurrentLinkedQueue<>();
    private final Set<UUID> mutableRosterIds = new LinkedHashSet<>();
    private final Object rosterSwapMonitor = new Object();
    private final LongSupplier wallClockMillis;

    @SuppressWarnings("unused") // accessed via ROSTER_HANDLE
    private List<UUID> onlineRoster = List.of();

    @SuppressWarnings("unused") // accessed via METRICS_HANDLE
    private ServerMetricsSnapshot metricsSnapshot = ServerMetricsSnapshot.INITIAL;

    private final ConcurrentHashMap<Long, Long> regionLastDurationNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, Integer>> worldTileEntities =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, long[]> worldForceLoadedSnapshots = new ConcurrentHashMap<>();
    private final Object forceLoadWriterLock = new Object();

    private final LongAdder deltasPublished = new LongAdder();
    private final LongAdder deltasDrained = new LongAdder();
    private volatile boolean explicitConsumerSubscribed = false;

    public GlobalStatusPlane() {
        this(System::currentTimeMillis);
    }

    public GlobalStatusPlane(final LongSupplier wallClockMillis) {
        this.wallClockMillis = Objects.requireNonNull(wallClockMillis, "wallClockMillis");
    }

    public static GlobalStatusPlane global() {
        return GLOBAL;
    }

    public void setExplicitConsumerSubscribed(final boolean subscribed) {
        this.explicitConsumerSubscribed = subscribed;
    }

    @Override
    public boolean isStatusPlaneActive() {
        return !PaperCompatLocalitySpi.isStrictLocalityMode() || this.explicitConsumerSubscribed;
    }

    @Override
    public void seedPlayerJoin(final EntityStatusSnapshot initialSnapshot) {
        Objects.requireNonNull(initialSnapshot, "initialSnapshot");
        if (!isStatusPlaneActive()) {
            return;
        }
        // Seed per-UUID record BEFORE swapping roster so no off-region reader ever sees a cold-miss null.
        this.entityTable.put(initialSnapshot.entityId(), initialSnapshot);
        recordEntityHistory(initialSnapshot, this.wallClockMillis.getAsLong());
        synchronized (this.rosterSwapMonitor) {
            if (this.mutableRosterIds.add(initialSnapshot.entityId())) {
                ROSTER_HANDLE.setRelease(this, List.copyOf(this.mutableRosterIds));
            }
        }
    }

    @Override
    public void publishRegionStatusDelta(final RegionStatusDelta delta) {
        Objects.requireNonNull(delta, "delta");
        if (!isStatusPlaneActive()) {
            return;
        }
        this.deltaQueue.add(delta);
        this.deltasPublished.increment();
    }

    @Override
    public void onPlayerQuit(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        synchronized (this.rosterSwapMonitor) {
            if (this.mutableRosterIds.remove(playerId)) {
                ROSTER_HANDLE.setRelease(this, List.copyOf(this.mutableRosterIds));
            }
        }
        this.entityTable.remove(playerId);
        this.entityHistory.remove(playerId);
    }

    /**
     * Single-writer global-tick drain: consumes all pending {@link RegionStatusDelta} entries
     * without taking locks on ticking regions.
     */
    @Override
    public int drainPendingDeltas() {
        if (!isStatusPlaneActive()) {
            return 0;
        }
        int drained = 0;
        RegionStatusDelta delta;
        while ((delta = this.deltaQueue.poll()) != null) {
            final UUID id = delta.snapshot().entityId();
            if (delta.removed()) {
                this.entityTable.remove(id);
                this.entityHistory.remove(id);
            } else {
                this.entityTable.put(id, delta.snapshot());
                recordEntityHistory(delta.snapshot(), this.wallClockMillis.getAsLong());
            }
            drained++;
        }
        if (drained > 0) {
            this.deltasDrained.add(drained);
        }
        return drained;
    }

    @Override
    public @Nullable EntityStatusSnapshot getEntityStatus(final UUID entityId) {
        if (entityId == null || !isStatusPlaneActive()) {
            return null;
        }
        return this.entityTable.get(entityId);
    }

    @Override
    public @Nullable TimestampedEntityStatus getEntityStatusAtTick(final UUID entityId, final long targetTick) {
        if (entityId == null || !isStatusPlaneActive()) {
            return null;
        }
        final EntityHistoryRing ring = this.entityHistory.get(entityId);
        return ring != null ? ring.findAtOrBeforeTick(targetTick) : null;
    }

    @Override
    public @Nullable TimestampedEntityStatus getEntityStatusAtWallTime(
        final UUID entityId,
        final long targetWallTimeMillis
    ) {
        if (entityId == null || !isStatusPlaneActive()) {
            return null;
        }
        final EntityHistoryRing ring = this.entityHistory.get(entityId);
        return ring != null ? ring.findAtOrBeforeWallTime(targetWallTimeMillis) : null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<UUID> getOnlinePlayerIds() {
        if (!isStatusPlaneActive()) {
            return List.of();
        }
        return (List<UUID>) ROSTER_HANDLE.getAcquire(this);
    }

    @Override
    public ServerMetricsSnapshot getServerMetrics() {
        return (ServerMetricsSnapshot) METRICS_HANDLE.getAcquire(this);
    }

    @Override
    public @Nullable TimestampedServerMetrics getServerMetricsAtWallTime(final long targetWallTimeMillis) {
        if (!isStatusPlaneActive()) {
            return null;
        }
        return this.metricsHistory.findAtOrBeforeWallTime(targetWallTimeMillis);
    }

    @Override
    public void recordRegionTickMetrics(
        final long regionId,
        final String worldId,
        final long durationNanos,
        final int playerCount,
        final int chunkCount
    ) {
        if (!isStatusPlaneActive()) {
            return;
        }
        this.regionLastDurationNanos.put(regionId, Math.max(0L, durationNanos));
        republishMetricsSnapshot();
    }

    private final Object metricsWriterLock = new Object();

    private void republishMetricsSnapshot() {
        synchronized (this.metricsWriterLock) {
            int regionCount = 0;
            long totalNanos = 0L;
            long worstNanos = 0L;
            for (final Long nanos : this.regionLastDurationNanos.values()) {
                regionCount++;
                totalNanos += nanos;
                if (nanos > worstNanos) {
                    worstNanos = nanos;
                }
            }
            final double avgMs = regionCount > 0 ? (totalNanos / (double) regionCount) / NANOS_PER_MS : 0.0D;
            final double worstMs = worstNanos / NANOS_PER_MS;
            final double instantTps = worstMs <= TARGET_TICK_MS ? 20.0D : Math.max(0.0D, 1000.0D / worstMs);
            final ServerMetricsSnapshot prev = (ServerMetricsSnapshot) METRICS_HANDLE.getAcquire(this);
            final double tps1m = prev.publishedEpochNanos() == 0L ? instantTps : (prev.tps1m() * 0.95D + instantTps * 0.05D);
            final double tps5m = prev.publishedEpochNanos() == 0L ? instantTps : (prev.tps5m() * 0.98D + instantTps * 0.02D);
            final double tps15m = prev.publishedEpochNanos() == 0L ? instantTps : (prev.tps15m() * 0.99D + instantTps * 0.01D);
            final ServerMetricsSnapshot next = new ServerMetricsSnapshot(
                tps1m,
                tps5m,
                tps15m,
                avgMs,
                regionCount,
                System.nanoTime()
            );
            METRICS_HANDLE.setRelease(this, next);
            this.metricsHistory.record(new TimestampedServerMetrics(next, this.wallClockMillis.getAsLong()));
        }
    }

    @Override
    public void updateWorldTickableTileEntities(final String worldName, final long regionId, final int count) {
        Objects.requireNonNull(worldName, "worldName");
        if (!isStatusPlaneActive()) {
            return;
        }
        final ConcurrentHashMap<Long, Integer> byRegion =
            this.worldTileEntities.computeIfAbsent(worldName, ignored -> new ConcurrentHashMap<>());
        if (count <= 0) {
            byRegion.remove(regionId);
        } else {
            byRegion.put(regionId, count);
        }
    }

    @Override
    public int getWorldTickableTileEntities(final String worldName) {
        Objects.requireNonNull(worldName, "worldName");
        final ConcurrentHashMap<Long, Integer> byRegion = this.worldTileEntities.get(worldName);
        if (byRegion == null) {
            return 0;
        }
        int sum = 0;
        for (final Integer count : byRegion.values()) {
            sum += count;
        }
        return sum;
    }

    @Override
    public void updateForceLoadedChunk(final String worldName, final long chunkKey, final boolean forceLoaded) {
        Objects.requireNonNull(worldName, "worldName");
        synchronized (this.forceLoadWriterLock) {
            final long[] existing = this.worldForceLoadedSnapshots.getOrDefault(worldName, new long[0]);
            final int idx = Arrays.binarySearch(existing, chunkKey);
            if (forceLoaded) {
                if (idx >= 0) {
                    return;
                }
                final int insertAt = -(idx + 1);
                final long[] next = new long[existing.length + 1];
                System.arraycopy(existing, 0, next, 0, insertAt);
                next[insertAt] = chunkKey;
                System.arraycopy(existing, insertAt, next, insertAt + 1, existing.length - insertAt);
                this.worldForceLoadedSnapshots.put(worldName, next);
            } else {
                if (idx < 0) {
                    return;
                }
                if (existing.length == 1) {
                    this.worldForceLoadedSnapshots.remove(worldName);
                } else {
                    final long[] next = new long[existing.length - 1];
                    System.arraycopy(existing, 0, next, 0, idx);
                    System.arraycopy(existing, idx + 1, next, idx, existing.length - idx - 1);
                    this.worldForceLoadedSnapshots.put(worldName, next);
                }
            }
        }
    }

    @Override
    public boolean isChunkForceLoaded(final String worldName, final long chunkKey) {
        Objects.requireNonNull(worldName, "worldName");
        final long[] snapshot = this.worldForceLoadedSnapshots.get(worldName);
        return snapshot != null && Arrays.binarySearch(snapshot, chunkKey) >= 0;
    }

    @Override
    public long[] getForceLoadedChunks(final String worldName) {
        Objects.requireNonNull(worldName, "worldName");
        final long[] snapshot = this.worldForceLoadedSnapshots.get(worldName);
        return snapshot != null ? snapshot.clone() : new long[0];
    }

    public long deltasPublished() {
        return this.deltasPublished.sum();
    }

    public long deltasDrained() {
        return this.deltasDrained.sum();
    }

    public int trackedEntityCount() {
        return this.entityTable.size();
    }

    public void resetForTest() {
        this.entityTable.clear();
        this.entityHistory.clear();
        this.metricsHistory.clear();
        this.deltaQueue.clear();
        synchronized (this.rosterSwapMonitor) {
            this.mutableRosterIds.clear();
            ROSTER_HANDLE.setRelease(this, List.of());
        }
        METRICS_HANDLE.setRelease(this, ServerMetricsSnapshot.INITIAL);
        this.regionLastDurationNanos.clear();
        this.worldTileEntities.clear();
        this.worldForceLoadedSnapshots.clear();
        this.deltasPublished.reset();
        this.deltasDrained.reset();
        this.explicitConsumerSubscribed = false;
    }

    private void recordEntityHistory(final EntityStatusSnapshot snapshot, final long wallTimeMillis) {
        final EntityHistoryRing ring = this.entityHistory.computeIfAbsent(
            snapshot.entityId(),
            ignored -> new EntityHistoryRing(ENTITY_HISTORY_RING_CAPACITY)
        );
        ring.record(new TimestampedEntityStatus(snapshot, wallTimeMillis));
    }

    /**
     * Bounded lock-free-reader time-series ring for per-entity {@link TimestampedEntityStatus} snapshots.
     */
    private static final class EntityHistoryRing {
        private final int capacity;
        private final int mask;
        private final AtomicReferenceArray<TimestampedEntityStatus> slots;
        private final AtomicLong writeSeq = new AtomicLong(0L);

        EntityHistoryRing(final int capacity) {
            this.capacity = capacity;
            this.mask = capacity - 1;
            this.slots = new AtomicReferenceArray<>(capacity);
        }

        synchronized void record(final TimestampedEntityStatus entry) {
            final long w = this.writeSeq.getPlain();
            this.slots.setRelease((int) (w & this.mask), entry);
            this.writeSeq.setRelease(w + 1L);
        }

        @Nullable TimestampedEntityStatus findAtOrBeforeTick(final long targetTick) {
            final long w = this.writeSeq.getAcquire();
            if (w <= 0L) {
                return null;
            }
            final long oldest = Math.max(0L, w - this.capacity);
            TimestampedEntityStatus best = null;
            for (long idx = w - 1L; idx >= oldest; idx--) {
                final TimestampedEntityStatus candidate = this.slots.getAcquire((int) (idx & this.mask));
                if (candidate == null) {
                    continue;
                }
                final long tick = candidate.snapshot().publishedTick();
                if (tick <= targetTick && (best == null || tick > best.snapshot().publishedTick())) {
                    best = candidate;
                }
            }
            return best;
        }

        @Nullable TimestampedEntityStatus findAtOrBeforeWallTime(final long targetWallTimeMillis) {
            final long w = this.writeSeq.getAcquire();
            if (w <= 0L) {
                return null;
            }
            final long oldest = Math.max(0L, w - this.capacity);
            TimestampedEntityStatus best = null;
            for (long idx = w - 1L; idx >= oldest; idx--) {
                final TimestampedEntityStatus candidate = this.slots.getAcquire((int) (idx & this.mask));
                if (candidate == null) {
                    continue;
                }
                final long wt = candidate.publishedWallTimeMillis();
                if (wt <= targetWallTimeMillis && (best == null || wt >= best.publishedWallTimeMillis())) {
                    best = candidate;
                }
            }
            return best;
        }
    }

    /**
     * Bounded lock-free-reader time-series ring for {@link TimestampedServerMetrics} snapshots.
     */
    private static final class MetricsHistoryRing {
        private final int capacity;
        private final int mask;
        private final AtomicReferenceArray<TimestampedServerMetrics> slots;
        private final AtomicLong writeSeq = new AtomicLong(0L);

        MetricsHistoryRing(final int capacity) {
            this.capacity = capacity;
            this.mask = capacity - 1;
            this.slots = new AtomicReferenceArray<>(capacity);
        }

        synchronized void record(final TimestampedServerMetrics entry) {
            final long w = this.writeSeq.getPlain();
            this.slots.setRelease((int) (w & this.mask), entry);
            this.writeSeq.setRelease(w + 1L);
        }

        synchronized void clear() {
            this.writeSeq.setRelease(0L);
            for (int i = 0; i < this.capacity; i++) {
                this.slots.setRelease(i, null);
            }
        }

        @Nullable TimestampedServerMetrics findAtOrBeforeWallTime(final long targetWallTimeMillis) {
            final long w = this.writeSeq.getAcquire();
            if (w <= 0L) {
                return null;
            }
            final long oldest = Math.max(0L, w - this.capacity);
            TimestampedServerMetrics best = null;
            for (long idx = w - 1L; idx >= oldest; idx--) {
                final TimestampedServerMetrics candidate = this.slots.getAcquire((int) (idx & this.mask));
                if (candidate == null) {
                    continue;
                }
                final long wt = candidate.publishedWallTimeMillis();
                if (wt <= targetWallTimeMillis && (best == null || wt >= best.publishedWallTimeMillis())) {
                    best = candidate;
                }
            }
            return best;
        }
    }
}
