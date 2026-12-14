package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.Arrays;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Per-region dirty-voxel halo buffer stored in {@link PaperRegionLocals#DIRTY_VOXEL_HALO}
 * ({@code goldleaf-ADR-046}, {@code REGION-01}).
 *
 * <p>Starts with {@code null} backing arrays so regions without sharding activity incur zero
 * heap allocation until the first dirty voxel is recorded.</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-001
 * @trace REGION-01, REGION-06, F-001, S-002
 */
public final class DirtyVoxelHaloBuffer {

    private long @Nullable [] chunkKeys;
    private int @Nullable [] sectionYs;
    private int @Nullable [] packedCells;
    private int count;

    public void record(
        final ServerLevel world,
        final int chunkX,
        final int chunkZ,
        final int sectionY,
        final int localPos12,
        final int runtimeStateId
    ) {
        final DirtyVoxelHaloSink sink = DirtyVoxelHaloSink.get();
        if (sink == null) {
            return;
        }
        final int packed = DirtyVoxelHaloSink.packDirtyVoxel(localPos12, runtimeStateId);
        sink.recordDirtyVoxel(world, chunkX, chunkZ, sectionY, packed);
        this.appendRaw(CoordinateUtils.getChunkKey(chunkX, chunkZ), sectionY, packed);
    }

    public void appendRaw(final long chunkKey, final int sectionY, final int packedCell) {
        if (this.packedCells == null) {
            this.chunkKeys = new long[64];
            this.sectionYs = new int[64];
            this.packedCells = new int[64];
        } else if (this.count >= this.packedCells.length) {
            final int nextCap = this.packedCells.length << 1;
            this.chunkKeys = Arrays.copyOf(this.chunkKeys, nextCap);
            this.sectionYs = Arrays.copyOf(this.sectionYs, nextCap);
            this.packedCells = Arrays.copyOf(this.packedCells, nextCap);
        }
        final int idx = this.count++;
        this.chunkKeys[idx] = chunkKey;
        this.sectionYs[idx] = sectionY;
        this.packedCells[idx] = packedCell;
    }

    public void flush(final ServerLevel world, final long regionId) {
        if (this.count == 0) {
            return;
        }
        final int n = this.count;
        this.count = 0;
        final DirtyVoxelHaloSink sink = DirtyVoxelHaloSink.get();
        if (sink != null && this.chunkKeys != null && this.sectionYs != null && this.packedCells != null) {
            sink.flushRegionHalo(world, regionId, this.chunkKeys, this.sectionYs, this.packedCells, n);
        }
    }

    public void migrateAllTo(final DirtyVoxelHaloBuffer into) {
        if (this.count == 0 || this.chunkKeys == null || this.sectionYs == null || this.packedCells == null) {
            return;
        }
        for (int i = 0, len = this.count; i < len; i++) {
            into.appendRaw(this.chunkKeys[i], this.sectionYs[i], this.packedCells[i]);
        }
        this.count = 0;
    }

    public void partitionSplit(
        final RegionLocal<DirtyVoxelHaloBuffer> local,
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
    ) {
        if (this.count == 0 || this.chunkKeys == null || this.sectionYs == null || this.packedCells == null) {
            return;
        }
        for (int i = 0, len = this.count; i < len; i++) {
            final long chunkKey = this.chunkKeys[i];
            final int chunkX = CoordinateUtils.getChunkX(chunkKey);
            final int chunkZ = CoordinateUtils.getChunkZ(chunkKey);
            final RegionizedWorldData into = regionToData.get(
                CoordinateUtils.getChunkKey(chunkX >> chunkToRegionShift, chunkZ >> chunkToRegionShift)
            );
            if (into != null) {
                local.get(into).appendRaw(chunkKey, this.sectionYs[i], this.packedCells[i]);
            }
        }
        this.count = 0;
    }

    public int count() {
        return this.count;
    }

    public void reset() {
        this.count = 0;
        this.chunkKeys = null;
        this.sectionYs = null;
        this.packedCells = null;
    }
}
