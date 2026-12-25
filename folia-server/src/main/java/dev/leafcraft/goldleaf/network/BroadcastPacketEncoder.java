package dev.leafcraft.goldleaf.network;

import java.util.Set;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 pre-encoded entity broadcast SPI hooked into
 * {@code ChunkMap.TrackedEntity#sendToTrackingPlayers} ({@code goldleaf-ADR-009} §1.2).
 *
 * <p>Allows high-fan-out entity packets to be serialized once into an immutable reference-counted
 * buffer for unintercepted viewers while falling back cleanly to {@code connection.send(packet)}
 * whenever a per-player packet listener/interceptor is attached ({@code S-004}).</p>
 */
public interface BroadcastPacketEncoder {

    /**
     * Attempts to broadcast {@code packet} for {@code entity} to all {@code seenBy} viewers.
     *
     * @return {@code true} if the encoder handled delivery for all viewers in {@code seenBy}, or
     *         {@code false} to fall back to the stock per-viewer {@code connection.send(packet)} loop
     */
    boolean tryBroadcast(
        Entity entity,
        Set<ServerPlayerConnection> seenBy,
        Packet<? super ClientGamePacketListener> packet
    );

    /**
     * Attempts to broadcast {@code packet} for {@code entity} to {@code receivers[0..receiverCount)}.
     *
     * @param entity        source entity for the broadcast
     * @param receivers     array of target receivers
     * @param receiverCount number of valid elements in {@code receivers}
     * @param packet        packet to serialize once and fan out
     * @return {@code true} if all receivers were handled, or {@code false} to fall back per-player
     */
    default boolean tryBroadcastToPlayers(
        final Entity entity,
        final ServerPlayer[] receivers,
        final int receiverCount,
        final Packet<? super ClientGamePacketListener> packet
    ) {
        return false;
    }

    /**
     * Marks the start of a region-thread entity-tracker tick so implementations can coalesce
     * outbound Netty flushes per touched viewer channel until {@link #endTrackerTickBatch()}.
     */
    default void beginTrackerTickBatch() {
    }

    /**
     * Flushes all viewer channels touched since {@link #beginTrackerTickBatch()} on the current
     * region thread (always invoked from {@code finally}).
     */
    default void endTrackerTickBatch() {
    }

    static @Nullable BroadcastPacketEncoder get() {
        return Holder.current;
    }

    static void register(final @Nullable BroadcastPacketEncoder encoder) {
        Holder.current = encoder;
    }

    static void resetDefault() {
        Holder.current = null;
    }

    final class Holder {
        private static volatile @Nullable BroadcastPacketEncoder current;

        private Holder() {
        }
    }
}
