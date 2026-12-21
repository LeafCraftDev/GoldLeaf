package dev.leafcraft.goldleaf.telemetry;

import dev.leafcraft.goldleaf.audit.RegionAuditRing;
import io.github.dailystruggle.anvil.kinematics.VoxelDeltaRing;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/**
 * Non-allocating {@code LocalVoxelDeltaView} unifying {@link RegionAuditRing}'s recent-tail
 * spatial-mask view (when {@code history.actions.enabled = true}) with standalone off-heap
 * {@link VoxelDeltaRing} instances (when {@code history.actions.enabled = false}) and
 * {@link KinematicTelemetryService.EffectiveCollisionResolver} override precedence
 * ({@code goldleaf-ADR-056} {@code KTELEM-04}, {@code goldleaf-ADR-055}, {@code REQ-GL-OPS-010}).
 *
 * <p>Addresses worlds by opaque {@code int worldSlot} handles (zero hot-path {@code String}
 * hashing), short-circuits clean AABB queries in {@code O(1)} via 64-bit chunk spatial Bloom
 * bitmasks (zero LRU caches per {@code Rule D-011}), and performs zero synchronous chunk loads
 * ({@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-056
 * @governedBy goldleaf-ADR-055
 * @governedBy goldleaf-ADR-013
 * @governedBy ADR-115
 * @trace REQ-GL-OPS-010
 * @trace S-002
 * @trace S-005
 */
public final class LocalVoxelDeltaService {

    private final ConcurrentHashMap<Integer, CopyOnWriteArrayList<RegionAuditRing>> worldAuditRings =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, VoxelDeltaRing> standaloneDeltaRings =
        new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<KinematicTelemetryService.EffectiveCollisionResolver> resolvers =
        new CopyOnWriteArrayList<>();

    /** Attaches a per-region {@link RegionAuditRing} to {@code worldSlot} for shared zero-copy tail queries. */
    public void attachRegionAuditRing(final int worldSlot, final RegionAuditRing ring) {
        Objects.requireNonNull(ring, "ring");
        if (worldSlot <= 0) {
            throw new IllegalArgumentException("worldSlot must be > 0");
        }
        final CopyOnWriteArrayList<RegionAuditRing> list =
            this.worldAuditRings.computeIfAbsent(worldSlot, ignored -> new CopyOnWriteArrayList<>());
        if (!list.contains(ring)) {
            list.add(ring);
        }
    }

    /** Detaches a {@link RegionAuditRing} on region unload ({@code S-002}). */
    public void detachRegionAuditRing(final int worldSlot, final RegionAuditRing ring) {
        final CopyOnWriteArrayList<RegionAuditRing> list = this.worldAuditRings.get(worldSlot);
        if (list != null && ring != null) {
            list.remove(ring);
        }
    }

    /** Binds a standalone {@link VoxelDeltaRing} fallback for {@code worldSlot} when audit rings are absent. */
    public void attachStandaloneDeltaRing(final int worldSlot, final VoxelDeltaRing ring) {
        Objects.requireNonNull(ring, "ring");
        if (worldSlot <= 0) {
            throw new IllegalArgumentException("worldSlot must be > 0");
        }
        this.standaloneDeltaRings.put(worldSlot, ring);
    }

    /** Removes all rings attached to {@code worldSlot} on world unload ({@code S-002}). */
    public void unregisterWorld(final int worldSlot) {
        this.worldAuditRings.remove(worldSlot);
        this.standaloneDeltaRings.remove(worldSlot);
    }

    public void registerEffectiveCollisionResolver(
        final KinematicTelemetryService.EffectiveCollisionResolver resolver
    ) {
        Objects.requireNonNull(resolver, "resolver");
        if (!this.resolvers.contains(resolver)) {
            this.resolvers.add(resolver);
        }
    }

    public void unregisterEffectiveCollisionResolver(
        final KinematicTelemetryService.EffectiveCollisionResolver resolver
    ) {
        if (resolver != null) {
            this.resolvers.remove(resolver);
        }
    }

    /**
     * Resolves the effective runtime block state for {@code (actorSlotId, worldSlot, x, y, z)},
     * consulting registered {@link KinematicTelemetryService.EffectiveCollisionResolver} hooks
     * before falling back to {@code baseStateId} ({@code KTELEM-04}).
     */
    public int resolveEffectiveBlockState(
        final int actorSlotId,
        final int worldSlot,
        final int x,
        final int y,
        final int z,
        final int baseStateId
    ) {
        for (final KinematicTelemetryService.EffectiveCollisionResolver resolver : this.resolvers) {
            final int override = resolver.resolveEffectiveBlockState(actorSlotId, worldSlot, x, y, z);
            if (override >= 0) {
                return override;
            }
        }
        return baseStateId;
    }

    /**
     * Queries recent local voxel deltas inside {@code [minX..maxX, minY..maxY, minZ..maxZ]} with
     * {@code mutationSeq > sinceMutationSeq} using {@code O(1)} 64-bit chunk spatial Bloom
     * short-circuiting and {@code 0} heap allocations ({@code KTELEM-04}, {@code S-005}).
     *
     * <p>Prefers attached {@link RegionAuditRing} recent tails when present, falling back to the
     * standalone {@link VoxelDeltaRing} when {@code history.actions.enabled = false}.</p>
     */
    public int forEachRecentVoxelDelta(
        final int worldSlot,
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long sinceMutationSeq,
        final KinematicTelemetryService.VoxelDeltaVisitor visitor
    ) {
        Objects.requireNonNull(visitor, "visitor");
        final @Nullable List<RegionAuditRing> auditRings = this.worldAuditRings.get(worldSlot);
        if (auditRings != null && !auditRings.isEmpty()) {
            int visited = 0;
            for (final RegionAuditRing ring : auditRings) {
                visited +=
                    ring.forEachRecentInAabb(
                        minX,
                        minY,
                        minZ,
                        maxX,
                        maxY,
                        maxZ,
                        sinceMutationSeq,
                        0L,
                        visitor::accept
                    );
            }
            return visited;
        }
        final @Nullable VoxelDeltaRing standalone = this.standaloneDeltaRings.get(worldSlot);
        if (standalone == null) {
            return 0;
        }
        return standalone.forEachInAabb(
            minX, minY, minZ, maxX, maxY, maxZ, sinceMutationSeq, visitor::accept);
    }

    public void clear() {
        this.worldAuditRings.clear();
        this.standaloneDeltaRings.clear();
        this.resolvers.clear();
    }
}
