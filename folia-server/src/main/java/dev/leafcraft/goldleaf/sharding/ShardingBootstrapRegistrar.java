package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import dev.leafcraft.goldleaf.storage.ColdRegionBlobStore;
import dev.leafcraft.goldleaf.storage.ErasureCodedPeerBlobStore;
import dev.leafcraft.goldleaf.storage.FileSystemColdRegionBlobStore;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.ShardedColdStorageCoordinator;
import dev.leafcraft.goldleaf.storage.StorageBootstrapRegistrar;
import io.papermc.paper.sharding.ShardStateService;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import io.papermc.paper.threadedregions.spi.RegionShardArbitrator;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 bootstrap registrar for GoldLeaf's native multi-node Folia sharding engine
 * ({@code goldleaf-ADR-001} Stage 4, {@code S-002}, {@code S-004}).
 *
 * <p>When {@code goldleaf.yml} {@code sharding.enabled} is {@code true}, starts
 * {@link GoldLeafShardEngine}, registers it into the Layer 1 SPIs ({@link RegionShardFence},
 * {@link RegionMigrationHook}, {@link DirtyVoxelHaloSink}, {@link RegionShardArbitrator}), and
 * attaches its lease table and peer transport to {@link StorageBootstrapRegistrar} for Tier 4
 * remote chunk probes. When disabled, shuts down any prior native engine cleanly without clobbering
 * externally registered plugins.</p>
 */
public final class ShardingBootstrapRegistrar {

    private static final Logger LOGGER = LoggerFactory.getLogger(ShardingBootstrapRegistrar.class);
    private static volatile @Nullable GoldLeafShardEngine activeEngine;
    private static volatile @Nullable ShardedColdStorageCoordinator activeColdStorage;
    private static volatile @Nullable ShardingProductionHooks activeHooks;
    private static volatile @Nullable BuiltInScoreboardSyncBridge activeScoreboardBridge;
    private static volatile @Nullable CrossShardPlayerReplicaManager activeReplicaManager;

    private ShardingBootstrapRegistrar() {
    }

    public static synchronized void register(final @Nullable GoldLeafConfig config) {
        final CrossShardPlayerReplicaManager previousReplica = activeReplicaManager;
        if (previousReplica != null) {
            previousReplica.close();
            activeReplicaManager = null;
        }
        final BuiltInScoreboardSyncBridge previousScoreboard = activeScoreboardBridge;
        if (previousScoreboard != null) {
            previousScoreboard.close();
            activeScoreboardBridge = null;
        }
        GoldLeafShardStateService.global().unregisterAllForOwner(BuiltInShardingDataContributors.OWNER_ID);
        final ShardingProductionHooks previousHooks = activeHooks;
        if (previousHooks != null) {
            previousHooks.close();
            activeHooks = null;
        }
        final ShardedColdStorageCoordinator previousCold = activeColdStorage;
        if (previousCold != null) {
            previousCold.close();
            activeColdStorage = null;
        }
        final GoldLeafShardEngine previous = activeEngine;
        if (previous != null) {
            dev.leafcraft.goldleaf.audit.GoldLeafWorldHistoryService.global().attachShardEngine(null);
            GoldLeafShardStateService.global().attachEngine(null);
            unregisterIfOwned(previous);
            previous.close();
            activeEngine = null;
        }
        PlayerDataStorage.setSharedPlayerDirOverride(null);
        PlayerDataStorage.setPeerBackupHook(null);
        if (config == null || config.sharding == null || !config.sharding.enabled) {
            ShardStateService.register(GoldLeafShardStateService.global());
            return;
        }
        try {
            final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable(config.sharding.nodeId);
            final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.openUdp(
                config.sharding.nodeId,
                config.sharding.bindHost,
                config.sharding.bindPort,
                config.sharding.peers,
                (from, bytes) -> {
                }
            );
            final GoldLeafShardEngine engine = new GoldLeafShardEngine(
                config.sharding,
                leaseTable,
                transport,
                LcaResidencyManager.global(),
                System::currentTimeMillis
            );
            activeEngine = engine;
            RegionShardFence.register(leaseTable);
            RegionMigrationHook.register(engine);
            DirtyVoxelHaloSink.register(engine);
            RegionShardArbitrator.register(engine);
            StorageBootstrapRegistrar.configureTier4RemoteShardTransport(engine, engine::sendPeerFrame);
            if (StorageBootstrapRegistrar.getRemoteShardRpcClient() instanceof LshdRemoteShardRpcClient rpcClient) {
                engine.attachRpcClient(rpcClient);
            }
            if (config.sharding.storage != null) {
                ColdRegionBlobStore coldStore = null;
                if ("ERASURE_CODED_PEER".equalsIgnoreCase(config.sharding.storage.coldStoreMode)) {
                    final Path shardDir = config.sharding.storage.erasureShardDir != null
                        && !config.sharding.storage.erasureShardDir.isBlank()
                        ? Path.of(config.sharding.storage.erasureShardDir)
                        : Path.of("goldleaf-cold-ec");
                    coldStore = new ErasureCodedPeerBlobStore(
                        engine,
                        shardDir,
                        config.sharding.storage.erasureDataShards,
                        config.sharding.storage.erasureParityShards,
                        config.sharding.storage.erasureRpcTimeoutMs
                    );
                } else if (config.sharding.storage.coldStoreDir != null
                    && !config.sharding.storage.coldStoreDir.isBlank()) {
                    coldStore = new FileSystemColdRegionBlobStore(
                        Path.of(config.sharding.storage.coldStoreDir)
                    );
                }
                if (coldStore != null) {
                    final long maxBytes = config.sharding.storage.localNvmeCacheMaxMb > 0L
                        ? config.sharding.storage.localNvmeCacheMaxMb * 1024L * 1024L
                        : 0L;
                    final ShardedColdStorageCoordinator coordinator = new ShardedColdStorageCoordinator(
                        coldStore,
                        leaseTable,
                        maxBytes,
                        config.sharding.storage.coldSyncIntervalSec,
                        true,
                        config.sharding.storage.coldUploadMaxMbps,
                        config.sharding.storage.overlapRingRegions,
                        config.sharding.storage.peerDeltaSyncEnabled,
                        engine,
                        System::nanoTime
                    );
                    activeColdStorage = coordinator;
                    coordinator.setStorageDaemonClient(StorageBootstrapRegistrar.getStorageDaemonHistoryIpcClient());
                    ShardedColdStorageCoordinator.setActive(coordinator);
                }
                if (config.sharding.storage.sharedPlayerdataDir != null
                    && !config.sharding.storage.sharedPlayerdataDir.isBlank()) {
                    PlayerDataStorage.setSharedPlayerDirOverride(Path.of(config.sharding.storage.sharedPlayerdataDir));
                    PlayerDataStorage.setPeerBackupHook(null);
                } else {
                    engine.setPlayerDataReplicaDir(Path.of("goldleaf-playerdata-replicas"));
                    PlayerDataStorage.setPeerBackupHook(new PlayerDataStorage.PeerBackupHook() {
                        @Override
                        public void onPlayerDataSaved(final java.util.UUID playerId, final byte[] compressedNbt) {
                            engine.replicatePlayerDataBackupAsync(playerId, compressedNbt);
                        }

                        @Override
                        public byte @Nullable [] getCachedPeerBackup(final java.util.UUID playerId) {
                            final GoldLeafShardEngine.ReplicatedPlayerDataRecord local = engine.getLocalPlayerDataBackup(playerId);
                            return local != null && local.compressedNbt().length > 0 ? local.compressedNbt() : null;
                        }

                        @Override
                        public byte @Nullable [] fetchPeerBackup(final java.util.UUID playerId) {
                            if (engine.hasPendingPlayerState(playerId)) {
                                return null;
                            }
                            return engine.fetchPlayerDataBackupFromPeers(playerId, 1_500L);
                        }
                    });
                }
            }
            activeHooks = ShardingProductionHooks.attachLive(engine, activeColdStorage);
            GoldLeafShardStateService.global().attachEngine(engine);
            dev.leafcraft.goldleaf.audit.GoldLeafWorldHistoryService.global().attachShardEngine(engine);
            BuiltInShardingDataContributors.registerAll(GoldLeafShardStateService.global());
            activeScoreboardBridge = BuiltInScoreboardSyncBridge.attachLive(GoldLeafShardStateService.global());
            if (config.sharding.visibility != null && config.sharding.visibility.enabled) {
                activeReplicaManager = CrossShardPlayerReplicaManager.attachLive(engine, config.sharding.visibility);
            }
            ShardStateService.register(GoldLeafShardStateService.global());
            LOGGER.info(
                "[GoldLeaf-Shard] Native sharding engine enabled (nodeId='{}', udp={}:{}, peers={})",
                config.sharding.nodeId,
                config.sharding.bindHost,
                transport.boundPort(),
                config.sharding.peers.size()
            );
        } catch (final IOException ex) {
            LOGGER.error(
                "[GoldLeaf-Shard S-004] Failed to bind native sharding UDP transport on {}:{} — failing closed",
                config.sharding.bindHost,
                config.sharding.bindPort,
                ex
            );
            throw new IllegalStateException("Failed to initialize GoldLeaf native sharding transport", ex);
        }
    }

    public static synchronized void shutdown() {
        final CrossShardPlayerReplicaManager previousReplica = activeReplicaManager;
        if (previousReplica != null) {
            previousReplica.close();
            activeReplicaManager = null;
        }
        final BuiltInScoreboardSyncBridge previousScoreboard = activeScoreboardBridge;
        if (previousScoreboard != null) {
            previousScoreboard.close();
            activeScoreboardBridge = null;
        }
        GoldLeafShardStateService.global().unregisterAllForOwner(BuiltInShardingDataContributors.OWNER_ID);
        final ShardingProductionHooks previousHooks = activeHooks;
        if (previousHooks != null) {
            previousHooks.close();
            activeHooks = null;
        }
        final ShardedColdStorageCoordinator previousCold = activeColdStorage;
        if (previousCold != null) {
            previousCold.close();
            activeColdStorage = null;
        }
        final GoldLeafShardEngine previous = activeEngine;
        if (previous != null) {
            dev.leafcraft.goldleaf.audit.GoldLeafWorldHistoryService.global().attachShardEngine(null);
            GoldLeafShardStateService.global().attachEngine(null);
            unregisterIfOwned(previous);
            previous.close();
            activeEngine = null;
        }
        PlayerDataStorage.setSharedPlayerDirOverride(null);
        PlayerDataStorage.setPeerBackupHook(null);
    }

    public static @Nullable GoldLeafShardEngine getActiveEngine() {
        return activeEngine;
    }

    public static @Nullable ShardingProductionHooks getActiveHooks() {
        return activeHooks;
    }

    private static void unregisterIfOwned(final GoldLeafShardEngine engine) {
        if (RegionShardFence.get() == engine.leaseTable()) {
            RegionShardFence.resetDefault();
        }
        if (RegionMigrationHook.get() == engine) {
            RegionMigrationHook.resetDefault();
        }
        if (DirtyVoxelHaloSink.get() == engine) {
            DirtyVoxelHaloSink.resetDefault();
        }
        if (RegionShardArbitrator.get() == engine) {
            RegionShardArbitrator.resetDefault();
        }
    }
}
