package dev.leafcraft.goldleaf.scheduler;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import org.jspecify.annotations.Nullable;

/**
 * Region-thread-confined ({@code F-001}) natural mob spawn pacing controller for GoldLeaf:
 *
 * <ol>
 *   <li><b>Traveling-player spawn damping:</b> Suppresses transient mob spawns
 *       ({@link MobCategory#MONSTER}, {@link MobCategory#AMBIENT},
 *       {@link MobCategory#UNDERGROUND_WATER_CREATURE}, {@link MobCategory#WATER_AMBIENT},
 *       and optionally {@link MobCategory#CREATURE}) in chunks whose <em>every</em> nearby
 *       non-spectator player within 128 blocks is sustained fast-traveling (sprint-jump, boat,
 *       horse, elytra). If any stationary, walking, or AFK player is within range, the chunk
 *       keeps 100% vanilla spawning ({@code goldleaf-ADR-008}).</li>
 *   <li><b>MSPT-gated short-term per-region spawn rate limiter:</b> Smooths burst natural spawns
 *       via a rolling 20-tick and per-tick budget strictly when the region's 5-second rolling
 *       MSPT meets or exceeds {@code enterMspt} ({@code 0%} effect on healthy regions).</li>
 * </ol>
 *
 * @governedBy goldleaf-ADR-008, goldleaf-ADR-033, goldleaf-ADR-041
 * @trace F-001, S-004
 */
public final class SpawnPacingController {

    /**
     * Squared horizontal displacement per tick above which movement is treated as a teleport
     * rather than continuous travel ({@code 100} blocks/tick = {@code 2,000} blocks/s).
     */
    public static final double MAX_CONTINUOUS_TICK_STEP_SQ = 100.0D * 100.0D;

    /** EMA smoothing factor per tick (~5-tick / 0.25 s time constant). */
    public static final double SPEED_EMA_ALPHA = 0.20D;

    /** Maximum stored sustained fast-travel tick counter. */
    public static final int MAX_SUSTAINED_TRAVEL_TICKS = 1000;

    /**
     * Horizontal range from chunk center (128 b despawn radius + 8 b chunk half-width) ensuring
     * every player within 128 blocks of any block in the chunk is checked for farm safety.
     */
    private static final double FARM_SAFE_CHECK_RADIUS_SQ = 136.0D * 136.0D;

    /** Rolling spawn-rate budget window length in ticks (1 second at 20 TPS). */
    public static final long RATE_WINDOW_TICKS = 20L;

    private SpawnPacingController() {
    }

    /**
     * Computes the next horizontal speed EMA (blocks/second) from a single tick displacement.
     * Returns {@code prevEma} unchanged when {@code prevX} is non-finite or the displacement
     * exceeds {@link #MAX_CONTINUOUS_TICK_STEP_SQ} (teleport/respawn).
     */
    public static double nextHorizontalSpeedEma(
        final double prevX,
        final double prevZ,
        final double currX,
        final double currZ,
        final double prevEma
    ) {
        if (!Double.isFinite(prevX) || !Double.isFinite(prevZ) || !Double.isFinite(currX) || !Double.isFinite(currZ)) {
            return 0.0D;
        }
        final double dx = currX - prevX;
        final double dz = currZ - prevZ;
        final double distSq = dx * dx + dz * dz;
        if (!Double.isFinite(distSq) || distSq > MAX_CONTINUOUS_TICK_STEP_SQ) {
            // Teleport or respawn: preserve decayed EMA rather than spiking on instantaneous jump.
            return Math.max(0.0D, prevEma * (1.0D - SPEED_EMA_ALPHA));
        }
        final double instantBps = Math.sqrt(distSq) * 20.0D;
        final double safePrev = Double.isFinite(prevEma) && prevEma > 0.0D ? prevEma : 0.0D;
        return safePrev * (1.0D - SPEED_EMA_ALPHA) + instantBps * SPEED_EMA_ALPHA;
    }

    /**
     * Advances the sustained fast-travel tick counter: increments while fast-traveling (or
     * elytra fall-flying) and decays 2x faster when slowing down so stopping at a farm restores
     * vanilla spawning within &lt; 0.5 s.
     */
    public static int nextFastTravelTicks(
        final int prevTicks,
        final double speedBpsEma,
        final boolean fallFlying,
        final double speedThresholdBps
    ) {
        if (fallFlying || (Double.isFinite(speedBpsEma) && speedBpsEma >= speedThresholdBps)) {
            return Math.min(MAX_SUSTAINED_TRAVEL_TICKS, Math.max(0, prevTicks) + 1);
        }
        return Math.max(0, prevTicks - 2);
    }

    /**
     * Returns {@code true} when {@code category} is eligible for traveling-player spawn damping.
     */
    public static boolean isCategoryTravelDampable(final MobCategory category, final boolean dampAnimals) {
        return switch (category) {
            case MONSTER, AMBIENT, UNDERGROUND_WATER_CREATURE, WATER_AMBIENT -> true;
            case CREATURE -> dampAnimals;
            default -> false;
        };
    }

    /**
     * Returns {@code true} if at least one non-spectator player in {@code localPlayers} is currently
     * sustained fast-traveling. When {@code false}, no chunk in the region can have all nearby
     * players fast-traveling, allowing callers to skip per-chunk {@code dx*dx + dz*dz} scans in
     * {@code O(1)} ({@code goldleaf-ADR-041}).
     */
    public static boolean hasAnyFastTravelingPlayer(
        final @Nullable List<ServerPlayer> localPlayers,
        final double speedThresholdBps,
        final int sustainTicks
    ) {
        if (localPlayers == null || localPlayers.isEmpty()) {
            return false;
        }
        for (int i = 0, len = localPlayers.size(); i < len; i++) {
            final ServerPlayer player = localPlayers.get(i);
            if (player != null && !player.isSpectator()
                && player.goldleaf$isFastTraveling(speedThresholdBps, sustainTicks)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure region-pressure gate for traveling-player spawn damping ({@code REQ-GL-PARITY-001},
     * {@code goldleaf-ADR-008}). Returns {@code false} on healthy {@code 20.0 TPS} regions when
     * both rolling MSPT and loaded entity count remain below their enter thresholds, guaranteeing
     * {@code 0%} gameplay deviation under normal load.
     */
    public static boolean isTravelDampingActive(
        final boolean enabled,
        final double enterMspt,
        final int enterEntities,
        final double currentMspt5s,
        final int regionEntityCount
    ) {
        if (!enabled) {
            return false;
        }
        if (Double.isFinite(enterMspt) && enterMspt <= 0.0D) {
            return true;
        }
        if (Double.isFinite(currentMspt5s) && Double.isFinite(enterMspt) && currentMspt5s >= enterMspt) {
            return true;
        }
        return enterEntities > 0 && regionEntityCount >= enterEntities;
    }

    /**
     * Collects the region's currently fast-traveling players once per tick into
     * {@link dev.leafcraft.goldleaf.threading.SpawnRateBudget} so per-chunk checks can reject chunks
     * outside {@code 128} blocks of all fast-travelers in {@code O(fastTravelers)} instead of
     * scanning all {@code inRange} walking players ({@code goldleaf-ADR-041}).
     */
    public static boolean prepareTickFastTravelers(
        final @Nullable RegionizedWorldData worldData,
        final long currentGameTime,
        final @Nullable List<ServerPlayer> localPlayers,
        final double speedThresholdBps,
        final int sustainTicks
    ) {
        if (localPlayers == null || localPlayers.isEmpty()) {
            return false;
        }
        if (worldData != null && worldData.paper$extensions != null) {
            final dev.leafcraft.goldleaf.threading.SpawnRateBudget budget =
                dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(worldData);
            if (budget != null) {
                if (budget.travelDampingGateTick == currentGameTime && !budget.travelDampingActiveThisTick) {
                    return false;
                }
                final java.util.ArrayList<ServerPlayer> ft = budget.tickFastTravelersForUpdate(currentGameTime);
                for (int i = 0, len = localPlayers.size(); i < len; i++) {
                    final ServerPlayer player = localPlayers.get(i);
                    if (player != null && !player.isSpectator()
                        && player.goldleaf$isFastTraveling(speedThresholdBps, sustainTicks)) {
                        ft.add(player);
                    }
                }
                return !ft.isEmpty();
            }
        }
        return hasAnyFastTravelingPlayer(localPlayers, speedThresholdBps, sustainTicks);
    }

    /**
     * Per-chunk, per-tick cached wrapper over {@link #areAllNearbyPlayersFastTraveling} backed by
     * {@link dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals#SPAWN_RATE_BUDGET}.
     */
    public static boolean areAllNearbyPlayersFastTravelingCached(
        final @Nullable RegionizedWorldData worldData,
        final long currentGameTime,
        final int chunkX,
        final int chunkZ,
        final @Nullable ReferenceList<ServerPlayer> inRange,
        final @Nullable List<ServerPlayer> localPlayers,
        final double speedThresholdBps,
        final int sustainTicks
    ) {
        if (worldData != null && worldData.paper$extensions != null) {
            final dev.leafcraft.goldleaf.threading.SpawnRateBudget budget =
                dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(worldData);
            if (budget != null) {
                if (budget.travelDampingGateTick == currentGameTime && !budget.travelDampingActiveThisTick) {
                    return false;
                }
                final long chunkKey = (((long) chunkX) << 32) | (chunkZ & 0xFFFF_FFFFL);
                final byte cached = budget.lookupChunkFastTravel(currentGameTime, chunkKey);
                if (cached != 0) {
                    return cached == 2;
                }
                final java.util.ArrayList<ServerPlayer> ft = budget.tickFastTravelersIfCurrent(currentGameTime);
                if (ft != null) {
                    if (ft.isEmpty()) {
                        budget.storeChunkFastTravel(currentGameTime, chunkKey, false);
                        return false;
                    }
                    final double centerX = (chunkX << 4) + 8.0D;
                    final double centerZ = (chunkZ << 4) + 8.0D;
                    boolean anyFtNearby = false;
                    for (int i = 0, len = ft.size(); i < len; i++) {
                        final ServerPlayer fp = ft.get(i);
                        final double dx = fp.getX() - centerX;
                        final double dz = fp.getZ() - centerZ;
                        if (dx * dx + dz * dz <= FARM_SAFE_CHECK_RADIUS_SQ) {
                            anyFtNearby = true;
                            break;
                        }
                    }
                    if (!anyFtNearby) {
                        budget.storeChunkFastTravel(currentGameTime, chunkKey, false);
                        return false;
                    }
                }
                final boolean res = areAllNearbyPlayersFastTraveling(
                    chunkX, chunkZ, inRange, localPlayers, speedThresholdBps, sustainTicks
                );
                budget.storeChunkFastTravel(currentGameTime, chunkKey, res);
                return res;
            }
        }
        return areAllNearbyPlayersFastTraveling(
            chunkX, chunkZ, inRange, localPlayers, speedThresholdBps, sustainTicks
        );
    }

    /**
     * Evaluates whether every non-spectator player within 128 blocks of chunk {@code (chunkX, chunkZ)}
     * is currently sustained fast-traveling. Returns {@code false} if any stationary, walking, or
     * AFK player is nearby (preserving 100% vanilla farm parity) or if no players are in range.
     */
    public static boolean areAllNearbyPlayersFastTraveling(
        final int chunkX,
        final int chunkZ,
        final @Nullable ReferenceList<ServerPlayer> inRange,
        final @Nullable List<ServerPlayer> localPlayers,
        final double speedThresholdBps,
        final int sustainTicks
    ) {
        final double centerX = (chunkX << 4) + 8.0D;
        final double centerZ = (chunkZ << 4) + 8.0D;
        boolean foundNearby = false;

        if (inRange != null && inRange.size() > 0) {
            final ServerPlayer[] raw = inRange.getRawDataUnchecked();
            for (int i = 0, len = inRange.size(); i < len; i++) {
                final ServerPlayer player = raw[i];
                if (player == null || player.isSpectator()) {
                    continue;
                }
                final double dx = player.getX() - centerX;
                final double dz = player.getZ() - centerZ;
                if (dx * dx + dz * dz <= FARM_SAFE_CHECK_RADIUS_SQ) {
                    foundNearby = true;
                    if (!player.goldleaf$isFastTraveling(speedThresholdBps, sustainTicks)) {
                        return false;
                    }
                }
            }
            return foundNearby;
        }

        if (localPlayers != null) {
            for (int i = 0, len = localPlayers.size(); i < len; i++) {
                final ServerPlayer player = localPlayers.get(i);
                if (player == null || player.isSpectator()) {
                    continue;
                }
                final double dx = player.getX() - centerX;
                final double dz = player.getZ() - centerZ;
                if (dx * dx + dz * dz <= FARM_SAFE_CHECK_RADIUS_SQ) {
                    foundNearby = true;
                    if (!player.goldleaf$isFastTraveling(speedThresholdBps, sustainTicks)) {
                        return false;
                    }
                }
            }
        }
        return foundNearby;
    }

    /**
     * Pure short-term spawn-rate budget computation for deterministic unit testing and live ticks.
     * Returns {@link Integer#MAX_VALUE} when disabled or when {@code currentMspt5s < enterMspt}.
     */
    public static int computeRemainingTickBudget(
        final boolean enabled,
        final double enterMspt,
        final int maxPerTick,
        final int maxPerSecond,
        final double currentMspt5s,
        final int spawnedInWindow,
        final int spawnedThisTick
    ) {
        if (!enabled || !Double.isFinite(currentMspt5s) || currentMspt5s < enterMspt) {
            return Integer.MAX_VALUE;
        }
        final int remTick = Math.max(0, maxPerTick - Math.max(0, spawnedThisTick));
        final int remWindow = Math.max(0, maxPerSecond - Math.max(0, spawnedInWindow));
        return Math.min(remTick, remWindow);
    }

    /**
     * Begins natural-spawning rate accounting for the current region tick and returns the
     * remaining natural-spawn budget for this tick ({@link Integer#MAX_VALUE} when unthrottled).
     */
    @SuppressWarnings("java:S2583") // getLocalEntities() is @NullMarked but guarded for mock/partial RegionizedWorldData
    public static int beginRegionSpawnTick(
        final RegionizedWorldData worldData,
        final long currentGameTime,
        final GoldLeafConfig.Entities cfg
    ) {
        final dev.leafcraft.goldleaf.threading.SpawnRateBudget budget =
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(worldData);
        budget.spawnedThisTick = 0;
        final double mspt = TickRegionScheduler.getCurrentRegionRollingMspt5s();
        budget.travelDampingGateTick = currentGameTime;
        budget.travelDampingActiveThisTick = isTravelDampingActive(
            cfg.travelSpawnDampingEnabled,
            cfg.travelSpawnDampingEnterMspt,
            cfg.travelSpawnDampingEnterEntities,
            mspt,
            worldData.getLocalEntities() != null ? worldData.getEntityCount() : 0
        );
        if (!cfg.regionSpawnRateLimitEnabled) {
            return Integer.MAX_VALUE;
        }
        if (budget.windowTick == Long.MIN_VALUE
            || currentGameTime < budget.windowTick
            || (currentGameTime - budget.windowTick) >= RATE_WINDOW_TICKS) {
            budget.windowTick = currentGameTime;
            budget.spawnedInWindow = 0;
        }
        return computeRemainingTickBudget(
            true,
            cfg.regionSpawnRateLimitEnterMspt,
            cfg.regionSpawnRateLimitMaxPerTick,
            cfg.regionSpawnRateLimitMaxPerSecond,
            mspt,
            budget.spawnedInWindow,
            0
        );
    }

    /**
     * Records {@code spawnedCount} committed natural spawns against the current region's rolling
     * budget and returns the updated remaining budget for this tick.
     */
    public static int recordRegionNaturalSpawns(
        final RegionizedWorldData worldData,
        final int previousBudget,
        final int spawnedCount
    ) {
        if (spawnedCount <= 0) {
            return previousBudget;
        }
        final dev.leafcraft.goldleaf.threading.SpawnRateBudget budget =
            dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.SPAWN_RATE_BUDGET.get(worldData);
        budget.spawnedThisTick += spawnedCount;
        budget.spawnedInWindow += spawnedCount;
        if (previousBudget == Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return Math.max(0, previousBudget - spawnedCount);
    }
}
