package ca.spottedleaf.moonrise.spi;

import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Mach-style external pager SPI decoupling {@code RegionizedPlayerChunkLoader} spatial
 * ring mechanism from Layer 2 working-set residency, ghost view-ring, refault-distance eviction,
 * direct {@code .lca} visual streaming, and per-dimension invalidation policy
 * ({@code goldleaf-ADR-047} {@code PAGER-03}, {@code GL-PATCH-001}).
 *
 * <p>All methods execute strictly on the player's owning Folia region tick thread with zero
 * synchronous chunk or disk I/O ({@code S-005}, {@code F-001}..{@code F-003}).</p>
 *
 * @governedBy goldleaf-ADR-047, goldleaf-ADR-001, goldleaf-ADR-038, goldleaf-ADR-040
 * @trace S-001, S-002, S-004, S-005, F-001, F-002, F-003
 */
public interface PlayerWorkingSetPagerSpi {

    /**
     * Sentinel digest indicating absent or invalidated client mirror state.
     */
    long INVALIDATED_OR_ABSENT = Long.MIN_VALUE;

    /**
     * Per-player working-set pager session owned by {@code PlayerChunkLoaderData}.
     */
    interface PlayerSession {

        long sessionGen();

        long bumpSessionGen();

        boolean isGhostViewEnabled();

        int effectiveEvictMargin();

        int effectiveMaxEvictionsPerTick(double heapUsedRatio);

        double triggerHeapRatio();

        boolean shouldEvictOuter(
            int dx,
            int dz,
            int effectiveSimDistance,
            double heapUsedRatio,
            boolean hasNonPlayerTickets,
            boolean isUnsaved,
            boolean isFreshUntouchedOuterChunk,
            int evictionsThisTick
        );

        boolean shouldRecallGhost(
            int dx,
            int dz,
            int effectiveSimDistance,
            double dirX,
            double dirZ,
            boolean movingFast
        );

        void onDirectVisualStreamSubmitted(long chunkKey);

        boolean onDirectVisualStreamSent(long chunkKey, long lcaDigest, long sessionGen);

        boolean onDirectVisualStreamFallback(long chunkKey, long sessionGen);

        void onServerChunkSent(long chunkKey, @Nullable LevelChunk chunk, boolean inSimRing);

        void onEvictOuterToGhost(long chunkKey, @Nullable LevelChunk chunk);

        boolean isGhostInvalidated(long chunkKey);

        boolean hasAnyInvalidatedGhost();

        long onRecallGhost(long chunkKey, int activeWorkingSetChunks, int maxEvictMargin, double heapUsedRatio);

        boolean canSkipChunkPacketResend(long chunkKey, @Nullable LevelChunk chunk);

        void clearRecalledDigest(long chunkKey);

        boolean onLeaveVisualRing(long chunkKey);

        void onChunkTravelStep(int maxEvictMargin, double heapUsedRatio);

        void forEachGhostedChunk(LongConsumer consumer);

        int ghostedCount();

        int transferPreservedTo(PlayerSession target, LongPredicate isPreservedInOverlap);

        void onPlayerDisconnect();
    }

    PlayerSession createSession(ServerLevel level, ServerPlayer player, long loaderId);

    void onChunkMutated(ServerLevel level, long chunkKey);

    void onDimensionUnload(ServerLevel level);

    final class Holder {
        private static volatile @Nullable PlayerWorkingSetPagerSpi provider;

        private Holder() {
        }
    }

    static @Nullable PlayerWorkingSetPagerSpi get() {
        return Holder.provider;
    }

    static void register(final PlayerWorkingSetPagerSpi provider) {
        Holder.provider = Objects.requireNonNull(provider, "provider");
    }

    static void resetDefault() {
        Holder.provider = null;
    }

    static void notifyChunkMutated(final @Nullable ServerLevel level, final long chunkKey) {
        final PlayerWorkingSetPagerSpi spi = Holder.provider;
        if (spi != null && level != null) {
            spi.onChunkMutated(level, chunkKey);
        }
    }

    static void notifyDimensionUnload(final @Nullable ServerLevel level) {
        final PlayerWorkingSetPagerSpi spi = Holder.provider;
        if (spi != null && level != null) {
            spi.onDimensionUnload(level);
        }
    }
}
