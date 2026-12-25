package dev.leafcraft.goldleaf.telemetry;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Off-tick lock-free {@code Tier 1} published base-terrain block reader backed by
 * {@link LcaResidencyManager}'s immutable {@link LcaChunkResidencyCache.FrozenReadSnapshot}
 * instances ({@code goldleaf-ADR-056} {@code KTELEM-04}, {@code goldleaf-ADR-002},
 * {@code REQ-GL-OPS-010}).
 *
 * <p>Addresses worlds via opaque {@code int worldSlot} handles (zero per-query {@code String}
 * hashing), never triggers synchronous chunk loads ({@code S-005}), never reads mutable live
 * sections off-tick ({@code F-001..F-003}), and handles concurrent chunk eviction cleanly by
 * reading exclusively from immutable {@code FrozenReadSnapshot} references (returning {@code -1}
 * when unloaded or unpublished).</p>
 *
 * @governedBy goldleaf-ADR-056
 * @governedBy goldleaf-ADR-002
 * @governedBy goldleaf-ADR-005
 * @governedBy ADR-115
 * @trace REQ-GL-OPS-010
 * @trace S-002
 * @trace S-005
 * @trace F-001
 */
public final class PublishedTier1BlockReader
    implements GoldLeafKinematicTelemetryService.PublishedBlockStateProvider {

    /** Default Overworld minimum section Y ({@code y = -64}). */
    public static final int DEFAULT_MIN_SECTION_Y = -4;

    private record WorldBinding(String worldId, int minSectionY) {
    }

    private final LcaResidencyManager residencyManager;
    private final ConcurrentHashMap<Integer, WorldBinding> slotToWorld = new ConcurrentHashMap<>();

    public PublishedTier1BlockReader(final LcaResidencyManager residencyManager) {
        this.residencyManager = Objects.requireNonNull(residencyManager, "residencyManager");
    }

    /** Binds an opaque {@code worldSlot} to its canonical {@code worldId} and {@code minSectionY}. */
    public void bindWorld(final int worldSlot, final String worldId, final int minSectionY) {
        if (worldSlot <= 0) {
            throw new IllegalArgumentException("worldSlot must be > 0, got " + worldSlot);
        }
        this.slotToWorld.put(worldSlot, new WorldBinding(Objects.requireNonNull(worldId, "worldId"), minSectionY));
    }

    /** Removes a world binding on world unload ({@code S-002}). */
    public void unbindWorld(final int worldSlot) {
        this.slotToWorld.remove(worldSlot);
    }

    public void clear() {
        this.slotToWorld.clear();
    }

    /**
     * Reads the published Tier 1 runtime block state ID at {@code (worldSlot, x, y, z)} without
     * loading chunks or allocating objects ({@code S-005}, {@code F-001..F-003}).
     *
     * @return runtime block state ID, or {@code -1} if unloaded, evicted, or out of section bounds
     */
    @Override
    public int getPublishedBlockState(final int worldSlot, final int x, final int y, final int z) {
        final WorldBinding binding = this.slotToWorld.get(worldSlot);
        if (binding == null) {
            return -1;
        }
        final LcaChunkResidencyCache cache = this.residencyManager.getCacheIfPresent(binding.worldId());
        if (cache == null) {
            return -1;
        }
        final long chunkKey = CoordinateUtils.getChunkKey(x >> 4, z >> 4);
        final LcaChunkResidencyCache.@Nullable FrozenReadSnapshot snap = cache.getReadSnapshot(chunkKey);
        if (snap == null) {
            return -1;
        }
        final int sectionIndex = (y >> 4) - binding.minSectionY();
        if (sectionIndex < 0) {
            return -1;
        }
        return snap.readRuntimeStateId(sectionIndex, x & 15, y & 15, z & 15);
    }
}
