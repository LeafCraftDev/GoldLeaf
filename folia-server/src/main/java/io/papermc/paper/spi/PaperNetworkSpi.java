package io.papermc.paper.spi;

import io.netty.buffer.ByteBufAllocator;
import io.papermc.paper.network.ConnectionPacketRing;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate networking, protocol, and decode-time security SPI.
 *
 * <p>Zero product or config coupling: returns vanilla defaults when no Layer 2 provider is
 * registered.</p>
 */
public final class PaperNetworkSpi {

    public static final int TRAFFIC_CLASS_CONTROL = 0;
    public static final int TRAFFIC_CLASS_INTERACTIVE = 1;
    public static final int TRAFFIC_CLASS_COSMETIC = 2;
    public static final int TRAFFIC_CLASS_LAN_REPLICATION = 3;

    public interface Provider {
        default @Nullable NbtAccounter createServerboundNbtAccounter() {
            return null;
        }

        default boolean isEntityTrackerAllocationFreePurgeEnabled() {
            return false;
        }

        default boolean tryBroadcast(
            final Entity entity,
            final Set<ServerPlayerConnection> seenBy,
            final Packet<? super ClientGamePacketListener> packet
        ) {
            return false;
        }

        default boolean tryBroadcastToPlayers(
            final Entity entity,
            final ServerPlayer[] receivers,
            final int receiverCount,
            final Packet<? super ClientGamePacketListener> packet
        ) {
            return false;
        }

        default void beginTrackerTickBroadcastBatch() {
        }

        default void refreshLocalPlayersForBroadcastBatch(final List<ServerPlayer> localPlayers) {
        }

        default void endTrackerTickBroadcastBatch() {
        }

        default boolean trySendChunk(
            final ServerGamePacketListenerImpl connection,
            final ServerLevel level,
            final LevelChunk chunk,
            final boolean shouldModify
        ) {
            return false;
        }

        default void dispatchTechnicalProtocol(
            final UUID playerId,
            final String channel,
            final byte[] data,
            final BiPredicate<UUID, String> permissionCheck
        ) {
        }

        default boolean tryHandleCustomPayload(
            final ServerGamePacketListenerImpl connection,
            final String channel,
            final byte[] data
        ) {
            return false;
        }

        default void onPlayerJoin(final UUID playerId) {
        }

        default void onChannelRegister(final UUID playerId, final Set<String> channels) {
        }

        default void onPlayerTick(final UUID playerId, final long tickCount) {
        }

        default void onPlayerQuit(final UUID playerId) {
        }

        /**
         * Validates a serverbound book-edit payload.
         *
         * @param playerId player UUID submitting the edit
         * @param pages    submitted book page strings
         * @return {@code 0} if accepted, {@code 1} if rejected (drop), {@code 2} if rejected (disconnect)
         */
        default int validateBookEdit(final UUID playerId, final List<String> pages) {
            return 0;
        }

        /**
         * Enforces per-connection packet-burst rate limiting on untrusted serverbound packets.
         *
         * @param playerId   player UUID sending the packet
         * @param packetType packet category identifier
         * @return {@code 0} if accepted, {@code 1} if rejected (drop), {@code 2} if rejected (disconnect)
         */
        default int validatePacketBurst(final UUID playerId, final String packetType) {
            return 0;
        }

        default boolean isChatSigningDisabled() {
            return false;
        }

        default int connectionPacketRingSize() {
            return ConnectionPacketRing.DEFAULT_RING_CAPACITY;
        }

        /**
         * Resolves the Netty I/O event-loop thread count for a remote server transport.
         *
         * @param configuredThreads thread count from {@code io.netty.eventLoopThreads} ({@code <= 0} if unset)
         * @return resolved positive thread count, or {@code <= 0} to defer to Netty defaults
         */
        default int resolveNettyEventLoopThreads(final int configuredThreads) {
            return configuredThreads;
        }

        /**
         * Optional Netty {@link ByteBufAllocator} applied to accepted server channels
         * (e.g. {@code PooledByteBufAllocator.DEFAULT} to avoid Netty 4.2 {@code AdaptiveByteBufAllocator}
         * cross-CCD magazine contention).
         *
         * @return configured allocator, or {@code null} to keep Netty's default allocator
         */
        default @Nullable ByteBufAllocator channelAllocator() {
            return null;
        }

        /**
         * Records framed outbound wire bytes into lock-free telemetry ({@code goldleaf-ADR-063}).
         *
         * @param trafficClass one of {@code TRAFFIC_CLASS_*}
         * @param bytes        positive byte count
         */
        default void recordOutboundWireBytes(final int trafficClass, final long bytes) {
        }

        /**
         * Returns the lock-free global send headroom in {@code [0.0, 1.0]} ({@code 1.0} when
         * unconstrained or below 65% of WAN/LAN uplink budget).
         *
         * @return headroom scale in {@code [0.0, 1.0]}
         */
        default double globalSendHeadroom() {
            return 1.0d;
        }

        /**
         * Checks whether {@code player} has outbound chunk-send credit on their owning region.
         *
         * @param player region-owned player
         * @return {@code true} if chunk loading/encoding/sending may proceed
         */
        default boolean hasChunkSendCredit(final ServerPlayer player) {
            return true;
        }

        /**
         * Debits an estimated chunk send against {@code player}'s region-local send bucket.
         *
         * @param player region-owned player
         */
        default void consumeChunkSendCredit(final ServerPlayer player) {
        }

        /**
         * Fast pre-send check allowing {@code ServerEntity#sendChanges} to skip allocating
         * stateless cosmetic packets when {@code BroadcastLodController} confirms no viewers are
         * due this tick.
         *
         * @param entity tracked entity
         * @return {@code true} if stateless cosmetic packets should skip allocation this tick
         */
        default boolean shouldSkipCosmeticEntitySend(final Entity entity) {
            return false;
        }

        /**
         * Returns the progressive maximum recipient cap for dense ambient broadcasts
         * ({@code ClientboundBlockDestructionPacket}, ambient {@code ClientboundSoundPacket},
         * {@code goldleaf-ADR-063}). Close-range personal listeners ({@code <= 8b}) are always lossless.
         *
         * @param nearbyCount number of players in the nearby broadcast bucket
         * @return positive recipient cap, or {@link Integer#MAX_VALUE} when uncapped
         */
        default int ambientBroadcastMaxRecipients(final int nearbyCount) {
            return Integer.MAX_VALUE;
        }

        /**
         * Returns the progressive horizontal/3D radius multiplier in {@code (0.0, 1.0]} for dense
         * ambient broadcasts ({@code goldleaf-ADR-063}).
         *
         * @param nearbyCount number of players in the nearby broadcast bucket
         * @return radius multiplier in {@code (0.0, 1.0]}
         */
        default double ambientBroadcastRadiusScale(final int nearbyCount) {
            return 1.0d;
        }
    }

    private static volatile @Nullable Provider provider;

    private PaperNetworkSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static @Nullable NbtAccounter createServerboundNbtAccounter() {
        final Provider p = provider;
        return p != null ? p.createServerboundNbtAccounter() : null;
    }

    public static boolean isEntityTrackerAllocationFreePurgeEnabled() {
        final Provider p = provider;
        return p != null && p.isEntityTrackerAllocationFreePurgeEnabled();
    }

    public static boolean tryBroadcast(
        final Entity entity,
        final Set<ServerPlayerConnection> seenBy,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        final Provider p = provider;
        return p != null && p.tryBroadcast(entity, seenBy, packet);
    }

    public static boolean tryBroadcastToPlayers(
        final Entity entity,
        final ServerPlayer[] receivers,
        final int receiverCount,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        final Provider p = provider;
        return p != null && p.tryBroadcastToPlayers(entity, receivers, receiverCount, packet);
    }

    public static void beginTrackerTickBroadcastBatch() {
        final Provider p = provider;
        if (p != null) {
            p.beginTrackerTickBroadcastBatch();
        }
    }

    public static void endTrackerTickBroadcastBatch() {
        final Provider p = provider;
        if (p != null) {
            p.endTrackerTickBroadcastBatch();
        }
    }

    public static void refreshLocalPlayersForBroadcastBatch(final List<ServerPlayer> localPlayers) {
        final Provider p = provider;
        if (p != null) {
            p.refreshLocalPlayersForBroadcastBatch(localPlayers);
        }
    }

    public static boolean trySendChunk(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean shouldModify
    ) {
        final Provider p = provider;
        return p != null && p.trySendChunk(connection, level, chunk, shouldModify);
    }

    public static void dispatchTechnicalProtocol(
        final UUID playerId,
        final String channel,
        final byte[] data,
        final BiPredicate<UUID, String> permissionCheck
    ) {
        final Provider p = provider;
        if (p != null) {
            p.dispatchTechnicalProtocol(playerId, channel, data, permissionCheck);
        }
    }

    public static boolean tryHandleCustomPayload(
        final ServerGamePacketListenerImpl connection,
        final String channel,
        final byte[] data
    ) {
        final Provider p = provider;
        return p != null && p.tryHandleCustomPayload(connection, channel, data);
    }

    public static void onPlayerJoin(final UUID playerId) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerJoin(playerId);
        }
    }

    public static void onChannelRegister(final UUID playerId, final Set<String> channels) {
        final Provider p = provider;
        if (p != null) {
            p.onChannelRegister(playerId, channels);
        }
    }

    public static void onPlayerTick(final UUID playerId, final long tickCount) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerTick(playerId, tickCount);
        }
    }

    public static void onPlayerQuit(final UUID playerId) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerQuit(playerId);
        }
    }

    public static int validateBookEdit(final UUID playerId, final List<String> pages) {
        final Provider p = provider;
        return p != null ? p.validateBookEdit(playerId, pages) : 0;
    }

    public static int validatePacketBurst(final UUID playerId, final String packetType) {
        final Provider p = provider;
        return p != null ? p.validatePacketBurst(playerId, packetType) : 0;
    }

    public static boolean isChatSigningDisabled() {
        final Provider p = provider;
        return p != null && p.isChatSigningDisabled();
    }

    public static int connectionPacketRingSize() {
        final Provider p = provider;
        final int configured = p != null ? p.connectionPacketRingSize() : ConnectionPacketRing.DEFAULT_RING_CAPACITY;
        return ConnectionPacketRing.isValidCapacity(configured)
            ? configured
            : ConnectionPacketRing.DEFAULT_RING_CAPACITY;
    }

    public static int resolveNettyEventLoopThreadsOrDefault(final int configuredThreads) {
        final Provider p = provider;
        return p != null ? p.resolveNettyEventLoopThreads(configuredThreads) : configuredThreads;
    }

    public static @Nullable ByteBufAllocator channelAllocator() {
        final Provider p = provider;
        return p != null ? p.channelAllocator() : null;
    }

    public static void recordOutboundWireBytes(final int trafficClass, final long bytes) {
        final Provider p = provider;
        if (p != null && bytes > 0L) {
            p.recordOutboundWireBytes(trafficClass, bytes);
        }
    }

    public static double globalSendHeadroom() {
        final Provider p = provider;
        return p != null ? p.globalSendHeadroom() : 1.0d;
    }

    public static boolean hasChunkSendCredit(final ServerPlayer player) {
        final Provider p = provider;
        return p == null || p.hasChunkSendCredit(player);
    }

    public static void consumeChunkSendCredit(final ServerPlayer player) {
        final Provider p = provider;
        if (p != null) {
            p.consumeChunkSendCredit(player);
        }
    }

    public static boolean shouldSkipCosmeticEntitySend(final Entity entity) {
        final Provider p = provider;
        return p != null && p.shouldSkipCosmeticEntitySend(entity);
    }

    public static int ambientBroadcastMaxRecipients(final int nearbyCount) {
        final Provider p = provider;
        return p != null ? p.ambientBroadcastMaxRecipients(nearbyCount) : Integer.MAX_VALUE;
    }

    public static double ambientBroadcastRadiusScale(final int nearbyCount) {
        final Provider p = provider;
        return p != null ? p.ambientBroadcastRadiusScale(nearbyCount) : 1.0d;
    }
}
