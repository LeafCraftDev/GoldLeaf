package dev.leafcraft.goldleaf.telemetry;

import dev.leafcraft.goldleaf.audit.GoldLeafClipArchiveService;
import dev.leafcraft.goldleaf.bot.FoliaSyntheticPlayerBridge;
import dev.leafcraft.goldleaf.bot.SyntheticPlayerService;
import dev.leafcraft.goldleaf.compute.GoldLeafComputeServiceImpl;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.RegionHealthSnapshot;
import dev.leafcraft.goldleaf.scheduler.GoldLeafPredictPacer;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardStateService;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.StorageBootstrapRegistrar;
import dev.leafcraft.goldleaf.storage.StorageDaemonHistoryIpcClient;
import dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals;
import io.papermc.paper.compute.ComputeService;
import io.papermc.paper.sharding.ShardStateService;
import io.papermc.paper.spi.PaperKinematicTelemetrySpi;
import io.papermc.paper.spi.PaperTelemetrySpi;
import io.papermc.paper.telemetry.ChunkTelemetryService;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import io.papermc.paper.telemetry.VirtualActorPacketService;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 bootstrap registrar for read-only region/chunk tick telemetry, region HUD actionbar
 * dispatch, {@link ComputeService}, synthetic player Folia bridging, and pacer/metrics singletons
 * ({@code goldleaf-ADR-011}, {@code goldleaf-ADR-015}).
 */
public final class TelemetryAndServicesBootstrapRegistrar {

    private TelemetryAndServicesBootstrapRegistrar() {
    }

    public static void register(final @Nullable GoldLeafConfig config) {
        PaperTelemetrySpi.register(new PaperTelemetrySpi.Provider() {
            @Override
            public boolean isTelemetryActive() {
                return ChunkTickTelemetry.isActive();
            }

            @Override
            public void dispatchRegionPhaseSample(
                final long regionId,
                final String worldName,
                final int regionCenterChunkX,
                final int regionCenterChunkZ,
                final int phaseOrdinal,
                final long durationNanos
            ) {
                final ChunkTickPhase[] phases = ChunkTickPhase.values();
                if (phaseOrdinal >= 0 && phaseOrdinal < phases.length) {
                    ChunkTickTelemetry.dispatchRegionPhaseSample(
                        regionId,
                        worldName,
                        regionCenterChunkX,
                        regionCenterChunkZ,
                        phases[phaseOrdinal],
                        durationNanos
                    );
                }
            }

            @Override
            public void onRegionTickEnd(
                final long regionId,
                final String worldId,
                final long durationNanos,
                final int playerCount,
                final int chunkCount
            ) {
                final double msptMs = Math.max(0.0, durationNanos / 1_000_000.0);
                final double tps = durationNanos <= 50_000_000L
                    ? 20.0
                    : Math.min(20.0, 1_000_000_000.0 / Math.max(1L, durationNanos));
                GoldLeafMetricsCollector.global().recordRegionSample(
                    worldId + "@" + regionId,
                    tps,
                    msptMs,
                    playerCount,
                    chunkCount,
                    1L,
                    0L
                );
                final RegionizedWorldData worldData = TickRegionScheduler.getCurrentRegionizedWorldData();
                // Live /goldleaf hud actionbar dispatch (ADR-011): zero allocations when no subscribers
                final RegionHealthSnapshot hud = RegionHealthSnapshot.global();
                if (hud.hasActiveHudSubscribers()) {
                    if (worldData != null && !worldData.getLocalPlayers().isEmpty()) {
                        final long tickCount = worldData.world != null ? worldData.world.getGameTime() : 0L;
                        RegionHealthSnapshot.RegionMetrics metrics = null;
                        for (final ServerPlayer player : worldData.getLocalPlayers()) {
                            if (player == null || !hud.isHudSubscribed(player.getUUID())) {
                                continue;
                            }
                            if (metrics == null) {
                                final ChunkPos center = player.chunkPosition();
                                final double utilisation = Math.min(1.0, msptMs / 50.0);
                                metrics = new RegionHealthSnapshot.RegionMetrics(
                                    worldId,
                                    center.x(),
                                    center.z(),
                                    tps,
                                    msptMs,
                                    msptMs,
                                    msptMs,
                                    utilisation,
                                    chunkCount,
                                    worldData.getEntityCount(),
                                    playerCount
                                );
                            }
                            final String line = hud.maybeFormatHudForTick(player.getUUID(), tickCount, metrics);
                            if (line != null) {
                                player.sendSystemMessage(Component.literal(line), true);
                            }
                        }
                    }
                }
                final long nowNanos = System.nanoTime();
                final GoldLeafPredictPacer regionPacer = worldData != null
                    ? GoldLeafRegionLocals.PREDICT_PACER.get(worldData)
                    : null;
                final GoldLeafPredictPacer pacer = regionPacer != null ? regionPacer : GoldLeafPredictPacer.global();
                pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.OFF_TICK_LCA_IO, msptMs, 40.0, 0L, false, nowNanos);
                pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.CHUNK_GEN_DISPATCH, msptMs, 40.0, 0L, false, nowNanos);
                pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.PACKET_FLUSH, msptMs, 40.0, 0L, false, nowNanos);
                pacer.evaluateLaneBudgetNanos(GoldLeafPredictPacer.WorkLane.SHARD_MIGRATION, msptMs, 40.0, 0L, false, nowNanos);
            }
        });
        ChunkTelemetryService.register(GoldLeafChunkTelemetryService.instance());
        final GoldLeafConfig effectiveConfig = config != null ? config : GoldLeafConfig.get();
        final GoldLeafConfig.Telemetry.Kinematics kinematicsCfg =
            effectiveConfig != null && effectiveConfig.telemetry != null && effectiveConfig.telemetry.kinematics != null
                ? effectiveConfig.telemetry.kinematics
                : new GoldLeafConfig.Telemetry.Kinematics();
        final KinematicTelemetryService previousKinematics = KinematicTelemetryService.get();
        if (previousKinematics instanceof GoldLeafKinematicTelemetryService previousImpl) {
            previousImpl.close();
        }
        final GoldLeafKinematicTelemetryService kinematicService =
            new GoldLeafKinematicTelemetryService(kinematicsCfg);
        final PublishedTier1BlockReader blockReader =
            new PublishedTier1BlockReader(LcaResidencyManager.global());
        kinematicService.setPublishedBlockStateProvider(blockReader);
        final GoldLeafClipArchiveService clipArchive = GoldLeafClipArchiveService.global();
        kinematicService.setClipArchiveService(clipArchive);
        final StorageDaemonHistoryIpcClient daemonIpc =
            StorageBootstrapRegistrar.getStorageDaemonHistoryIpcClient();
        if (daemonIpc != null) {
            kinematicService.setClipFragmentShipper(
                (clipId, gopIndex, leaseEpoch, startTick, endTick, gopBytes) ->
                    daemonIpc.shipClipFragment(
                        java.util.UUID.randomUUID(),
                        clipId,
                        gopIndex,
                        leaseEpoch,
                        startTick,
                        endTick,
                        gopBytes
                    )
            );
        }
        KinematicTelemetryService.register(kinematicService);
        VirtualActorPacketService.register(GoldLeafVirtualActorPacketService.global());
        PaperKinematicTelemetrySpi.register(kinematicService.asSpiProvider(blockReader));
        ComputeService.register(GoldLeafComputeServiceImpl.global());
        ShardStateService.register(GoldLeafShardStateService.global());

        // Synthetic players / bots Folia region & lifecycle bridge (ADR-015)
        FoliaSyntheticPlayerBridge.install(SyntheticPlayerService.global());

        // Ensure predict-api pacer and metrics-api collector singletons are initialized
        GoldLeafPredictPacer.global();
        GoldLeafMetricsCollector.global();
    }
}
