package dev.leafcraft.goldleaf.threading;

import dev.leafcraft.goldleaf.compute.ParallelMobEngineCoordinator;
import dev.leafcraft.goldleaf.compute.SectionVoxelTileArena;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.config.HardwareEnvelope;
import dev.leafcraft.goldleaf.worldgen.WorldgenWorkerPacer;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.spi.PaperVoxelArenaSpi;
import io.papermc.paper.spi.ParallelMobEngineSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import io.papermc.paper.threadedregions.spi.TickThreadScratchPool;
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
        if (config != null && config.threading != null) {
            TickThreadScratchPool.setEnabled(config.threading.scratchPoolEnabled);
            TickThreadScratchPool.setShrinkIntervalTicks(config.threading.scratchPoolShrinkIntervalTicks);
            PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(config.threading.deferUnloadedRegionizerStubs);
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
            } else {
                ContextualRegionSplitSpi.resetDefault();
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
        });
    }
}
