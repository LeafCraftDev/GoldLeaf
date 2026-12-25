package ca.spottedleaf.moonrise.spi;

import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 SPI for zero-hydration outer visual-horizon {@code .lca -> wire} chunk streaming
 * ({@code goldleaf-ADR-040}, {@code GL-PATCH-001}, {@code S-005}).
 *
 * <p>Allows {@link ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader}
 * to query chunk presence strictly in memory ({@code O(1)} per-region presence bitset, zero
 * tick-thread disk I/O) and dispatch off-tick {@code .lca -> ClientboundLevelChunkWithLightPacket}
 * or {@code LCA_NET_V1} streaming without creating {@code PLAYER_TICKET}, {@code NewChunkHolder},
 * {@code LevelChunk}, or {@code ThreadedRegionizer} entries.</p>
 *
 * @governedBy goldleaf-ADR-040, goldleaf-ADR-001
 * @trace S-002, S-004, S-005, F-001
 */
public interface DirectVisualStreamSpi {

    enum Presence {
        PRESENT,
        ABSENT,
        UNKNOWN_COLD_REGION
    }

    /**
     * Returns {@code true} when opt-in zero-hydration outer-ring streaming is enabled.
     *
     * @return {@code true} if direct visual streaming is enabled
     */
    boolean isEnabled();

    /**
     * Strictly non-blocking in-memory presence check safe for Folia region tick threads
     * ({@code S-005}).
     *
     * @param level  owning server level
     * @param chunkX chunk X coordinate
     * @param chunkZ chunk Z coordinate
     * @return in-memory chunk persistence presence state
     */
    Presence checkPresenceNonBlocking(ServerLevel level, int chunkX, int chunkZ);

    /**
     * Attempts to submit an off-tick direct {@code .lca -> wire} visual stream request for
     * {@code (chunkX, chunkZ)}. Returns {@code true} if accepted (guaranteed to invoke either
     * {@code onSentDigest} or {@code onFallbackMoonrise} on the player's owning region thread
     * unless superseded by {@code sessionGen}), or {@code false} if rejected due to in-flight caps
     * or ineligible state.
     *
     * @param level              owning server level
     * @param player             receiving player
     * @param chunkX             chunk X coordinate
     * @param chunkZ             chunk Z coordinate
     * @param sessionGen         monotonic player streaming session generation
     * @param onSentDigest       callback receiving {@code (chunkKey, contentDigest)} on send completion
     * @param onFallbackMoonrise callback receiving {@code chunkKey} if Moonrise fallback is required
     * @return {@code true} if accepted for off-tick visual streaming
     */
    boolean trySubmitVisualStream(
        ServerLevel level,
        ServerPlayer player,
        int chunkX,
        int chunkZ,
        long sessionGen,
        BiConsumer<Long, Long> onSentDigest,
        LongConsumer onFallbackMoonrise
    );

    /**
     * Cancels and clears any per-player tracking state on disconnect or dimension change ({@code S-002}).
     *
     * @param playerId UUID of the player whose streams are being cancelled
     */
    void cancelPlayerStreams(UUID playerId);

    /**
     * Lock-free O(1) notification that a server-side block mutation occurred in {@code chunkKey}
     * so any viewer holding {@code chunkKey} in ghost/direct-streamed visual state invalidates its
     * recall digest and receives an updated chunk packet on recall ({@code goldleaf-ADR-040},
     * {@code S-005}, {@code F-001}).
     *
     * @param chunkKey packed chunk coordinate key
     */
    default void onChunkMutated(final long chunkKey) {
    }

    final class Holder {
        private static volatile @Nullable DirectVisualStreamSpi current;

        private Holder() {
        }
    }

    static void register(final @Nullable DirectVisualStreamSpi spi) {
        Holder.current = spi;
    }

    static void resetDefault() {
        Holder.current = null;
    }

    static @Nullable DirectVisualStreamSpi get() {
        return Holder.current;
    }

    static boolean isDirectStreamingEnabled() {
        final DirectVisualStreamSpi spi = Holder.current;
        return spi != null && spi.isEnabled();
    }

    static Presence queryPresenceNonBlocking(final ServerLevel level, final int chunkX, final int chunkZ) {
        final DirectVisualStreamSpi spi = Holder.current;
        if (spi == null || level == null) {
            return Presence.ABSENT;
        }
        return spi.checkPresenceNonBlocking(level, chunkX, chunkZ);
    }

    static boolean submitVisualStream(
        final ServerLevel level,
        final ServerPlayer player,
        final int chunkX,
        final int chunkZ,
        final long sessionGen,
        final BiConsumer<Long, Long> onSentDigest,
        final LongConsumer onFallbackMoonrise
    ) {
        final DirectVisualStreamSpi spi = Holder.current;
        if (spi == null || level == null || player == null) {
            return false;
        }
        return spi.trySubmitVisualStream(level, player, chunkX, chunkZ, sessionGen, onSentDigest, onFallbackMoonrise);
    }

    static void notifyCancelPlayerStreams(final @Nullable UUID playerId) {
        final DirectVisualStreamSpi spi = Holder.current;
        if (spi != null && playerId != null) {
            spi.cancelPlayerStreams(playerId);
        }
    }

    static void notifyChunkMutated(final long chunkKey) {
        final DirectVisualStreamSpi spi = Holder.current;
        if (spi != null) {
            spi.onChunkMutated(chunkKey);
        }
    }
}
