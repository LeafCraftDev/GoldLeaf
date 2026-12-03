package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default Layer 2 implementation of {@link OffTickChunkPacketController}
 * ({@code goldleaf-ADR-009} §1.3).
 *
 * <p>Captures an immutable {@link ChunkPacketPlan} guarded by per-section {@code sectionEpoch}
 * values on the owning region thread, constructs {@link ClientboundLevelChunkWithLightPacket}
 * (whose {@code isReady()} gate lets Paper's Async-Anti-Xray and Netty I/O threads run off-tick
 * without reordering packets), and enqueues the packet in strict FIFO order. If any section epoch
 * mutated or preparation/dispatch fails, returns {@code false} so {@code PlayerChunkSender}
 * falls back synchronously instead of ever dropping a chunk ({@code S-004}, {@code S-005}).</p>
 */
public final class DefaultOffTickChunkPacketController implements OffTickChunkPacketController {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultOffTickChunkPacketController.class);

    private final AtomicLong offTickSentCount = new AtomicLong();
    private final AtomicLong staleFallbackCount = new AtomicLong();
    private final AtomicLong deferredEncodeCompletedCount = new AtomicLong();
    private final AtomicLong deferredEncodeFallbackCount = new AtomicLong();

    @Override
    public boolean trySendOffTick(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean shouldModifyAntiXray
    ) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(chunk, "chunk");
        if (!connection.isAcceptingMessages()) {
            return false;
        }
        final GoldLeafConfig.Network netCfg = GoldLeafConfig.get().network;
        if (!shouldModifyAntiXray) {
            if (!netCfg.offTickChunkPacketEncoding) {
                return false;
            }
            return this.trySendDeferredClean(connection, level, chunk);
        }
        if (!netCfg.antiXrayOffTickEncoding) {
            return false;
        }

        final ChunkPacketPlan plan = ChunkPacketPlan.capture(chunk, true);
        final ClientboundLevelChunkWithLightPacket packet;
        try {
            packet = new ClientboundLevelChunkWithLightPacket(
                chunk,
                level.getLightEngine(),
                null,
                null,
                true
            );
        } catch (final RuntimeException error) {
            LOGGER.warn(
                "Off-tick chunk packet preparation failed for ({}, {}); falling back to synchronous send",
                plan.chunkX(),
                plan.chunkZ(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }

        return this.dispatchPreparedPacket(connection, chunk, plan, packet);
    }

    /**
     * Clean (non-Anti-Xray) deferred off-tick packet path ({@code goldleaf-ADR-031} §3.1):
     * captures immutable section snapshots on the owning Folia region tick thread, enqueues the
     * {@code ready = false} packet synchronously into {@code connection.send(...)} to preserve
     * strict FIFO ordering, and dispatches wire encoding to {@code GoldLeaf-ChunkEncode-*} workers.
     */
    private boolean trySendDeferredClean(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk
    ) {
        final ClientboundLevelChunkWithLightPacket.DeferredChunkPacket deferred;
        try {
            deferred = ClientboundLevelChunkWithLightPacket.createDeferred(chunk, level.getLightEngine());
        } catch (final RuntimeException error) {
            LOGGER.warn(
                "Deferred off-tick chunk snapshot capture failed for ({}, {}); falling back to synchronous send",
                chunk.getPos().x(),
                chunk.getPos().z(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        try {
            connection.send(deferred.packet());
        } catch (final RuntimeException error) {
            deferred.releaseSnapshots();
            LOGGER.warn(
                "Deferred off-tick chunk packet enqueue failed for ({}, {}); falling back to synchronous send",
                chunk.getPos().x(),
                chunk.getPos().z(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        this.offTickSentCount.incrementAndGet();
        final Connection netConn = connection.connection;
        OffTickChunkPacketController.submitDeferredEncode(() ->
            this.completeDeferredOnWorker(
                deferred,
                netConn,
                ClientboundLevelChunkPacketData::encodeSections,
                ClientboundLevelChunkPacketData::encodeSections
            )
        );
        return true;
    }

    /**
     * Worker-side completion and fail-closed recovery for deferred chunk packets
     * ({@code goldleaf-ADR-031} §3.1, {@code S-001}, {@code S-002}, {@code S-004}).
     * Package-private with injectable encoders for Gate 1 fault-injection tests.
     */
    void completeDeferredOnWorker(
        final ClientboundLevelChunkWithLightPacket.DeferredChunkPacket deferred,
        final @Nullable Connection netConn,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> primaryEncoder,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> fallbackEncoder
    ) {
        final ClientboundLevelChunkWithLightPacket packet = deferred.packet();
        try {
            final byte[] encoded = Objects.requireNonNull(primaryEncoder.apply(deferred.sections()), "encoded");
            packet.chunkData().completeDeferredBuffer(encoded);
            this.deferredEncodeCompletedCount.incrementAndGet();
        } catch (final Throwable primaryErr) {
            this.deferredEncodeFallbackCount.incrementAndGet();
            LOGGER.warn(
                "Deferred off-tick chunk wire encode failed for ({}, {}); attempting Tier 0 Java fallback",
                packet.x(),
                packet.z(),
                primaryErr
            );
            try {
                final byte[] fallback = Objects.requireNonNull(fallbackEncoder.apply(deferred.sections()), "fallback");
                packet.chunkData().completeDeferredBuffer(fallback);
                this.deferredEncodeCompletedCount.incrementAndGet();
            } catch (final Throwable fallbackErr) {
                LOGGER.warn(
                    "Deferred off-tick chunk Tier 0 fallback failed for ({}, {}); disconnecting client cleanly (S-001, S-004)",
                    packet.x(),
                    packet.z(),
                    fallbackErr
                );
                if (netConn != null) {
                    try {
                        netConn.disconnect(Component.translatable("multiplayer.disconnect.generic"));
                    } catch (final Throwable disconnectErr) {
                        LOGGER.warn(
                            "Failed to disconnect connection after double chunk-encode failure for ({}, {})",
                            packet.x(),
                            packet.z(),
                            disconnectErr
                        );
                    }
                }
            }
        } finally {
            deferred.releaseSnapshots();
            if (netConn != null) {
                try {
                    netConn.flushChannel();
                } catch (final Throwable flushErr) {
                    LOGGER.warn(
                        "Failed to flush Netty channel after deferred chunk encode for ({}, {})",
                        packet.x(),
                        packet.z(),
                        flushErr
                    );
                }
            }
        }
    }

    /**
     * Runs off-tick packet preparation on {@link OffTickChunkPacketController#submitOffTick}
     * daemon workers ({@code S-005}) and dispatches the resulting packet only if the captured
     * {@code sectionEpoch} snapshot is still fresh ({@code S-004}).
     */
    CompletableFuture<Boolean> prepareAndDispatchAsync(
        final ServerGamePacketListenerImpl connection,
        final LevelChunk chunk,
        final ChunkPacketPlan plan,
        final Function<ChunkPacketPlan, ClientboundLevelChunkWithLightPacket> packetEncoder
    ) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(packetEncoder, "packetEncoder");
        return OffTickChunkPacketController.submitOffTick(plan, packetEncoder)
            .handle((packet, err) -> {
                if (err != null || packet == null) {
                    this.staleFallbackCount.incrementAndGet();
                    return false;
                }
                return this.dispatchPreparedPacket(connection, chunk, plan, packet);
            });
    }

    boolean dispatchPreparedPacket(
        final ServerGamePacketListenerImpl connection,
        final LevelChunk chunk,
        final ChunkPacketPlan plan,
        final ClientboundLevelChunkWithLightPacket packet
    ) {
        if (!connection.isAcceptingMessages()) {
            return false;
        }
        if (plan.isStale(chunk)) {
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        try {
            connection.send(packet);
        } catch (final RuntimeException error) {
            LOGGER.warn(
                "Off-tick chunk packet send failed for ({}, {}); falling back to synchronous send",
                plan.chunkX(),
                plan.chunkZ(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        this.offTickSentCount.incrementAndGet();
        return true;
    }

    public long offTickSentCount() {
        return this.offTickSentCount.get();
    }

    public long staleFallbackCount() {
        return this.staleFallbackCount.get();
    }

    public long deferredEncodeCompletedCount() {
        return this.deferredEncodeCompletedCount.get();
    }

    public long deferredEncodeFallbackCount() {
        return this.deferredEncodeFallbackCount.get();
    }
}
