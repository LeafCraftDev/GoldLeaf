package dev.leafcraft.goldleaf.commands;

import io.papermc.paper.spi.PaperCommandContinuationSpi.RegionKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Region-partitioned, zero-lock multi-region selector coordinator ({@code goldleaf-ADR-060},
 * {@code REQ-GL-COMPAT-011}, {@code F-001}, {@code S-005}).
 *
 * <p>Evaluates entity selector predicates strictly on each candidate entity's owning region tick
 * thread over a pre-snapshotted list of active regions (never queuing chunk tasks while holding
 * {@code ThreadedRegionizer}'s read lock), produces deterministic selector order
 * ({@code ARBITRARY}, {@code NEAREST}, {@code FURTHEST}), and groups consecutive targets by owning
 * {@link RegionKey} so cross-region command execution takes at most {@code R} region hops rather
 * than {@code N_entities} hops.</p>
 *
 * @governedBy goldleaf-ADR-060, goldleaf-ADR-044
 * @trace REQ-GL-COMPAT-011
 */
public final class RegionalSelectorCoordinator {

    public enum SelectorOrder {
        ARBITRARY,
        NEAREST,
        FURTHEST
    }

    public record MatchedEntityHandle<E>(
        UUID entityId,
        int numericId,
        RegionKey regionKey,
        double x,
        double y,
        double z,
        E handle
    ) {
        public MatchedEntityHandle {
            Objects.requireNonNull(entityId, "entityId");
            Objects.requireNonNull(regionKey, "regionKey");
            Objects.requireNonNull(handle, "handle");
        }

        public double distanceSqrTo(final double ox, final double oy, final double oz) {
            final double dx = this.x - ox;
            final double dy = this.y - oy;
            final double dz = this.z - oz;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    public record RegionProbeTask<E>(
        RegionKey regionKey,
        Executor regionExecutor,
        Supplier<List<MatchedEntityHandle<E>>> owningThreadProbe
    ) {
        public RegionProbeTask {
            Objects.requireNonNull(regionKey, "regionKey");
            Objects.requireNonNull(regionExecutor, "regionExecutor");
            Objects.requireNonNull(owningThreadProbe, "owningThreadProbe");
        }
    }

    private RegionalSelectorCoordinator() {
    }

    /**
     * Probes every pre-snapshotted region strictly on its own tick thread ({@code F-001}), collects
     * immutable match handles, sorts deterministically per {@code order}, and caps to {@code limit}.
     */
    public static <E> CompletableFuture<List<MatchedEntityHandle<E>>> probeRegionsAsync(
        final List<RegionProbeTask<E>> snapshotProbes,
        final SelectorOrder order,
        final double originX,
        final double originY,
        final double originZ,
        final int maxResults
    ) {
        Objects.requireNonNull(snapshotProbes, "snapshotProbes");
        Objects.requireNonNull(order, "order");
        if (snapshotProbes.isEmpty() || maxResults <= 0) {
            return CompletableFuture.completedFuture(List.of());
        }

        final CompletableFuture<List<MatchedEntityHandle<E>>> resultFuture = new CompletableFuture<>();
        final ConcurrentHashMap<RegionKey, List<MatchedEntityHandle<E>>> perRegion = new ConcurrentHashMap<>();
        final AtomicInteger remaining = new AtomicInteger(snapshotProbes.size());

        for (final RegionProbeTask<E> probe : snapshotProbes) {
            probe.regionExecutor().execute(() -> {
                try {
                    final List<MatchedEntityHandle<E>> local = probe.owningThreadProbe().get();
                    if (local != null && !local.isEmpty()) {
                        perRegion.put(probe.regionKey(), List.copyOf(local));
                    }
                } catch (final Throwable t) {
                    resultFuture.completeExceptionally(t);
                    return;
                }
                if (remaining.decrementAndGet() == 0 && !resultFuture.isDone()) {
                    resultFuture.complete(mergeAndSort(perRegion, order, originX, originY, originZ, maxResults));
                }
            });
        }
        return resultFuture;
    }

    public static <E> List<MatchedEntityHandle<E>> mergeAndSort(
        final Map<RegionKey, List<MatchedEntityHandle<E>>> perRegionMatches,
        final SelectorOrder order,
        final double originX,
        final double originY,
        final double originZ,
        final int maxResults
    ) {
        final List<RegionKey> sortedKeys = new ArrayList<>(perRegionMatches.keySet());
        sortedKeys.sort(Comparator.naturalOrder());

        final List<MatchedEntityHandle<E>> combined = new ArrayList<>();
        for (final RegionKey key : sortedKeys) {
            final List<MatchedEntityHandle<E>> list = perRegionMatches.get(key);
            if (list != null) {
                combined.addAll(list);
            }
        }

        if (combined.size() > 1) {
            switch (order) {
                case ARBITRARY -> combined.sort(
                    Comparator.<MatchedEntityHandle<E>, RegionKey>comparing(MatchedEntityHandle::regionKey)
                        .thenComparingInt(MatchedEntityHandle::numericId)
                        .thenComparing(MatchedEntityHandle::entityId)
                );
                case NEAREST -> combined.sort(
                    Comparator.<MatchedEntityHandle<E>>comparingDouble(h -> h.distanceSqrTo(originX, originY, originZ))
                        .thenComparing(MatchedEntityHandle::regionKey)
                        .thenComparingInt(MatchedEntityHandle::numericId)
                );
                case FURTHEST -> combined.sort(
                    Comparator.<MatchedEntityHandle<E>>comparingDouble(h -> h.distanceSqrTo(originX, originY, originZ))
                        .reversed()
                        .thenComparing(MatchedEntityHandle::regionKey)
                        .thenComparingInt(MatchedEntityHandle::numericId)
                );
            }
        }

        if (combined.size() > maxResults) {
            return List.copyOf(combined.subList(0, maxResults));
        }
        return List.copyOf(combined);
    }

    /**
     * Groups handles by owning {@link RegionKey} while preserving encounter order of regions and
     * entities within each region (yields at most {@code R} batches for {@code R} active regions).
     */
    public static <E> List<Map.Entry<RegionKey, List<E>>> groupByRegion(
        final List<E> items,
        final Function<E, RegionKey> regionResolver
    ) {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(regionResolver, "regionResolver");
        final Map<RegionKey, List<E>> grouped = new LinkedHashMap<>();
        for (final E item : items) {
            final RegionKey key = Objects.requireNonNull(regionResolver.apply(item), "regionKey");
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
        }
        return new ArrayList<>(grouped.entrySet());
    }

    /**
     * Groups handles into consecutive same-region runs so strict cross-region sort order
     * (e.g. {@code sort=nearest} interleaving Region A -> Region B -> Region A) is preserved
     * verbatim while still coalescing adjacent same-region entities into a single hop.
     */
    public static <E> List<Map.Entry<RegionKey, List<E>>> groupConsecutiveRuns(
        final List<E> items,
        final Function<E, RegionKey> regionResolver
    ) {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(regionResolver, "regionResolver");
        final List<Map.Entry<RegionKey, List<E>>> runs = new ArrayList<>();
        RegionKey currentKey = null;
        List<E> currentRun = null;
        for (final E item : items) {
            final RegionKey key = Objects.requireNonNull(regionResolver.apply(item), "regionKey");
            if (currentKey == null || !currentKey.equals(key)) {
                currentKey = key;
                currentRun = new ArrayList<>();
                runs.add(Map.entry(currentKey, currentRun));
            }
            currentRun.add(item);
        }
        return runs;
    }
}
