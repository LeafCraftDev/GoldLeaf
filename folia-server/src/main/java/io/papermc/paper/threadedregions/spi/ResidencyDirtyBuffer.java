package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.spi.ChunkResidencySpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.Arrays;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Per-region dirty chunk residency key buffer stored in {@link PaperRegionLocals#RESIDENCY_DIRTY}
 * ({@code goldleaf-ADR-046}, {@code REGION-01}).
 *
 * <p>Preserves dirty chunk keys across region merge and split transitions so tick-end residency
 * commits are never lost on region churn ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-040
 * @trace REGION-01, REGION-06, F-001, S-002
 */
public final class ResidencyDirtyBuffer {

    private long @Nullable [] dirtyKeys;
    private int dirtyCount;
    private long lastDirtyKey = Long.MIN_VALUE;

    public void record(final int chunkX, final int chunkZ) {
        this.recordKey(CoordinateUtils.getChunkKey(chunkX, chunkZ));
    }

    public void recordKey(final long key) {
        if (this.dirtyCount > 0 && this.lastDirtyKey == key) {
            return;
        }
        if (this.dirtyKeys == null) {
            this.dirtyKeys = new long[32];
        } else if (this.dirtyCount >= this.dirtyKeys.length) {
            this.dirtyKeys = Arrays.copyOf(this.dirtyKeys, this.dirtyKeys.length << 1);
        }
        this.dirtyKeys[this.dirtyCount++] = key;
        this.lastDirtyKey = key;
    }

    public void flushTickEnd(final ServerLevel world) {
        final int count = this.dirtyCount;
        if (count == 0) {
            return;
        }
        this.dirtyCount = 0;
        this.lastDirtyKey = Long.MIN_VALUE;
        final ChunkResidencySpi spi = ChunkResidencySpi.get();
        if (spi == null || this.dirtyKeys == null) {
            return;
        }
        spi.onRegionTickEnd(world.dimension().identifier().toString(), this.dirtyKeys, count);
    }

    public void migrateAllTo(final ResidencyDirtyBuffer into) {
        if (this.dirtyCount == 0 || this.dirtyKeys == null) {
            return;
        }
        for (int i = 0, len = this.dirtyCount; i < len; i++) {
            into.recordKey(this.dirtyKeys[i]);
        }
        this.dirtyCount = 0;
        this.lastDirtyKey = Long.MIN_VALUE;
    }

    public void partitionSplit(
        final RegionLocal<ResidencyDirtyBuffer> local,
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
    ) {
        if (this.dirtyCount == 0 || this.dirtyKeys == null) {
            return;
        }
        for (int i = 0, len = this.dirtyCount; i < len; i++) {
            final long chunkKey = this.dirtyKeys[i];
            final int chunkX = CoordinateUtils.getChunkX(chunkKey);
            final int chunkZ = CoordinateUtils.getChunkZ(chunkKey);
            final RegionizedWorldData into = regionToData.get(
                CoordinateUtils.getChunkKey(chunkX >> chunkToRegionShift, chunkZ >> chunkToRegionShift)
            );
            if (into != null) {
                local.get(into).recordKey(chunkKey);
            }
        }
        this.dirtyCount = 0;
        this.lastDirtyKey = Long.MIN_VALUE;
    }

    public int count() {
        return this.dirtyCount;
    }

    public void reset() {
        this.dirtyCount = 0;
        this.dirtyKeys = null;
        this.lastDirtyKey = Long.MIN_VALUE;
    }
}
