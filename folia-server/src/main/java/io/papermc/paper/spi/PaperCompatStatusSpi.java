package io.papermc.paper.spi;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate lock-free global status plane SPI ({@code goldleaf-ADR-044}
 * {@code COMPAT-02}, {@code COMPAT-03}).
 *
 * <p>Owning region threads publish compact {@link RegionStatusDelta} entries into lock-free MPSC
 * queues drained exclusively by the single-writer global tick thread, updating a per-UUID immutable
 * {@link EntityStatusSnapshot} table, a join/quit-swapped online roster, and an RCU-published
 * {@link ServerMetricsSnapshot} with zero tick-thread locks ({@code S-005}).</p>
 */
public final class PaperCompatStatusSpi {

    public record EntityStatusSnapshot(
        UUID entityId,
        String name,
        String worldName,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        double health,
        double maxHealth,
        int foodLevel,
        int gameModeId,
        int expLevel,
        boolean alive,
        boolean player,
        boolean remoteReplica,
        @Nullable String authoritativeShardId,
        long publishedTick
    ) {
        public EntityStatusSnapshot {
            Objects.requireNonNull(entityId, "entityId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(worldName, "worldName");
        }
    }

    public record ServerMetricsSnapshot(
        double tps1m,
        double tps5m,
        double tps15m,
        double averageTickTimeMs,
        int activeRegionCount,
        long publishedEpochNanos
    ) {
        public static final ServerMetricsSnapshot INITIAL =
            new ServerMetricsSnapshot(20.0d, 20.0d, 20.0d, 0.0d, 0, 0L);
    }

    public record RegionStatusDelta(
        long regionId,
        String worldName,
        EntityStatusSnapshot snapshot,
        boolean removed
    ) {
        public RegionStatusDelta {
            Objects.requireNonNull(worldName, "worldName");
            Objects.requireNonNull(snapshot, "snapshot");
        }
    }

    /**
     * Timestamped immutable entity status entry stored in the bounded Global Status Plane time-series ring
     * ({@code goldleaf-ADR-044}, {@code S-005}).
     *
     * @param snapshot                immutable entity status snapshot
     * @param publishedWallTimeMillis wall-clock publish timestamp in milliseconds
     */
    public record TimestampedEntityStatus(
        EntityStatusSnapshot snapshot,
        long publishedWallTimeMillis
    ) {
        public TimestampedEntityStatus {
            Objects.requireNonNull(snapshot, "snapshot");
        }
    }

    /**
     * Timestamped immutable server metrics entry stored in the bounded Global Status Plane metrics ring
     * ({@code goldleaf-ADR-044}, {@code S-005}).
     *
     * @param snapshot                immutable server metrics snapshot
     * @param publishedWallTimeMillis wall-clock publish timestamp in milliseconds
     */
    public record TimestampedServerMetrics(
        ServerMetricsSnapshot snapshot,
        long publishedWallTimeMillis
    ) {
        public TimestampedServerMetrics {
            Objects.requireNonNull(snapshot, "snapshot");
        }
    }

    public interface Provider {
        default boolean isStatusPlaneActive() {
            return !PaperCompatLocalitySpi.isStrictLocalityMode();
        }

        void seedPlayerJoin(EntityStatusSnapshot initialSnapshot);

        void publishRegionStatusDelta(RegionStatusDelta delta);

        void onPlayerQuit(UUID playerId);

        int drainPendingDeltas();

        @Nullable EntityStatusSnapshot getEntityStatus(UUID entityId);

        default @Nullable TimestampedEntityStatus getEntityStatusAtTick(final UUID entityId, final long targetTick) {
            return null;
        }

        default @Nullable TimestampedEntityStatus getEntityStatusAtWallTime(
            final UUID entityId,
            final long targetWallTimeMillis
        ) {
            return null;
        }

        List<UUID> getOnlinePlayerIds();

        ServerMetricsSnapshot getServerMetrics();

        default @Nullable TimestampedServerMetrics getServerMetricsAtWallTime(final long targetWallTimeMillis) {
            return null;
        }

        void recordRegionTickMetrics(long regionId, String worldId, long durationNanos, int playerCount, int chunkCount);

        void updateWorldTickableTileEntities(String worldName, long regionId, int count);

        int getWorldTickableTileEntities(String worldName);

        void updateForceLoadedChunk(String worldName, long chunkKey, boolean forceLoaded);

        boolean isChunkForceLoaded(String worldName, long chunkKey);

        long[] getForceLoadedChunks(String worldName);
    }

    private static volatile @Nullable Provider provider;

    private PaperCompatStatusSpi() {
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

    public static boolean isActive() {
        final Provider p = provider;
        return p != null && p.isStatusPlaneActive();
    }

    public static void seedPlayerJoin(final EntityStatusSnapshot initialSnapshot) {
        final Provider p = provider;
        if (p != null && p.isStatusPlaneActive()) {
            p.seedPlayerJoin(initialSnapshot);
        }
    }

    public static void publishRegionStatusDelta(final RegionStatusDelta delta) {
        final Provider p = provider;
        if (p != null && p.isStatusPlaneActive()) {
            p.publishRegionStatusDelta(delta);
        }
    }

    public static void onPlayerQuit(final UUID playerId) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerQuit(playerId);
        }
    }

    public static int drainPendingDeltas() {
        final Provider p = provider;
        return p != null ? p.drainPendingDeltas() : 0;
    }

    public static @Nullable EntityStatusSnapshot getEntityStatus(final UUID entityId) {
        final Provider p = provider;
        return (p != null && entityId != null) ? p.getEntityStatus(entityId) : null;
    }

    public static @Nullable TimestampedEntityStatus getEntityStatusAtTick(final UUID entityId, final long targetTick) {
        final Provider p = provider;
        return (p != null && entityId != null && p.isStatusPlaneActive())
            ? p.getEntityStatusAtTick(entityId, targetTick)
            : null;
    }

    public static @Nullable TimestampedEntityStatus getEntityStatusAtWallTime(
        final UUID entityId,
        final long targetWallTimeMillis
    ) {
        final Provider p = provider;
        return (p != null && entityId != null && p.isStatusPlaneActive())
            ? p.getEntityStatusAtWallTime(entityId, targetWallTimeMillis)
            : null;
    }

    public static List<UUID> getOnlinePlayerIds() {
        final Provider p = provider;
        return p != null ? p.getOnlinePlayerIds() : List.of();
    }

    public static ServerMetricsSnapshot getServerMetrics() {
        final Provider p = provider;
        return p != null ? p.getServerMetrics() : ServerMetricsSnapshot.INITIAL;
    }

    public static @Nullable TimestampedServerMetrics getServerMetricsAtWallTime(final long targetWallTimeMillis) {
        final Provider p = provider;
        return (p != null && p.isStatusPlaneActive())
            ? p.getServerMetricsAtWallTime(targetWallTimeMillis)
            : null;
    }

    public static void recordRegionTickMetrics(
        final long regionId,
        final String worldId,
        final long durationNanos,
        final int playerCount,
        final int chunkCount
    ) {
        final Provider p = provider;
        if (p != null) {
            p.recordRegionTickMetrics(regionId, worldId, durationNanos, playerCount, chunkCount);
        }
    }

    public static void updateWorldTickableTileEntities(final String worldName, final long regionId, final int count) {
        final Provider p = provider;
        if (p != null) {
            p.updateWorldTickableTileEntities(worldName, regionId, count);
        }
    }

    public static int getWorldTickableTileEntities(final String worldName) {
        final Provider p = provider;
        return p != null ? p.getWorldTickableTileEntities(worldName) : 0;
    }

    public static void updateForceLoadedChunk(final String worldName, final long chunkKey, final boolean forceLoaded) {
        final Provider p = provider;
        if (p != null) {
            p.updateForceLoadedChunk(worldName, chunkKey, forceLoaded);
        }
    }

    public static boolean isChunkForceLoaded(final String worldName, final long chunkKey) {
        final Provider p = provider;
        return p != null && p.isChunkForceLoaded(worldName, chunkKey);
    }

    public static long[] getForceLoadedChunks(final String worldName) {
        final Provider p = provider;
        return p != null ? p.getForceLoadedChunks(worldName) : new long[0];
    }
}
