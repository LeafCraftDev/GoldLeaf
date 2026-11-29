package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.scheduler.LshdRemoteShardRpcClient;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.StorageBootstrapRegistrar;
import io.papermc.paper.threadedregions.spi.DirtyVoxelHaloSink;
import io.papermc.paper.threadedregions.spi.RegionMigrationHook;
import io.papermc.paper.threadedregions.spi.RegionShardArbitrator;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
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

    private ShardingBootstrapRegistrar() {
    }

    public static synchronized void register(final @Nullable GoldLeafConfig config) {
        final GoldLeafShardEngine previous = activeEngine;
        if (previous != null) {
            unregisterIfOwned(previous);
            previous.close();
            activeEngine = null;
        }
        if (config == null || config.sharding == null || !config.sharding.enabled) {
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
        final GoldLeafShardEngine previous = activeEngine;
        if (previous != null) {
            unregisterIfOwned(previous);
            previous.close();
            activeEngine = null;
        }
    }

    public static @Nullable GoldLeafShardEngine getActiveEngine() {
        return activeEngine;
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
