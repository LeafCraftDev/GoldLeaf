package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import io.papermc.paper.threadedregions.spi.VirtualSeamSpi;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Bounded per-world registry of active in-JVM local virtual seam edges and bridge-fence policy
 * ({@code goldleaf-ADR-061} Milestones 2-3, {@code REQ-GL-SCHED-009}).
 *
 * <p>Every world tracks at most {@value #MAX_SEAM_EDGES_PER_WORLD} undirected section edges with a
 * {@value #DEFAULT_SEAM_TTL_SECONDS}-second TTL. A single volatile {@code hasAnyActiveSeam} fast
 * flag ensures near-zero overhead on worlds with no active seams. Sustained cross-seam causal flux
 * meeting {@link GoldLeafContextualRegionSplitPolicy#STRONG_MERGE_FLUX_THRESHOLD} automatically
 * dissolves the seam edge so the neighboring regions re-merge for exact vanilla synchronous
 * locality ({@code goldleaf-ADR-008}, {@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-041, goldleaf-ADR-008
 * @trace REQ-GL-SCHED-009, F-001, S-002
 */
public final class VirtualSeamFenceRegistry implements VirtualSeamSpi.Provider {

    public static final int MAX_SEAM_EDGES_PER_WORLD = 1024;
    public static final long DEFAULT_SEAM_TTL_SECONDS = 60L;

    private final long seamTtlNanos;
    private final LongSupplier clockNanos;
    private final boolean requirePositiveMspt;
    private final ConcurrentHashMap<ServerLevel, WorldSeamState> byWorld = new ConcurrentHashMap<>();
    private final WorldSeamState nullWorldState = new WorldSeamState();

    private final AtomicLong seamsInstalled = new AtomicLong();
    private final AtomicLong seamsDissolvedByFlux = new AtomicLong();
    private final AtomicLong seamsExpired = new AtomicLong();
    private final AtomicLong minCutSplitsComputed = new AtomicLong();

    private volatile boolean enabled = true;

    public VirtualSeamFenceRegistry() {
        this(TimeUnit.SECONDS.toNanos(DEFAULT_SEAM_TTL_SECONDS), System::nanoTime, true);
    }

    public VirtualSeamFenceRegistry(final long seamTtlNanos, final LongSupplier clockNanos) {
        this(seamTtlNanos, clockNanos, true);
    }

    VirtualSeamFenceRegistry(
        final long seamTtlNanos,
        final LongSupplier clockNanos,
        final boolean requirePositiveMspt
    ) {
        this.seamTtlNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(100L), seamTtlNanos);
        this.clockNanos = clockNanos;
        this.requirePositiveMspt = requirePositiveMspt;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            this.clearAll();
        }
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public long seamsInstalled() {
        return this.seamsInstalled.get();
    }

    public long seamsDissolvedByFlux() {
        return this.seamsDissolvedByFlux.get();
    }

    public long seamsExpired() {
        return this.seamsExpired.get();
    }

    public long minCutSplitsComputed() {
        return this.minCutSplitsComputed.get();
    }

    public int activeEdgeCount(final @Nullable ServerLevel world) {
        final WorldSeamState state = this.stateIfPresent(world);
        return state != null ? state.edges.size() : 0;
    }

    public void clearAll() {
        for (final WorldSeamState state : this.byWorld.values()) {
            state.clear();
        }
        this.byWorld.clear();
        this.nullWorldState.clear();
    }

    @Override
    public boolean hasActiveSeams(final @Nullable ServerLevel world) {
        if (!this.enabled) {
            return false;
        }
        final WorldSeamState state = this.stateIfPresent(world);
        return state != null && state.hasAnyActiveSeam;
    }

    @Override
    public boolean isVirtualSeamEdge(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2
    ) {
        if (!this.enabled || (sx1 == sx2 && sz1 == sz2)) {
            return false;
        }
        final WorldSeamState state = this.stateIfPresent(world);
        if (state == null || !state.hasAnyActiveSeam) {
            return false;
        }
        final EdgeKey key = EdgeKey.of(sx1, sz1, sx2, sz2);
        final SeamEntry entry = state.edges.get(key);
        if (entry == null) {
            return false;
        }
        final long now = this.clockNanos.getAsLong();
        if (now >= entry.expiresAtNanos) {
            if (state.removeEdge(key, entry)) {
                this.seamsExpired.incrementAndGet();
            }
            return false;
        }
        return true;
    }

    @Override
    public boolean isSectionAdjacentToVirtualSeam(
        final @Nullable ServerLevel world,
        final int sx,
        final int sz
    ) {
        if (!this.enabled) {
            return false;
        }
        final WorldSeamState state = this.stateIfPresent(world);
        if (state == null || !state.hasAnyActiveSeam) {
            return false;
        }
        final AtomicInteger refs = state.adjacentSectionRefs.get(CoordinateUtils.getChunkKey(sx, sz));
        return refs != null && refs.get() > 0;
    }

    @Override
    public void installVirtualSeamEdge(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2,
        final long nowNanos
    ) {
        if (!this.enabled || (sx1 == sx2 && sz1 == sz2)) {
            return;
        }
        final WorldSeamState state = this.stateFor(world);
        final long effectiveNow = nowNanos > 0L ? nowNanos : this.clockNanos.getAsLong();
        final long expiresAt = effectiveNow + this.seamTtlNanos;
        final EdgeKey key = EdgeKey.of(sx1, sz1, sx2, sz2);
        if (state.edges.size() >= MAX_SEAM_EDGES_PER_WORLD && !state.edges.containsKey(key)) {
            state.evictExpired(effectiveNow, this.seamsExpired);
            if (state.edges.size() >= MAX_SEAM_EDGES_PER_WORLD) {
                return;
            }
        }
        if (state.putOrRefreshEdge(key, expiresAt)) {
            this.seamsInstalled.incrementAndGet();
        }
    }

    @Override
    public boolean dissolveVirtualSeamEdge(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2
    ) {
        if (sx1 == sx2 && sz1 == sz2) {
            return false;
        }
        final WorldSeamState state = this.stateIfPresent(world);
        if (state == null || !state.hasAnyActiveSeam) {
            return false;
        }
        return state.removeEdge(EdgeKey.of(sx1, sz1, sx2, sz2), null);
    }

    @Override
    public boolean recordCrossSeamCausalFlux(
        final @Nullable ServerLevel world,
        final int sx1,
        final int sz1,
        final int sx2,
        final int sz2
    ) {
        if (!this.enabled || (sx1 == sx2 && sz1 == sz2)) {
            return false;
        }
        final WorldSeamState state = this.stateIfPresent(world);
        if (state == null || !state.hasAnyActiveSeam) {
            return false;
        }
        final EdgeKey key = EdgeKey.of(sx1, sz1, sx2, sz2);
        final SeamEntry entry = state.edges.get(key);
        if (entry == null) {
            return false;
        }
        final int totalFlux = entry.fluxCount.incrementAndGet()
            + RegionSeamFluxTracker.queryWorldEdgeFlux(world, sx1, sz1, sx2, sz2);
        if (totalFlux >= GoldLeafContextualRegionSplitPolicy.STRONG_MERGE_FLUX_THRESHOLD) {
            if (state.removeEdge(key, entry)) {
                this.seamsDissolvedByFlux.incrementAndGet();
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean shouldFenceBridgeMerge(
        final @Nullable ServerLevel world,
        final long sourceRegionId,
        final double sourceRollingMspt5s,
        final long neighbourRegionId,
        final double neighbourRollingMspt5s,
        final int seamFluxScore,
        final long nowNanos
    ) {
        if (!this.enabled || sourceRegionId < 0L || neighbourRegionId < 0L || sourceRegionId == neighbourRegionId) {
            return false;
        }
        if (this.requirePositiveMspt && (sourceRollingMspt5s <= 0.0D || neighbourRollingMspt5s <= 0.0D)) {
            return false;
        }
        final ContextualRegionSplitSpi.Provider splitPolicy = ContextualRegionSplitSpi.get();
        if (splitPolicy == null) {
            return false;
        }
        return splitPolicy.shouldSkipEmptyHaloMerge(
            world,
            sourceRegionId,
            sourceRollingMspt5s,
            neighbourRegionId,
            neighbourRollingMspt5s,
            seamFluxScore,
            nowNanos
        );
    }

    @Override
    public byte @Nullable [] computeMinCutPartition(
        final @Nullable ServerLevel world,
        final long[] sectionKeys,
        final int[] sectionLoads,
        final int[] sectionPlayers,
        final int sectionCount,
        final int mergeRadius
    ) {
        if (!this.enabled) {
            return null;
        }
        final byte[] result = LoadWeightedMinCutPartitioner.partition(
            world,
            sectionKeys,
            sectionLoads,
            sectionPlayers,
            sectionCount,
            mergeRadius
        );
        if (result != null) {
            this.minCutSplitsComputed.incrementAndGet();
        }
        return result;
    }

    @Override
    public void clearWorld(final @Nullable ServerLevel world) {
        if (world == null) {
            this.nullWorldState.clear();
            return;
        }
        final WorldSeamState removed = this.byWorld.remove(world);
        if (removed != null) {
            removed.clear();
        }
    }

    private @Nullable WorldSeamState stateIfPresent(final @Nullable ServerLevel world) {
        return world == null ? this.nullWorldState : this.byWorld.get(world);
    }

    private WorldSeamState stateFor(final @Nullable ServerLevel world) {
        if (world == null) {
            return this.nullWorldState;
        }
        return this.byWorld.computeIfAbsent(world, ignored -> new WorldSeamState());
    }

    private record EdgeKey(long lowKey, long highKey) {
        static EdgeKey of(final int sx1, final int sz1, final int sx2, final int sz2) {
            final long k1 = CoordinateUtils.getChunkKey(sx1, sz1);
            final long k2 = CoordinateUtils.getChunkKey(sx2, sz2);
            return k1 <= k2 ? new EdgeKey(k1, k2) : new EdgeKey(k2, k1);
        }
    }

    private static final class SeamEntry {
        volatile long expiresAtNanos;
        final AtomicInteger fluxCount = new AtomicInteger();

        SeamEntry(final long expiresAtNanos) {
            this.expiresAtNanos = expiresAtNanos;
        }
    }

    private static final class WorldSeamState {
        final ConcurrentHashMap<EdgeKey, SeamEntry> edges = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, AtomicInteger> adjacentSectionRefs = new ConcurrentHashMap<>();
        volatile boolean hasAnyActiveSeam;

        boolean putOrRefreshEdge(final EdgeKey key, final long expiresAtNanos) {
            final SeamEntry existing = this.edges.get(key);
            if (existing != null) {
                existing.expiresAtNanos = expiresAtNanos;
                return false;
            }
            final SeamEntry created = new SeamEntry(expiresAtNanos);
            final SeamEntry raced = this.edges.putIfAbsent(key, created);
            if (raced != null) {
                raced.expiresAtNanos = expiresAtNanos;
                return false;
            }
            this.incrementSectionRef(key.lowKey);
            this.incrementSectionRef(key.highKey);
            this.hasAnyActiveSeam = true;
            return true;
        }

        boolean removeEdge(final EdgeKey key, final @Nullable SeamEntry expected) {
            final boolean removed = expected != null
                ? this.edges.remove(key, expected)
                : this.edges.remove(key) != null;
            if (!removed) {
                return false;
            }
            this.decrementSectionRef(key.lowKey);
            this.decrementSectionRef(key.highKey);
            if (this.edges.isEmpty()) {
                this.hasAnyActiveSeam = false;
            }
            return true;
        }

        void evictExpired(final long nowNanos, final AtomicLong expiredCounter) {
            for (final Map.Entry<EdgeKey, SeamEntry> entry : this.edges.entrySet()) {
                if (nowNanos >= entry.getValue().expiresAtNanos) {
                    if (this.removeEdge(entry.getKey(), entry.getValue())) {
                        expiredCounter.incrementAndGet();
                    }
                }
            }
        }

        void clear() {
            this.edges.clear();
            this.adjacentSectionRefs.clear();
            this.hasAnyActiveSeam = false;
        }

        private void incrementSectionRef(final long sectionKey) {
            this.adjacentSectionRefs.compute(sectionKey, (k, v) -> {
                if (v == null) {
                    return new AtomicInteger(1);
                }
                v.incrementAndGet();
                return v;
            });
        }

        private void decrementSectionRef(final long sectionKey) {
            this.adjacentSectionRefs.computeIfPresent(sectionKey, (k, v) -> v.decrementAndGet() <= 0 ? null : v);
        }
    }
}
