package dev.leafcraft.goldleaf.threading;

import dev.leafcraft.goldleaf.compute.AcquirePoiReachabilityCache;
import dev.leafcraft.goldleaf.compute.EntityCollisionGrid;
import dev.leafcraft.goldleaf.compute.EntityOverflowGovernor;
import dev.leafcraft.goldleaf.compute.ItemMergeSpatialHash;
import dev.leafcraft.goldleaf.compute.NativeComputeRing;
import dev.leafcraft.goldleaf.compute.OrbMergeSpatialHash;
import dev.leafcraft.goldleaf.compute.RegionEntitySlabState;
import dev.leafcraft.goldleaf.compute.RegionEntityTrackerSlab;
import dev.leafcraft.goldleaf.compute.RegionPoiSpatialIndex;
import dev.leafcraft.goldleaf.compute.TicklessEntityScheduler;
import dev.leafcraft.goldleaf.network.BroadcastLodController;
import dev.leafcraft.goldleaf.network.DormantTrackerPark;
import dev.leafcraft.goldleaf.network.TrackerEntityStormGovernor;
import dev.leafcraft.goldleaf.scheduler.GoldLeafPredictPacer;
import io.papermc.paper.threadedregions.spi.RegionLocal;
import io.papermc.paper.threadedregions.spi.RegionLocalRegistrar;
import io.papermc.paper.threadedregions.spi.RegionLocalRegistry;

/**
 * Layer 2 GoldLeaf {@link RegionLocal} slot descriptors replacing ad-hoc per-region fields on
 * {@link io.papermc.paper.threadedregions.RegionizedWorldData} ({@code goldleaf-ADR-046},
 * {@code REGION-01}, {@code REGION-02}, {@code REGION-06}).
 *
 * <p>Every slot declares explicit merge, split, pool-reset, and destroy contracts so off-heap
 * slabs ({@link RegionEntitySlabState}, {@link RegionEntityTrackerSlab}, {@link NativeComputeRing})
 * and entity/POI caches never leak across region churn or shell-pool rejection ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-001, goldleaf-ADR-035, goldleaf-ADR-049, ADR-115
 * @trace REGION-01, REGION-02, REGION-06, F-001, S-002
 */
public final class GoldLeafRegionLocals {

    public static final RegionLocal<RegionEntitySlabState> ENTITY_SLAB_STATE =
        RegionLocalRegistry.registerLazy(
            "goldleaf:entity_slab_state",
            RegionLocal.MergePolicy.RECOMPUTE,
            RegionLocal.MergeHandler.recompute(
                RegionEntitySlabState::detachAll,
                RegionEntitySlabState::markNeedsFullSync
            ),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(RegionEntitySlabState::detachAll),
            RegionEntitySlabState::detachAll,
            RegionEntitySlabState::detachAll
        );

    public static final RegionLocal<EntityOverflowGovernor> OVERFLOW_GOVERNOR =
        RegionLocalRegistry.register(
            "goldleaf:overflow_governor",
            ignored -> new EntityOverflowGovernor(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(EntityOverflowGovernor::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(EntityOverflowGovernor::reset),
            EntityOverflowGovernor::reset,
            EntityOverflowGovernor::reset
        );

    public static final RegionLocal<AcquirePoiReachabilityCache> POI_NEG_CACHE =
        RegionLocalRegistry.register(
            "goldleaf:poi_neg_cache",
            ignored -> new AcquirePoiReachabilityCache(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(AcquirePoiReachabilityCache::clear),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(AcquirePoiReachabilityCache::clear),
            AcquirePoiReachabilityCache::clear,
            AcquirePoiReachabilityCache::clear
        );

    public static final RegionLocal<RegionPoiSpatialIndex> POI_SPATIAL_INDEX =
        RegionLocalRegistry.register(
            "goldleaf:poi_spatial_index",
            ignored -> new RegionPoiSpatialIndex(),
            RegionLocal.MergePolicy.RECOMPUTE,
            RegionLocal.MergeHandler.recompute(
                RegionPoiSpatialIndex::invalidateAll,
                RegionPoiSpatialIndex::invalidateAll
            ),
            RegionLocal.SplitPolicy.RECOMPUTE_EACH,
            RegionLocal.SplitHandler.recomputeEach(RegionPoiSpatialIndex::invalidateAll),
            RegionPoiSpatialIndex::invalidateAll,
            RegionPoiSpatialIndex::invalidateAll
        );

    public static final RegionLocal<RegionEntityTrackerSlab> ENTITY_TRACKER_SLAB =
        RegionLocalRegistry.registerLazy(
            "goldleaf:entity_tracker_slab",
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(RegionEntityTrackerSlab::close),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(RegionEntityTrackerSlab::close),
            RegionEntityTrackerSlab::close,
            RegionEntityTrackerSlab::close
        );

    public static final RegionLocal<TicklessEntityScheduler> TICKLESS_SCHEDULER =
        RegionLocalRegistry.registerLazy(
            "goldleaf:tickless_scheduler",
            RegionLocal.MergePolicy.MERGE,
            (local, fromWorld, fromValue, intoWorld, intoValue, tickOff, redstoneOff) -> {
                if (fromValue != null) {
                    fromValue.migrateAllToActiveOnMerge(intoWorld);
                    local.set(fromWorld, null);
                }
                if (intoValue != null) {
                    intoValue.migrateAllToActiveOnMerge(intoWorld);
                }
            },
            RegionLocal.SplitPolicy.PARTITION_BY_CHUNK,
            (local, fromWorld, fromValue, shift, regionToData, dataSet) -> {
                if (fromValue != null) {
                    fromValue.migrateAllToActiveOnSplit(shift, regionToData);
                    local.set(fromWorld, null);
                }
            },
            TicklessEntityScheduler::reset,
            TicklessEntityScheduler::reset
        );

    public static final RegionLocal<NativeComputeRing> COMPUTE_RING =
        RegionLocalRegistry.registerLazy(
            "goldleaf:compute_ring",
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(NativeComputeRing::close),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(NativeComputeRing::close),
            NativeComputeRing::close,
            NativeComputeRing::close
        );

    public static final RegionLocal<SpawnRateBudget> SPAWN_RATE_BUDGET =
        RegionLocalRegistry.register(
            "goldleaf:spawn_rate_budget",
            ignored -> new SpawnRateBudget(),
            RegionLocal.MergePolicy.MERGE,
            RegionLocal.MergeHandler.mergeWith((from, into) -> into.mergeFrom(from)),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(SpawnRateBudget::reset),
            SpawnRateBudget::reset,
            SpawnRateBudget::reset
        );

    public static final RegionLocal<ItemMergeSpatialHash> ITEM_MERGE_HASH =
        RegionLocalRegistry.register(
            "goldleaf:item_merge_hash",
            ignored -> new ItemMergeSpatialHash(),
            RegionLocal.MergePolicy.RECOMPUTE,
            RegionLocal.MergeHandler.recompute(
                ItemMergeSpatialHash::clearForPool,
                ItemMergeSpatialHash::clearForPool
            ),
            RegionLocal.SplitPolicy.RECOMPUTE_EACH,
            RegionLocal.SplitHandler.recomputeEach(ItemMergeSpatialHash::clearForPool),
            ItemMergeSpatialHash::clearForPool,
            ItemMergeSpatialHash::clearForPool
        );

    public static final RegionLocal<TrackerEntityStormGovernor> TRACKER_STORM_GOVERNOR =
        RegionLocalRegistry.register(
            "goldleaf:tracker_storm_governor",
            ignored -> new TrackerEntityStormGovernor(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(TrackerEntityStormGovernor::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(TrackerEntityStormGovernor::reset),
            TrackerEntityStormGovernor::reset,
            TrackerEntityStormGovernor::reset
        );

    public static final RegionLocal<DormantTrackerPark> DORMANT_TRACKER_PARK =
        RegionLocalRegistry.register(
            "goldleaf:dormant_tracker_park",
            ignored -> new DormantTrackerPark(),
            RegionLocal.MergePolicy.MERGE,
            (local, fromWorld, fromValue, intoWorld, intoValue, tickOff, redstoneOff) -> {
                if (fromValue != null) {
                    fromValue.unparkAllInto(intoWorld);
                }
            },
            RegionLocal.SplitPolicy.PARTITION_BY_CHUNK,
            (local, fromWorld, fromValue, shift, regionToData, dataSet) -> {
                if (fromValue != null) {
                    fromValue.unparkAllOnSplit(shift, regionToData);
                }
            },
            DormantTrackerPark::clear,
            DormantTrackerPark::clear
        );

    public static final RegionLocal<EntityCollisionGrid> ENTITY_COLLISION_GRID =
        RegionLocalRegistry.register(
            "goldleaf:entity_collision_grid",
            ignored -> new EntityCollisionGrid(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(EntityCollisionGrid::clear),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(EntityCollisionGrid::clear),
            EntityCollisionGrid::clear,
            EntityCollisionGrid::clear
        );

    public static final RegionLocal<BroadcastLodController> BROADCAST_LOD_CONTROLLER =
        RegionLocalRegistry.register(
            "goldleaf:broadcast_lod_controller",
            ignored -> new BroadcastLodController(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(BroadcastLodController::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(BroadcastLodController::reset),
            BroadcastLodController::reset,
            BroadcastLodController::reset
        );

    public static final RegionLocal<OrbMergeSpatialHash> ORB_MERGE_HASH =
        RegionLocalRegistry.register(
            "goldleaf:orb_merge_hash",
            ignored -> new OrbMergeSpatialHash(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(OrbMergeSpatialHash::clearForPool),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(OrbMergeSpatialHash::clearForPool),
            OrbMergeSpatialHash::clearForPool,
            OrbMergeSpatialHash::clearForPool
        );

    public static final RegionLocal<EntityCollisionGrid> ITEM_PICKUP_GRID =
        RegionLocalRegistry.register(
            "goldleaf:item_pickup_grid",
            ignored -> new EntityCollisionGrid(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(EntityCollisionGrid::clear),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(EntityCollisionGrid::clear),
            EntityCollisionGrid::clear,
            EntityCollisionGrid::clear
        );

    public static final RegionLocal<EntityCollisionGrid> HARD_COLLISION_GRID =
        RegionLocalRegistry.register(
            "goldleaf:hard_collision_grid",
            ignored -> new EntityCollisionGrid(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(EntityCollisionGrid::clear),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(EntityCollisionGrid::clear),
            EntityCollisionGrid::clear,
            EntityCollisionGrid::clear
        );

    public static final RegionLocal<GoldLeafPredictPacer> PREDICT_PACER =
        RegionLocalRegistry.register(
            "goldleaf:predict_pacer",
            ignored -> new GoldLeafPredictPacer(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(GoldLeafPredictPacer::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(GoldLeafPredictPacer::reset),
            GoldLeafPredictPacer::reset,
            GoldLeafPredictPacer::reset
        );

    public static final RegionLocal<RegionSeamFluxTracker> SEAM_FLUX_TRACKER =
        RegionLocalRegistry.register(
            "goldleaf:seam_flux_tracker",
            ignored -> new RegionSeamFluxTracker(),
            RegionLocal.MergePolicy.DISCARD_FROM,
            RegionLocal.MergeHandler.discardSource(RegionSeamFluxTracker::reset),
            RegionLocal.SplitPolicy.RESET_TARGET,
            RegionLocal.SplitHandler.resetTargets(RegionSeamFluxTracker::reset),
            RegionSeamFluxTracker::reset,
            RegionSeamFluxTracker::reset
        );

    private GoldLeafRegionLocals() {
    }

    /**
     * Triggers static initialization of all GoldLeaf Layer 2 {@link RegionLocal} descriptors.
     * Safe and idempotent to call across config reloads.
     */
    public static void ensureRegistered() {
        // Static initializer registers all Layer 2 slots deterministically once.
    }

    /**
     * {@link java.util.ServiceLoader}-discovered registrar ensuring {@link GoldLeafRegionLocals}
     * initializes before the first {@link io.papermc.paper.threadedregions.RegionizedWorldData}
     * is constructed.
     */
    public static final class Registrar implements RegionLocalRegistrar {
        @Override
        public void register(final RegionLocalRegistry registry) {
            ensureRegistered();
        }
    }
}
