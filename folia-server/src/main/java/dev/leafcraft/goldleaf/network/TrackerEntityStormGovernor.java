package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;

/**
 * Auto pressure-gated per-region entity-storm tracker governor ({@code goldleaf-ADR-009},
 * {@code goldleaf-ADR-012}, {@code goldleaf-ADR-051}).
 *
 * <p>Remains completely transparent ({@code O(1)} bypass) whenever a region's total tracked
 * entities or per-chunk non-player entity counts stay at or below the configured storm threshold
 * (default {@code 256}). Above threshold, assigns strict priority tiers
 * ({@code ServerPlayer > Combat/Projectile > Mob > Cosmetic Item/Orb/EmptyVehicle}), paces
 * Tier-3 {@code addPairing} spawns per viewer per tick, and linearly clamps Tier-3 tracking
 * range toward a configurable floor (default {@code 16} blocks) so dupe storms cannot exhaust
 * Netty direct memory or disconnect joining players.</p>
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} ({@code F-001}). Holds no
 * entity or player object references across ticks ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-009, goldleaf-ADR-012, goldleaf-ADR-051, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class TrackerEntityStormGovernor {

    public static final byte TIER_PLAYER = 0;
    public static final byte TIER_COMBAT = 1;
    public static final byte TIER_MOB = 2;
    public static final byte TIER_COSMETIC = 3;

    private static final int FULL_CLAMP_DENSITY = 2048;

    private final Long2IntOpenHashMap chunkNonPlayerCounts = new Long2IntOpenHashMap(64);
    private final Int2IntOpenHashMap viewerCosmeticSpawns = new Int2IntOpenHashMap(64);

    private long activeTickId = Long.MIN_VALUE;
    private long lastCountTickId = Long.MIN_VALUE;
    private int lastCountedTotal = -1;
    private boolean anyStormChunkThisTick;
    private int stormThreshold = 256;
    private int spawnBudgetPerViewer = 64;
    private int minCosmeticRange = 16;
    private int exhaustedViewerCount;
    private @org.jspecify.annotations.Nullable DormantTrackerPark activePark;

    // Telemetry counters
    private long totalDeferredSpawns;
    private long totalRangeClamps;

    public TrackerEntityStormGovernor() {
        this.chunkNonPlayerCounts.defaultReturnValue(0);
        this.viewerCosmeticSpawns.defaultReturnValue(0);
    }

    /**
     * Begins a tracker tick using current {@link GoldLeafConfig} bounds. Zero-cost when
     * {@code trackerEntityCount <= threshold} or {@code threshold <= 0}.
     */
    public void beginTick(final long tickId, final Entity[] trackerEntitiesRaw, final int trackerEntityCount) {
        this.beginTick(tickId, trackerEntitiesRaw, trackerEntityCount, null);
    }

    public void beginTick(
        final long tickId,
        final Entity[] trackerEntitiesRaw,
        final int trackerEntityCount,
        final @org.jspecify.annotations.Nullable DormantTrackerPark park
    ) {
        this.activePark = park;
        final GoldLeafConfig.Network net = GoldLeafConfig.get().network;
        this.beginTickWithConfig(
            tickId,
            trackerEntitiesRaw,
            trackerEntityCount,
            net.trackerEntityStormThreshold,
            net.trackerEntityStormSpawnBudgetPerViewer,
            net.trackerEntityStormMinItemRange
        );
    }

    /**
     * Deterministic config-parameterized entry point for unit testing and production ticks.
     */
    public void beginTickWithConfig(
        final long tickId,
        final Entity[] trackerEntitiesRaw,
        final int trackerEntityCount,
        final int threshold,
        final int spawnBudget,
        final int minItemRange
    ) {
        this.activeTickId = tickId;
        this.stormThreshold = threshold;
        this.spawnBudgetPerViewer = Math.max(1, spawnBudget);
        this.minCosmeticRange = Math.max(4, minItemRange);

        final int parkedTotal = this.activePark != null ? this.activePark.totalParkedCount() : 0;
        final int effectiveTotal = trackerEntityCount + parkedTotal;
        if (threshold <= 0 || effectiveTotal <= threshold) {
            this.anyStormChunkThisTick = false;
            this.lastCountTickId = Long.MIN_VALUE;
            this.lastCountedTotal = effectiveTotal;
            if (!this.chunkNonPlayerCounts.isEmpty()) {
                this.chunkNonPlayerCounts.clear();
            }
            if (!this.viewerCosmeticSpawns.isEmpty()) {
                this.viewerCosmeticSpawns.clear();
            }
            return;
        }

        if (!this.viewerCosmeticSpawns.isEmpty()) {
            this.viewerCosmeticSpawns.clear();
        }
        this.exhaustedViewerCount = 0;
        // Amortize O(E) per-chunk recount across 20 ticks while entity count drift is <= 3%
        final int driftTolerance = Math.max(64, this.lastCountedTotal >> 5);
        if (this.lastCountTickId != Long.MIN_VALUE
            && Math.abs(effectiveTotal - this.lastCountedTotal) <= driftTolerance
            && (tickId - this.lastCountTickId) >= 0L
            && (tickId - this.lastCountTickId) < 20L) {
            return;
        }

        this.anyStormChunkThisTick = parkedTotal > threshold;
        this.lastCountTickId = tickId;
        this.lastCountedTotal = effectiveTotal;
        this.chunkNonPlayerCounts.clear();
        for (int i = 0; i < trackerEntityCount; i++) {
            final Entity e = trackerEntitiesRaw[i];
            if (e == null || e instanceof ServerPlayer) {
                continue;
            }
            final long ck = e.chunkPosition().pack();
            final int next = this.chunkNonPlayerCounts.addTo(ck, 1) + 1;
            if (!this.anyStormChunkThisTick) {
                final int parkedInChunk = this.activePark != null ? this.activePark.parkedCountInChunk(ck) : 0;
                if (next + parkedInChunk > threshold) {
                    this.anyStormChunkThisTick = true;
                }
            }
        }
    }

    /** Returns {@code true} if at least one chunk in the region exceeded the storm threshold this tick. */
    public boolean hasAnyStormChunk() {
        return this.anyStormChunkThisTick;
    }

    /** Returns the non-player tracked entity count in chunk {@code chunkKey} for the current tick. */
    public int chunkNonPlayerCount(final long chunkKey) {
        if (!this.anyStormChunkThisTick) {
            return 0;
        }
        final int parked = this.activePark != null ? this.activePark.parkedCountInChunk(chunkKey) : 0;
        return this.chunkNonPlayerCounts.get(chunkKey) + parked;
    }

    /** Returns the configured chunk non-player storm threshold ({@code <= 0} when disabled). */
    public int stormThreshold() {
        return this.stormThreshold;
    }

    /** Returns {@code true} if {@code nonPlayerEntitiesInChunk} exceeds the active storm threshold. */
    public boolean isStormActive(final int nonPlayerEntitiesInChunk) {
        return this.stormThreshold > 0 && nonPlayerEntitiesInChunk > this.stormThreshold;
    }

    /**
     * Classifies {@code entity} into priority tiers:
     * {@code 0 = ServerPlayer}, {@code 1 = Combat/Projectile/TNT}, {@code 2 = Mob},
     * {@code 3 = ItemEntity/ExperienceOrb/unmounted Boat or Minecart}.
     */
    public byte priorityTier(final Entity entity) {
        if (entity instanceof ServerPlayer) {
            return TIER_PLAYER;
        }
        if (entity instanceof Projectile
            || entity instanceof PrimedTnt
            || entity instanceof AreaEffectCloud
            || entity instanceof EndCrystal
            || entity instanceof LightningBolt
            || entity instanceof FallingBlockEntity) {
            return TIER_COMBAT;
        }
        if (entity instanceof Mob) {
            return TIER_MOB;
        }
        if (entity instanceof ItemEntity || entity instanceof ExperienceOrb) {
            return TIER_COSMETIC;
        }
        if (entity instanceof AbstractBoat || entity instanceof AbstractMinecart) {
            if (!entity.isVehicle()) {
                return TIER_COSMETIC;
            }
            final java.util.List<Entity> passengers = entity.getPassengers();
            for (int i = 0, n = passengers.size(); i < n; i++) {
                if (passengers.get(i) instanceof net.minecraft.world.entity.LivingEntity) {
                    return TIER_MOB;
                }
            }
            return TIER_COSMETIC;
        }
        return TIER_MOB;
    }

    /**
     * Consumes one per-viewer per-tick {@code addPairing} spawn token for {@code tier}.
     * Players, combat entities, and mobs always succeed immediately; cosmetic entities are paced
     * strictly during active chunk entity storms.
     */
    public boolean tryConsumeSpawnBudget(final int viewerEntityId, final byte tier, final long tickId) {
        if (tier < TIER_COSMETIC || !this.anyStormChunkThisTick) {
            return true;
        }
        if (tickId != this.activeTickId) {
            this.viewerCosmeticSpawns.clear();
            this.exhaustedViewerCount = 0;
            this.activeTickId = tickId;
        }
        final int used = this.viewerCosmeticSpawns.get(viewerEntityId);
        if (used >= this.spawnBudgetPerViewer) {
            this.totalDeferredSpawns++;
            return false;
        }
        final int nextUsed = used + 1;
        this.viewerCosmeticSpawns.put(viewerEntityId, nextUsed);
        if (nextUsed >= this.spawnBudgetPerViewer) {
            this.exhaustedViewerCount++;
        }
        return true;
    }

    /**
     * Returns {@code true} when every local player in the region has already exhausted their
     * per-tick cosmetic spawn budget during an active storm ({@code O(1)} check).
     */
    public boolean areAllViewersBudgetExhausted(final int localPlayerCount) {
        return this.anyStormChunkThisTick && localPlayerCount > 0 && this.exhaustedViewerCount >= localPlayerCount;
    }

    /** Convenience overload taking a {@link ServerPlayer} viewer. */
    public boolean tryConsumeSpawnBudget(final ServerPlayer viewer, final byte tier, final long tickId) {
        return this.tryConsumeSpawnBudget(viewer.getId(), tier, tickId);
    }

    /**
     * Computes effective tracking range for {@code entity}. Below storm threshold or for non-Tier-3
     * entities, returns {@code baseRange} unmodified. During an entity storm, smoothly clamps Tier-3
     * tracking range from {@code baseRange} down to {@code minCosmeticRange} as chunk density scales
     * from {@code stormThreshold} to {@code 2048}.
     */
    public int effectiveTrackingRange(
        final Entity entity,
        final int baseRange,
        final int nonPlayerEntitiesInChunk
    ) {
        return this.effectiveTrackingRangeForTier(this.priorityTier(entity), baseRange, nonPlayerEntitiesInChunk);
    }

    /** Primitive tier overload for hot loops and zero-mock unit tests. */
    public int effectiveTrackingRangeForTier(
        final byte tier,
        final int baseRange,
        final int nonPlayerEntitiesInChunk
    ) {
        if (tier < TIER_COSMETIC || !this.isStormActive(nonPlayerEntitiesInChunk) || baseRange <= this.minCosmeticRange) {
            return baseRange;
        }
        final int excess = nonPlayerEntitiesInChunk - this.stormThreshold;
        final int span = Math.max(1, FULL_CLAMP_DENSITY - this.stormThreshold);
        final double ratio = Math.min(1.0D, (double) excess / (double) span);
        final int clamped = (int) Math.round(baseRange - ratio * (baseRange - this.minCosmeticRange));
        this.totalRangeClamps++;
        return Math.max(this.minCosmeticRange, Math.min(baseRange, clamped));
    }

    public long totalDeferredSpawns() {
        return this.totalDeferredSpawns;
    }

    public long totalRangeClamps() {
        return this.totalRangeClamps;
    }

    /** Clears all tick state on region merge/split/reset ({@code S-002}). */
    public void reset() {
        this.chunkNonPlayerCounts.clear();
        this.viewerCosmeticSpawns.clear();
        this.exhaustedViewerCount = 0;
        this.anyStormChunkThisTick = false;
        this.activeTickId = Long.MIN_VALUE;
        this.lastCountTickId = Long.MIN_VALUE;
        this.lastCountedTotal = -1;
        this.activePark = null;
    }
}
