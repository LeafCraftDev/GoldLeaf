package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.spi.ChunkLoadBackpressureSpi;
import dev.leafcraft.goldleaf.bot.SyntheticPlayerService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.RegionHealthSnapshot;
import dev.leafcraft.goldleaf.protocol.BuiltInTechnicalProtocolHandlers;
import dev.leafcraft.goldleaf.protocol.TechnicalProtocolCodecs;
import dev.leafcraft.goldleaf.protocol.TechnicalProtocolRegistry;
import dev.leafcraft.goldleaf.security.ChunkLoadBackpressurePolicy;
import dev.leafcraft.goldleaf.security.DecodeTimePacketGuard;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.spi.PaperNetworkSpi;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 bootstrap registrar for networking, {@code LCA_NET_V1} chunk wire streaming,
 * technical client protocols, chunk-load backpressure, and decode-time packet guards.
 */
public final class NetworkBootstrapRegistrar {

    private static final Logger LOGGER = LoggerFactory.getLogger(NetworkBootstrapRegistrar.class);

    private NetworkBootstrapRegistrar() {
    }

    public static void register(final @Nullable GoldLeafConfig config) {
        if (io.papermc.paper.spi.NativeCipherSpi.Holder.get() == null) {
            io.papermc.paper.spi.NativeCipherSpi.Holder.register(GoldLeafAesCfb8Cipher.createSpiProvider());
        }
        if (BroadcastPacketEncoder.get() == null) {
            BroadcastPacketEncoder.register(SharedBroadcastPacketEncoder.createDefault());
        }
        if (OffTickChunkPacketController.get() == null) {
            OffTickChunkPacketController.register(new DefaultOffTickChunkPacketController());
        }
        if (config != null && config.network != null && config.network.lcaNetV1Enabled) {
            if (ChunkStreamInterceptor.get() == null) {
                ChunkStreamInterceptor.register(LcaNetWireEngine.fromConfig(
                    LcaResidencyManager.global().cacheForWorld(LcaResidencyManager.DEFAULT_WORLD_ID),
                    LcaResidencyManager.global(),
                    config.network,
                    0L,
                    null,
                    (connection, channel, wirePayload) -> {
                        connection.send(new ClientboundCustomPayloadPacket(
                            new DiscardedPayload(
                                Identifier.parse(channel),
                                wirePayload
                            )
                        ));
                        return true;
                    }
                ));
            }
        }
        BuiltInTechnicalProtocolHandlers.setPayloadSender((playerId, channelId, wirePayload) -> {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getPlayerList() == null) {
                return false;
            }
            final ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null || player.connection == null) {
                return false;
            }
            player.connection.send(new ClientboundCustomPayloadPacket(
                new DiscardedPayload(
                    Identifier.parse(channelId),
                    wirePayload
                )
            ));
            return true;
        });
        BuiltInTechnicalProtocolHandlers.setPlayerStateProvider(playerId -> {
            final MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getPlayerList() == null) {
                return null;
            }
            final ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null) {
                return null;
            }
            final ServerLevel level = player.level();
            final UUID worldUuid = (level != null && level.getWorld() != null) ? level.getWorld().getUID() : null;
            return new BuiltInTechnicalProtocolHandlers.PlayerProtocolState(
                worldUuid,
                player.getFoodData().getSaturationLevel(),
                player.getFoodData().exhaustionLevel
            );
        });
        dev.leafcraft.goldleaf.protocol.GoldLeafTechnicalProtocolResponders.global().installIntoBuiltInHandlers();
        BuiltInTechnicalProtocolHandlers.syncFromConfig(
            TechnicalProtocolRegistry.global(),
            config != null ? config.protocols : null
        );
        BuiltInTechnicalProtocolHandlers.syncLodFromConfig(
            TechnicalProtocolRegistry.global(),
            config != null ? config.lod : null
        );
        ChunkLoadBackpressureSpi.register(new ChunkLoadBackpressureSpi() {
            @Override
            public long evaluate(
                final UUID playerId,
                final int pending,
                final long baseMaxGens,
                final int sendDistance,
                final long nowNanos
            ) {
                return ChunkLoadBackpressurePolicy.get()
                    .evaluate(playerId, pending, baseMaxGens, sendDistance, nowNanos)
                    .maxGenerationsThisTick();
            }

            @Override
            public int evaluateSendDistance(
                final UUID playerId,
                final int pending,
                final long baseMaxGens,
                final int sendDistance,
                final long nowNanos
            ) {
                return ChunkLoadBackpressurePolicy.get()
                    .evaluate(playerId, pending, baseMaxGens, sendDistance, nowNanos)
                    .effectiveSendDistance();
            }

            @Override
            public long evaluateLoadCap(final UUID playerId, final long baseMaxLoads, final long nowNanos) {
                return ChunkLoadBackpressurePolicy.get().evaluateLoadCap(playerId, baseMaxLoads, nowNanos);
            }

            @Override
            public void recordNewChunkGenerations(final UUID playerId, final int generatedCount, final long nowNanos) {
                ChunkLoadBackpressurePolicy.get().recordNewChunkGenerations(playerId, generatedCount, nowNanos);
            }
        });
        PaperNetworkSpi.register(new PaperNetworkSpi.Provider() {
            @Override
            public NbtAccounter createServerboundNbtAccounter() {
                return DecodeTimePacketGuard.createServerboundNbtAccounter();
            }

            @Override
            public boolean isEntityTrackerAllocationFreePurgeEnabled() {
                return GoldLeafConfig.get().network.entityTrackerAllocationFreePurge;
            }

            @Override
            public boolean tryBroadcast(
                final Entity entity,
                final Set<ServerPlayerConnection> seenBy,
                final Packet<? super ClientGamePacketListener> packet
            ) {
                final BroadcastPacketEncoder encoder = BroadcastPacketEncoder.get();
                return encoder != null && encoder.tryBroadcast(entity, seenBy, packet);
            }

            @Override
            public boolean tryBroadcastToPlayers(
                final Entity entity,
                final ServerPlayer[] receivers,
                final int receiverCount,
                final Packet<? super ClientGamePacketListener> packet
            ) {
                final BroadcastPacketEncoder encoder = BroadcastPacketEncoder.get();
                return encoder != null && encoder.tryBroadcastToPlayers(entity, receivers, receiverCount, packet);
            }

            @Override
            public void beginTrackerTickBroadcastBatch() {
                final BroadcastPacketEncoder encoder = BroadcastPacketEncoder.get();
                if (encoder != null) {
                    encoder.beginTrackerTickBatch();
                }
            }

            @Override
            public void refreshLocalPlayersForBroadcastBatch(final List<ServerPlayer> localPlayers) {
                SharedBroadcastPacketEncoder.refreshLocalPlayersForBatch(localPlayers);
            }

            @Override
            public void endTrackerTickBroadcastBatch() {
                final BroadcastPacketEncoder encoder = BroadcastPacketEncoder.get();
                if (encoder != null) {
                    encoder.endTrackerTickBatch();
                }
            }

            @Override
            public boolean trySendChunk(
                final ServerGamePacketListenerImpl connection,
                final ServerLevel level,
                final LevelChunk chunk,
                final boolean shouldModify
            ) {
                final ChunkStreamInterceptor streamInterceptor = ChunkStreamInterceptor.get();
                if (streamInterceptor != null
                    && streamInterceptor.supportsConnection(connection)
                    && streamInterceptor.trySendChunk(connection, level, chunk, shouldModify)) {
                    return true;
                }
                if (QuicksilverChunkRefSender.global().trySendChunk(connection, level, chunk, shouldModify)) {
                    return true;
                }
                final OffTickChunkPacketController offTickController = OffTickChunkPacketController.get();
                final GoldLeafConfig.Network netCfg = GoldLeafConfig.get().network;
                return offTickController != null
                    && ((!shouldModify && netCfg.offTickChunkPacketEncoding)
                        || (shouldModify && netCfg.antiXrayOffTickEncoding))
                    && offTickController.trySendOffTick(connection, level, chunk, shouldModify);
            }

            @Override
            public void dispatchTechnicalProtocol(
                final UUID playerId,
                final String channel,
                final byte[] data,
                final BiPredicate<UUID, String> permissionCheck
            ) {
                final TechnicalProtocolRegistry registry = TechnicalProtocolRegistry.global();
                if (!registry.isEmpty()) {
                    registry.dispatchIncoming(playerId, channel, data, permissionCheck);
                }
            }

            @Override
            public boolean tryHandleCustomPayload(
                final ServerGamePacketListenerImpl connection,
                final String channel,
                final byte[] data
            ) {
                if (connection == null || connection.player == null || channel == null || data == null) {
                    return false;
                }
                if (QuicksilverChunkRefSender.CHANNEL.equals(channel)) {
                    return QuicksilverChunkRefSender.global().handleCustomPayload(connection, data);
                }
                if (QuicksilverEntityFanOutSender.CHANNEL.equals(channel)) {
                    return QuicksilverEntityFanOutSender.global().handleCustomPayload(connection, data);
                }
                if (DictEntityWaveCodec.isAcceptedChannel(channel)) {
                    return DictEntityWaveCodec.handleCustomPayload(connection, channel, data);
                }
                final ChunkStreamInterceptor interceptor = ChunkStreamInterceptor.get();
                if (!(interceptor instanceof LcaNetWireEngine engine)) {
                    return false;
                }
                if (LcaNetWireEngine.CHANNEL_HANDSHAKE.equals(channel)) {
                    final UUID playerId = connection.player.getUUID();
                    final LcaNetWireEngine.NegotiatedSession session = engine.handleClientHandshake(playerId, data);
                    final byte[] ackBytes = LcaNetWireEngine.buildHandshakeAckBytes(session);
                    connection.send(new ClientboundCustomPayloadPacket(
                        new DiscardedPayload(
                            Identifier.parse(LcaNetWireEngine.CHANNEL_HANDSHAKE),
                            ackBytes
                        )
                    ));
                    LOGGER.info(
                        "[GoldLeaf-LcaNet] Native LCA_NET_V1 handshake from {}: active={}, caps=0x{}, cacheKiB={}, parityHash=0x{}",
                        connection.player.getScoreboardName(),
                        session.lcaStreamActive(),
                        Integer.toHexString(session.activeCapabilities()),
                        session.negotiatedCacheBudgetKiB(),
                        Long.toHexString(session.registryParityHash64())
                    );
                    return true;
                }
                if (LcaNetWireEngine.CHANNEL_CHUNK_DIGEST.equals(channel)) {
                    return true;
                }
                return false;
            }

            @Override
            public void onPlayerJoin(final UUID playerId) {
                final TechnicalProtocolRegistry registry = TechnicalProtocolRegistry.global();
                if (!registry.isEmpty()) {
                    registry.onPlayerJoin(playerId);
                }
            }

            @Override
            public void onChannelRegister(final UUID playerId, final Set<String> channels) {
                final TechnicalProtocolRegistry registry = TechnicalProtocolRegistry.global();
                if (!registry.isEmpty() && channels != null) {
                    for (final String channel : channels) {
                        registry.onChannelRegister(playerId, channel);
                    }
                }
            }

            @Override
            public void onPlayerTick(final UUID playerId, final long tickCount) {
                final TechnicalProtocolRegistry registry = TechnicalProtocolRegistry.global();
                if (!registry.isEmpty()) {
                    registry.onPlayerTick(playerId);
                }
            }

            @Override
            public void onPlayerQuit(final UUID playerId) {
                final ChunkStreamInterceptor interceptor = ChunkStreamInterceptor.get();
                if (interceptor instanceof LcaNetWireEngine engine) {
                    engine.unregisterConnection(playerId);
                }
                QuicksilverChunkRefSender.global().onPlayerQuit(playerId);
                QuicksilverEntityFanOutSender.global().onPlayerQuit(playerId);
                DictEntityWaveCodec.onPlayerQuit(playerId);
                TechnicalProtocolRegistry.global().onPlayerQuit(playerId);
                ChunkLoadBackpressurePolicy.get().onPlayerQuit(playerId);
                DecodeTimePacketGuard.global().onPlayerQuit(playerId);
                RegionHealthSnapshot.global().onPlayerQuit(playerId);
                SyntheticPlayerService.global().onOwnerQuit(playerId);
            }

            @Override
            public int validateBookEdit(final UUID playerId, final List<String> pages) {
                final DecodeTimePacketGuard.ValidationDecision decision = DecodeTimePacketGuard.global().validateBookPayload(
                    playerId,
                    pages,
                    System.currentTimeMillis() / 1000L
                );
                if (decision.accepted()) {
                    return 0;
                }
                return decision.shouldDisconnect() ? 2 : 1;
            }

            @Override
            public int validatePacketBurst(final UUID playerId, final String packetType) {
                final DecodeTimePacketGuard.ValidationDecision decision = DecodeTimePacketGuard.global().validatePacketBurst(
                    playerId,
                    packetType,
                    System.nanoTime() / 1_000_000L
                );
                if (decision.accepted()) {
                    return 0;
                }
                return decision.shouldDisconnect() ? 2 : 1;
            }

            @Override
            public boolean isChatSigningDisabled() {
                final GoldLeafConfig cfg = GoldLeafConfig.get();
                return cfg != null && cfg.security != null && cfg.security.disableChatSigning;
            }

            @Override
            public int connectionPacketRingSize() {
                final GoldLeafConfig cfg = GoldLeafConfig.get();
                return cfg != null && cfg.network != null
                    ? cfg.network.connectionPacketRingSize
                    : io.papermc.paper.network.ConnectionPacketRing.DEFAULT_RING_CAPACITY;
            }

            @Override
            public int resolveNettyEventLoopThreads(final int configuredThreads) {
                return dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(
                    configuredThreads,
                    GoldLeafConfig.get(),
                    dev.leafcraft.goldleaf.config.HardwareEnvelope.detect()
                );
            }

            @Override
            public io.netty.buffer.@Nullable ByteBufAllocator channelAllocator() {
                final GoldLeafConfig cfg = GoldLeafConfig.get();
                if (cfg == null || cfg.network == null || !cfg.network.nettyPooledAllocator) {
                    return null;
                }
                final String explicit = System.getProperty("io.netty.allocator.type");
                if (explicit != null && !explicit.isBlank()) {
                    return null;
                }
                return io.netty.buffer.PooledByteBufAllocator.DEFAULT;
            }

            @Override
            public void recordOutboundWireBytes(final int trafficClass, final long bytes) {
                OutboundBandwidthTelemetry.global().recordOutboundBytes(trafficClass, bytes);
            }

            @Override
            public double globalSendHeadroom() {
                final GoldLeafConfig cfg = GoldLeafConfig.get();
                if (cfg == null || cfg.network == null || !cfg.network.sendDrivenComputeGating) {
                    return 1.0D;
                }
                return OutboundBandwidthTelemetry.global().snapshot().globalSendHeadroom();
            }

            @Override
            @SuppressWarnings("java:S2583") // TickRegionScheduler.getCurrentRegion() is @NullMarked but returns null off-region
            public boolean hasChunkSendCredit(final ServerPlayer player) {
                if (player == null
                    || player.connection == null
                    || player.connection.connection == null
                    || !ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(player)) {
                    return true;
                }
                final var curRegion = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
                if (curRegion == null) {
                    return true;
                }
                final var pacer = curRegion.getData().getRegionChunkPacer();
                if (pacer == null) {
                    return true;
                }
                final ChunkStreamInterceptor streamInterceptor = ChunkStreamInterceptor.get();
                final boolean negotiated = (streamInterceptor instanceof LcaNetWireEngine engine
                    && engine.isNegotiated(player.getUUID()))
                    || DictEntityWaveCodec.isNegotiated(player.getUUID());
                final int totalPlayers = player.level().getServer() != null
                    ? player.level().getServer().getPlayerCount()
                    : 1;
                return pacer.bandwidthLimiter().hasChunkSendCredit(
                    player,
                    player.connection.connection.channel,
                    negotiated,
                    totalPlayers
                );
            }

            @Override
            @SuppressWarnings("java:S2583") // TickRegionScheduler.getCurrentRegion() is @NullMarked but returns null off-region
            public void consumeChunkSendCredit(final ServerPlayer player) {
                if (player == null || !ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(player)) {
                    return;
                }
                final var curRegion = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
                if (curRegion == null) {
                    return;
                }
                final var pacer = curRegion.getData().getRegionChunkPacer();
                if (pacer == null) {
                    return;
                }
                final ChunkStreamInterceptor streamInterceptor = ChunkStreamInterceptor.get();
                final boolean negotiated = (streamInterceptor instanceof LcaNetWireEngine engine
                    && engine.isNegotiated(player.getUUID()))
                    || DictEntityWaveCodec.isNegotiated(player.getUUID());
                pacer.bandwidthLimiter().consumeEstimatedChunkSend(player, negotiated);
            }

            @Override
            public boolean shouldSkipCosmeticEntitySend(final Entity entity) {
                return SharedBroadcastPacketEncoder.canSkipStatelessCosmeticForEntity(entity);
            }

            @Override
            public int ambientBroadcastMaxRecipients(final int nearbyCount) {
                return BroadcastLodController.ambientBroadcastMaxRecipients(
                    nearbyCount,
                    OutboundBandwidthTelemetry.global().snapshot().globalSendHeadroom()
                );
            }

            @Override
            public double ambientBroadcastRadiusScale(final int nearbyCount) {
                return BroadcastLodController.ambientBroadcastRadiusScale(
                    nearbyCount,
                    OutboundBandwidthTelemetry.global().snapshot().globalSendHeadroom()
                );
            }
        });
    }
}
