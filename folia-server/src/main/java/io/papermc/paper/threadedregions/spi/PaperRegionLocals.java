package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.spi.PaperTelemetrySpi;
import io.papermc.paper.spi.TrackerChunkViewerCache;
import io.papermc.paper.threadedregions.RegionizedWorldData;

/**
 * Layer 1 {@link RegionLocal} slot descriptors owned by upstream-clean Paper/Folia SPI subsystems
 * ({@code goldleaf-ADR-046}, {@code REGION-01}, {@code REGION-07}).
 *
 * @governedBy goldleaf-ADR-046, ADR-115
 * @trace REGION-01, REGION-02, REGION-06, REGION-07, F-001, S-002
 */
public final class PaperRegionLocals {

    public static final RegionLocal<MidTickReadDrain> MID_TICK_READ_DRAIN =
        RegionLocalRegistry.register(
            "paper:mid_tick_read_drain",
            ignored -> new MidTickReadDrain(),
            RegionLocal.MergePolicy.MERGE,
            RegionLocal.MergeHandler.mergeWith(MidTickReadDrain::migrateAllTo),
            RegionLocal.SplitPolicy.PARTITION_BY_CHUNK,
            RegionLocal.SplitHandler.partitionByChunk((local, from, shift, regionToData) ->
                from.migrateSplit(entry -> {
                    if (!entry.hasChunkCoords()) {
                        return null;
                    }
                    final RegionizedWorldData into = regionToData.get(
                        CoordinateUtils.getChunkKey(entry.chunkX() >> shift, entry.chunkZ() >> shift)
                    );
                    return into != null ? local.get(into) : null;
                })
            ),
            MidTickReadDrain::cancelAll,
            MidTickReadDrain::reopen,
            MidTickReadDrain::cancelAll
        );

    public static final RegionLocal<PaperTelemetrySpi.RegionAccumulator> TELEMETRY_ACCUMULATOR =
        RegionLocalRegistry.register(
            "paper:telemetry_accumulator",
            ignored -> new PaperTelemetrySpi.RegionAccumulator(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(PaperTelemetrySpi.RegionAccumulator::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(PaperTelemetrySpi.RegionAccumulator::reset),
            PaperTelemetrySpi.RegionAccumulator::reset,
            PaperTelemetrySpi.RegionAccumulator::reset
        );

    public static final RegionLocal<DirtyVoxelHaloBuffer> DIRTY_VOXEL_HALO =
        RegionLocalRegistry.register(
            "paper:dirty_voxel_halo",
            ignored -> new DirtyVoxelHaloBuffer(),
            RegionLocal.MergePolicy.MERGE,
            RegionLocal.MergeHandler.mergeWith(DirtyVoxelHaloBuffer::migrateAllTo),
            RegionLocal.SplitPolicy.PARTITION_BY_CHUNK,
            RegionLocal.SplitHandler.partitionByChunk((local, from, shift, regionToData) ->
                from.partitionSplit(local, shift, regionToData)
            ),
            DirtyVoxelHaloBuffer::reset,
            DirtyVoxelHaloBuffer::reset
        );

    public static final RegionLocal<ResidencyDirtyBuffer> RESIDENCY_DIRTY =
        RegionLocalRegistry.register(
            "paper:residency_dirty",
            ignored -> new ResidencyDirtyBuffer(),
            RegionLocal.MergePolicy.MERGE,
            RegionLocal.MergeHandler.mergeWith(ResidencyDirtyBuffer::migrateAllTo),
            RegionLocal.SplitPolicy.PARTITION_BY_CHUNK,
            RegionLocal.SplitHandler.partitionByChunk((local, from, shift, regionToData) ->
                from.partitionSplit(local, shift, regionToData)
            ),
            ResidencyDirtyBuffer::reset,
            ResidencyDirtyBuffer::reset
        );

    public static final RegionLocal<TrackerChunkViewerCache> TRACKER_VIEWER_CACHE =
        RegionLocalRegistry.register(
            "paper:tracker_viewer_cache",
            ignored -> new TrackerChunkViewerCache(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(TrackerChunkViewerCache::resetForPool),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(TrackerChunkViewerCache::resetForPool),
            TrackerChunkViewerCache::resetForPool,
            TrackerChunkViewerCache::resetForPool
        );

    public static final RegionLocal<TrackerFanOutScratch> TRACKER_FAN_OUT_SCRATCH =
        RegionLocalRegistry.register(
            "paper:tracker_fan_out_scratch",
            ignored -> new TrackerFanOutScratch(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(TrackerFanOutScratch::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(TrackerFanOutScratch::reset),
            TrackerFanOutScratch::reset,
            TrackerFanOutScratch::reset
        );

    public static final RegionLocal<ActivationRangeScratch> ACTIVATION_RANGE_SCRATCH =
        RegionLocalRegistry.register(
            "paper:activation_range_scratch",
            ignored -> new ActivationRangeScratch(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(ActivationRangeScratch::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(ActivationRangeScratch::reset),
            ActivationRangeScratch::reset,
            ActivationRangeScratch::reset
        );

    private PaperRegionLocals() {
    }

    /**
     * Triggers static initialization of all Layer 1 {@link RegionLocal} descriptors.
     */
    public static void ensureRegistered() {
        // Static initializer registers all Layer 1 slots deterministically.
    }
}
