package dev.leafcraft.goldleaf.threading;

import dev.leafcraft.goldleaf.compute.EntitySlabTickCoordinator;
import dev.leafcraft.goldleaf.compute.GoldLeafExplosionTickBatcher;
import dev.leafcraft.goldleaf.compute.ParallelMobEngineCoordinator;
import dev.leafcraft.goldleaf.compute.SectionVoxelTileArena;
import dev.leafcraft.goldleaf.compute.TicklessEntityScheduler;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.config.HardwareEnvelope;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.worldgen.WorldgenWorkerPacer;
import io.papermc.paper.spi.EntitySleepSpi;
import io.papermc.paper.spi.NaturalSpawnerSpi;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.spi.PaperVoxelArenaSpi;
import io.papermc.paper.spi.ParallelMobEngineSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import io.papermc.paper.threadedregions.spi.RegionTickPhaseSpi;
import io.papermc.paper.threadedregions.spi.TickThreadQuiescentSpi;
import io.papermc.paper.threadedregions.spi.TickThreadScratchPool;
import io.papermc.paper.threadedregions.spi.VirtualSeamSpi;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 bootstrap registrar for threading, workstation auto-tuning, worldgen worker pacing,
 * and region shell pooling ({@code goldleaf-ADR-001} Decision §1).
 */
public final class ThreadingBootstrapRegistrar {

    private ThreadingBootstrapRegistrar() {
    }

    public static void register(final @Nullable GoldLeafConfig config) {
        GoldLeafRegionLocals.ensureRegistered();
        registerTickPhaseListeners();
        NaturalSpawnerSpi.register(dev.leafcraft.goldleaf.spawner.GoldLeafParallelSpawner.global());
        TickThreadQuiescentSpi.register(QsbrReclaimer.tickThreadProvider());
        io.papermc.paper.threadedregions.spi.RegionGracefulDegradationSpi.register(
            new io.papermc.paper.threadedregions.spi.RegionGracefulDegradationSpi.Provider() {
                @SuppressWarnings("java:S2583") // getCurrentRegion()/getRegionChunkPacer() are @NullMarked but null off-region
                private dev.leafcraft.goldleaf.scheduler.@Nullable RegionGracefulDegradationController current() {
                    final var region = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
                    if (region == null) {
                        return null;
                    }
                    final var pacer = region.getData().getRegionChunkPacer();
                    return pacer != null ? pacer.degradationController() : null;
                }

                @Override
                public int currentTier() {
                    final var c = current();
                    return c != null ? c.currentTier() : 0;
                }

                @Override
                public int chunkLoaderStride() {
                    final var c = current();
                    return c != null ? c.chunkLoaderStride() : 1;
                }

                @Override
                public int playerPushStride() {
                    final var c = current();
                    return c != null ? c.playerPushStride() : 1;
                }

                @Override
                public int playerBlockEffectsStride() {
                    final var c = current();
                    return c != null ? c.playerBlockEffectsStride() : 1;
                }

                @Override
                public int playerHousekeepingStride() {
                    final var c = current();
                    return c != null ? c.playerHousekeepingStride() : 1;
                }

                @Override
                public int idleMobTargetStride() {
                    final var c = current();
                    return c != null ? c.idleMobTargetStride() : 1;
                }

                @Override
                public int playerCrowdVisibilityCap() {
                    final var c = current();
                    return c != null ? c.playerCrowdVisibilityCap() : Integer.MAX_VALUE;
                }

                @Override
                public int playerCrowdVisibilityKeepCap() {
                    final var c = current();
                    return c != null ? c.playerCrowdVisibilityKeepCap() : Integer.MAX_VALUE;
                }
            }
        );
        if (config != null && config.threading != null) {
            TickThreadScratchPool.setEnabled(config.threading.scratchPoolEnabled);
            TickThreadScratchPool.setShrinkIntervalTicks(config.threading.scratchPoolShrinkIntervalTicks);
            PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(config.threading.deferUnloadedRegionizerStubs);
            PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(config.threading.simulationOnlyRegionizerAdmission);
            final RegionReadFanOutSpi.Provider existingFanOut = RegionReadFanOutSpi.get();
            if (existingFanOut instanceof RegionReadOnlyFanOut fanOut) {
                fanOut.reconfigure(
                    config.threading.intraRegionReadFanoutEnabled,
                    config.threading.intraRegionReadFanoutEnterMspt,
                    config.threading.intraRegionReadFanoutExitMspt,
                    config.threading.intraRegionReadFanoutMaxWorkers
                );
            } else {
                RegionReadFanOutSpi.register(new RegionReadOnlyFanOut(
                    config.threading.intraRegionReadFanoutEnabled,
                    config.threading.intraRegionReadFanoutEnterMspt,
                    config.threading.intraRegionReadFanoutExitMspt,
                    config.threading.intraRegionReadFanoutMaxWorkers
                ));
            }
            if (config.threading.contextualRegionSplittingEnabled) {
                final ContextualRegionSplitSpi.Provider existingSplit = ContextualRegionSplitSpi.get();
                if (existingSplit instanceof GoldLeafContextualRegionSplitPolicy splitPolicy) {
                    splitPolicy.reconfigure(
                        true,
                        config.threading.contextualRegionSplitEnterMspt,
                        config.threading.contextualRegionSplitCooldownSeconds
                    );
                } else {
                    ContextualRegionSplitSpi.register(new GoldLeafContextualRegionSplitPolicy(
                        true,
                        config.threading.contextualRegionSplitEnterMspt,
                        config.threading.contextualRegionSplitCooldownSeconds
                    ));
                }
                final VirtualSeamSpi.Provider existingSeams = VirtualSeamSpi.get();
                if (existingSeams instanceof VirtualSeamFenceRegistry seamRegistry) {
                    seamRegistry.setEnabled(true);
                } else {
                    VirtualSeamSpi.register(new VirtualSeamFenceRegistry());
                }
            } else {
                ContextualRegionSplitSpi.resetDefault();
                VirtualSeamSpi.resetDefault();
            }
        }
        if (config != null && config.entities != null) {
            final SectionVoxelTileArena arena = SectionVoxelTileArena.global();
            arena.reconfigure(config.entities.voxelArenaEnabled, config.entities.voxelArenaMaxMib);
            PaperVoxelArenaSpi.register(arena);
            final ParallelMobEngineCoordinator mobEngine = ParallelMobEngineCoordinator.global();
            mobEngine.reconfigure(
                config.entities.parallelMobEngineEnabled,
                config.entities.parallelMobEngineEnterMspt,
                config.entities.parallelMobEngineExitMspt,
                config.entities.parallelMobEngineMinMobs,
                config.entities.parallelMobEngineMaxWorkers
            );
            dev.leafcraft.goldleaf.compute.ParallelBrainSensorCoordinator.global().reconfigure(
                config.entities.parallelEntitySensorsEnabled,
                config.entities.parallelEntitySensorsMinMobs
            );
            dev.leafcraft.goldleaf.compute.ParallelPathfindingCoordinator.global().reconfigure(
                config.entities.parallelPathfindingEnabled,
                config.entities.parallelPathfindingMinMobs,
                config.entities.parallelPathfindingMaxNodes
            );
            if (config.entities.parallelMobEngineEnabled
                || config.entities.parallelEntitySensorsEnabled
                || config.entities.parallelPathfindingEnabled) {
                ParallelMobEngineSpi.register(mobEngine);
            } else {
                ParallelMobEngineSpi.resetDefault();
            }
            final TicklessEntityScheduler.SpiProvider sleepProvider = TicklessEntityScheduler.globalProvider();
            sleepProvider.reconfigure(
                config.entities.ticklessEntityScheduling,
                config.entities.ticklessQuietWindowTicks,
                config.entities.ticklessMaxSleepTicks,
                config.entities.ticklessVillagerSleepEnabled
            );
            if (config.entities.ticklessEntityScheduling || config.entities.confinedMobEpochFolding) {
                EntitySleepSpi.register(sleepProvider);
            } else {
                EntitySleepSpi.resetDefault();
            }
        }
        PaperThreadingSpi.register(new PaperThreadingSpi.Provider() {
            @Override
            public int resolveTickThreads(final int configuredThreads) {
                return TickThreadAutoTuner.resolveTickThreads(
                    configuredThreads,
                    GoldLeafConfig.get(),
                    HardwareEnvelope.detect()
                );
            }

            @Override
            public int resolveWorldgenWorkerThreads(final int configuredWorkerThreads) {
                return WorldgenWorkerPacer.resolveWorkerThreads(
                    configuredWorkerThreads,
                    GoldLeafConfig.get(),
                    HardwareEnvelope.detect()
                );
            }

            @Override
            public RegionizedWorldData acquireRegionShell(
                final ServerLevel world,
                final TickRegions.TickRegionData regionData
            ) {
                return RegionShellPool.acquire(world, regionData);
            }

            @Override
            public void releaseRegionShell(final RegionizedWorldData worldData) {
                RegionShellPool.release(worldData);
            }

            @Override
            public void clearRegionShells(final ServerLevel world) {
                RegionShellPool.clearWorld(world);
                VirtualSeamSpi.clearWorld(world);
            }

            @Override
            public void onEntityTickingAdded(
                final RegionizedWorldData worldData,
                final net.minecraft.world.entity.Entity entity
            ) {
                final dev.leafcraft.goldleaf.compute.RegionEntitySlabState slab =
                    GoldLeafRegionLocals.ENTITY_SLAB_STATE.get(worldData);
                if (slab != null) {
                    slab.registerEntity(entity);
                }
            }

            @Override
            public void onEntityTickingRemoved(
                final RegionizedWorldData worldData,
                final net.minecraft.world.entity.Entity entity
            ) {
                final dev.leafcraft.goldleaf.compute.RegionEntitySlabState slab =
                    GoldLeafRegionLocals.ENTITY_SLAB_STATE.get(worldData);
                if (slab != null) {
                    slab.unregisterEntity(entity);
                } else if (entity.goldleafSlabState != null) {
                    entity.goldleafSlabState.unregisterEntity(entity);
                }
            }
        });
    }

    private static void registerTickPhaseListeners() {
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_TICK_START,
            100,
            "goldleaf:region_chunk_pacer_start",
            true,
            (level, region, worldData, startNanos) -> {
                if (region != null) {
                    region.getRegionChunkPacer().onTickStart(startNanos);
                }
            }
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_TICK_START,
            200,
            "goldleaf:entity_slab_begin_region",
            true,
            (level, region, worldData, startNanos) ->
                EntitySlabTickCoordinator.beginRegionTick(level, worldData)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK,
            200,
            "goldleaf:entity_slab_poll",
            true,
            (level, region, worldData, startNanos) ->
                EntitySlabTickCoordinator.pollBeforeEntityTick(level)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK,
            300,
            "goldleaf:explosion_batcher_begin",
            true,
            (level, region, worldData, startNanos) ->
                GoldLeafExplosionTickBatcher.beginEntityTick(level)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK,
            400,
            "goldleaf:parallel_mob_passes",
            true,
            (level, region, worldData, startNanos) -> {
                ParallelMobEngineSpi.runParallelMobPass(level, worldData);
                ParallelMobEngineSpi.runParallelEntityPrePasses(level, worldData);
            }
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK,
            500,
            "goldleaf:entity_sleep_begin",
            true,
            (level, region, worldData, startNanos) ->
                EntitySleepSpi.beginEntityTick(level, worldData, level.getGameTime())
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_POST_ENTITY_TICK,
            100,
            "goldleaf:entity_sleep_end",
            true,
            (level, region, worldData, startNanos) ->
                EntitySleepSpi.endEntityTick(worldData)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_POST_ENTITY_TICK,
            200,
            "goldleaf:parallel_mob_clear",
            true,
            (level, region, worldData, startNanos) ->
                ParallelMobEngineSpi.clearParallelEntityPrePasses()
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_POST_ENTITY_TICK,
            300,
            "goldleaf:explosion_batcher_flush",
            true,
            (level, region, worldData, startNanos) ->
                GoldLeafExplosionTickBatcher.flushEntityTick(level)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_POST_ENTITY_TICK,
            400,
            "goldleaf:entity_slab_end_entity",
            true,
            (level, region, worldData, startNanos) ->
                EntitySlabTickCoordinator.endEntityTick(level)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_TICK_END,
            200,
            "goldleaf:entity_slab_end_region",
            true,
            (level, region, worldData, startNanos) ->
                EntitySlabTickCoordinator.endRegionTick(level, worldData)
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_TICK_END,
            250,
            "goldleaf:seam_flux_decay",
            false,
            (level, region, worldData, startNanos) -> {
                final RegionSeamFluxTracker tracker = GoldLeafRegionLocals.SEAM_FLUX_TRACKER.get(worldData);
                if (tracker != null) {
                    tracker.onTickEnd();
                }
            }
        );
        RegionTickPhaseSpi.register(
            RegionTickPhaseSpi.Phase.ON_TICK_END,
            300,
            "goldleaf:region_chunk_pacer_end",
            false,
            (level, region, worldData, startNanos) -> {
                if (region != null) {
                    final long nowNanos = System.nanoTime();
                    region.getRegionChunkPacer().onTickEnd(Math.max(0L, nowNanos - startNanos), nowNanos);
                }
            }
        );
    }
}
