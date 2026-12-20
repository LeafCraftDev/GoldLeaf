package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.spigotmc.SpigotWorldConfig;

/**
 * Tracking-range-aware, heap-pressure-gated policy for outer-ring lazy entity hydration and
 * entity-chunk refreeze ({@code REQ-GL-PARITY-001}, {@code goldleaf-ADR-005},
 * {@code goldleaf-ADR-008}, {@code goldleaf-ADR-014}).
 *
 * <p>When {@code view-distance > simulation-distance}, chunks between simulation distance and
 * entity tracking range remain visible to players even though their status is {@code FULL} rather
 * than {@code ENTITY_TICKING}. Under healthy JVM heap occupancy, this policy keeps entities in
 * those tracking-ring chunks hydrated and suppresses refreeze so entities never vanish or fail to
 * appear inside tracking range. Deferral and refreeze inside the tracking ring engage only under
 * heap pressure ({@code occupancy >= storage.lcaCompactHeapPressureRatio}), while chunks strictly
 * beyond maximum player entity tracking range continue to defer/refreeze normally.</p>
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-008, goldleaf-ADR-014, goldleaf-ADR-038
 * @trace REQ-GL-PARITY-001, F-001, S-005
 */
public final class LazyEntityHydrationPolicy {

    private LazyEntityHydrationPolicy() {
    }

    /**
     * Pure decision contract for both lazy entity hydration deferral and outer-ring refreeze.
     *
     * @param featureEnabled       whether the config toggle is enabled
     * @param withinTrackingRange  whether any viewing player is within max entity tracking range
     * @param currentHeapOccupancy live JVM heap occupancy ratio in {@code [0.0, 1.0]}
     * @param heapPressureRatio    configured heap pressure threshold (clamped to {@code [0.10, 0.95]})
     * @return {@code true} when deferral / refreeze is allowed
     */
    public static boolean shouldDeferOuterRingEntityHydration(
        final boolean featureEnabled,
        final boolean withinTrackingRange,
        final double currentHeapOccupancy,
        final double heapPressureRatio
    ) {
        if (!featureEnabled) {
            return false;
        }
        if (!withinTrackingRange) {
            return true;
        }
        final double clampedThreshold = Math.max(0.10D, Math.min(0.95D, heapPressureRatio));
        return Double.isFinite(currentHeapOccupancy) && currentHeapOccupancy >= clampedThreshold;
    }

    /**
     * Computes the maximum entity tracking radius in chunks from Spigot per-category tracking ranges,
     * capped to {@code serverViewDistance} when positive.
     */
    public static int computeMaxTrackingRangeChunks(
        final int playerTrackingRange,
        final int monsterTrackingRange,
        final int animalTrackingRange,
        final int miscTrackingRange,
        final int displayTrackingRange,
        final int otherTrackingRange,
        final int serverViewDistance
    ) {
        final int maxBlocks = Math.max(
            Math.max(playerTrackingRange, monsterTrackingRange),
            Math.max(
                Math.max(animalTrackingRange, miscTrackingRange),
                Math.max(displayTrackingRange, otherTrackingRange)
            )
        );
        if (maxBlocks <= 0) {
            return 0;
        }
        final int chunks = (maxBlocks + 15) >> 4;
        return serverViewDistance > 0 ? Math.min(chunks, serverViewDistance) : chunks;
    }

    public static double currentHeapOccupancy() {
        final Runtime rt = Runtime.getRuntime();
        final long maxMem = Math.max(1L, rt.maxMemory());
        final long usedMem = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        return (double) usedMem / (double) maxMem;
    }

    public static boolean isHeapUnderPressure(final GoldLeafConfig.@Nullable Storage storage) {
        final double ratio = storage != null ? storage.lcaCompactHeapPressureRatio : 0.70D;
        final double clampedThreshold = Math.max(0.10D, Math.min(0.95D, ratio));
        final double occupancy = currentHeapOccupancy();
        return Double.isFinite(occupancy) && occupancy >= clampedThreshold;
    }

    public static int maxTrackingRangeChunks(final @Nullable ServerLevel world) {
        if (world == null) {
            return 0;
        }
        final SpigotWorldConfig sc = world.spigotConfig;
        if (sc == null) {
            return 0;
        }
        final int serverViewDistance = (world.getChunkSource() != null && world.getChunkSource().chunkMap != null)
            ? world.getChunkSource().chunkMap.serverViewDistance
            : 0;
        return computeMaxTrackingRangeChunks(
            sc.playerTrackingRange,
            sc.monsterTrackingRange,
            sc.animalTrackingRange,
            sc.miscTrackingRange,
            sc.displayTrackingRange,
            sc.otherTrackingRange,
            serverViewDistance
        );
    }

    /**
     * Region-thread-confined ({@code F-001}) check returning {@code true} if any player currently
     * viewing chunk {@code (chunkX, chunkZ)} lies within {@code maxTrackingChunks} (Chebyshev).
     */
    @SuppressWarnings("java:S2583") // getCurrentWorldData()/getNearbyPlayers() are @NullMarked but may be null off-region
    public static boolean isWithinAnyPlayerTrackingRange(
        final @Nullable ServerLevel world,
        final int chunkX,
        final int chunkZ,
        final int maxTrackingChunks
    ) {
        if (world == null || maxTrackingChunks <= 0) {
            return false;
        }
        final RegionizedWorldData worldData = world.getCurrentWorldData();
        if (worldData == null) {
            return false;
        }
        final NearbyPlayers nearbyPlayers = worldData.getNearbyPlayers();
        if (nearbyPlayers == null) {
            return false;
        }
        final ReferenceList<ServerPlayer> viewers =
            nearbyPlayers.getPlayersByChunk(chunkX, chunkZ, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        if (viewers == null || viewers.size() == 0) {
            return false;
        }
        final ServerPlayer[] raw = viewers.getRawDataUnchecked();
        for (int i = 0, len = viewers.size(); i < len; i++) {
            final ServerPlayer player = raw[i];
            if (player == null) {
                continue;
            }
            final ChunkPos pos = player.chunkPosition();
            if (Math.max(Math.abs(pos.x() - chunkX), Math.abs(pos.z() - chunkZ)) <= maxTrackingChunks) {
                return true;
            }
        }
        return false;
    }

    public static boolean shouldDeferHydration(
        final @Nullable ServerLevel world,
        final int chunkX,
        final int chunkZ,
        final GoldLeafConfig.@Nullable Storage storage
    ) {
        if (storage == null || !storage.lazyEntityHydration) {
            return false;
        }
        final int maxTrackingChunks = maxTrackingRangeChunks(world);
        final boolean withinTracking = maxTrackingChunks > 0
            && isWithinAnyPlayerTrackingRange(world, chunkX, chunkZ, maxTrackingChunks);
        return shouldDeferOuterRingEntityHydration(
            true,
            withinTracking,
            currentHeapOccupancy(),
            storage.lcaCompactHeapPressureRatio
        );
    }

    public static boolean shouldRefreezeEntities(
        final @Nullable ServerLevel world,
        final int chunkX,
        final int chunkZ,
        final GoldLeafConfig.@Nullable Storage storage
    ) {
        if (storage == null || !storage.lazyEntityHydration || !storage.lazyEntityRefreeze) {
            return false;
        }
        final int maxTrackingChunks = maxTrackingRangeChunks(world);
        final boolean withinTracking = maxTrackingChunks > 0
            && isWithinAnyPlayerTrackingRange(world, chunkX, chunkZ, maxTrackingChunks);
        return shouldDeferOuterRingEntityHydration(
            true,
            withinTracking,
            currentHeapOccupancy(),
            storage.lcaCompactHeapPressureRatio
        );
    }
}
