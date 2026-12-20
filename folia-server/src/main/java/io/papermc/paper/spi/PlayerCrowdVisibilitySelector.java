package io.papermc.paper.spi;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import org.jspecify.annotations.Nullable;

/**
 * Pure Layer 1 stateless, zero-allocation $K$-nearest player crowd visibility selector
 * ({@code goldleaf-ADR-009}, {@code goldleaf-ADR-038}, {@code goldleaf-ADR-051}).
 *
 * <p>Operates strictly on {@link TrackerChunkViewerCache}'s tick-scoped spatial cell grid and
 * writes into caller-owned {@code inRangeBits} dense bitsets, bounding {@code seenBy} per player
 * from {@code O(N)} to {@code O(K)} under Tier 2/3 overload while preserving hard-floor melee
 * ({@code <= 12} blocks), active combat, vehicle/passenger, and spectator/camera visibility
 * ({@code S-001}, {@code S-002}, {@code F-001}, {@code GL-PATCH-001}).</p>
 *
 * @governedBy goldleaf-ADR-009, goldleaf-ADR-038, goldleaf-ADR-051
 * @trace REQ-GL-PARITY-001, S-001, S-002, S-003, F-001
 */
public final class PlayerCrowdVisibilitySelector {

    /** Hard-floor melee visibility radius squared ({@code 12^2 = 144} blocks²). */
    public static final double MELEE_PIN_RADIUS_SQ = 144.0d;

    /** Hard-floor active-hurt visibility radius squared ({@code 24^2 = 576} blocks²). */
    public static final double COMBAT_HURT_PIN_RADIUS_SQ = 576.0d;

    /** Combat-pin retention window in ticks ({@code 4} seconds). */
    public static final int COMBAT_RECENT_TICKS = 80;

    /** Staggered rebalance interval in ticks ({@code 2 Hz}, phase-offset by entity ID). */
    public static final int REBALANCE_INTERVAL_TICKS = 10;

    /** Equal-area radial distance-squared bucket count (stack-allocated, zero heap allocs). */
    public static final int NUM_BUCKETS = 16;

    private static final double PIN_SCAN_RADIUS = 24.0d;

    private PlayerCrowdVisibilitySelector() {
    }

    /**
     * Determines whether a full radial-bucket rebalance should execute on this tick versus the
     * {@code O(K)} retention fast path.
     *
     * @param hasSeenBits whether the entity already has a dense {@code seenBy} bitset
     * @param seenCount   current tracked viewer count
     * @param targetCap   target crowd cap {@code K}
     * @param keepCap     hysteresis retention cap {@code K_keep}
     * @param gameTime    world game time in ticks
     * @param entityId    stable entity identifier used to phase-offset rebalance ticks
     * @return {@code true} if a full radial rebalance should run on this tick
     */
    public static boolean shouldRebalance(
        final boolean hasSeenBits,
        final int seenCount,
        final int targetCap,
        final int keepCap,
        final long gameTime,
        final int entityId
    ) {
        return !hasSeenBits
            || seenCount > keepCap
            || seenCount < (targetCap >>> 1)
            || Math.floorMod(gameTime + (long) entityId, (long) REBALANCE_INTERVAL_TICKS) == 0L;
    }

    /**
     * Maps horizontal squared distance into an equal-area radial bucket in
     * {@code [0, NUM_BUCKETS - 1]} with zero {@code Math.sqrt} calls.
     *
     * @param distSq     horizontal squared distance in blocks²
     * @param maxRangeSq maximum effective tracking range squared in blocks²
     * @return bucket index in {@code [0, NUM_BUCKETS - 1]}
     */
    public static int bucketForDistSq(final double distSq, final double maxRangeSq) {
        if (distSq <= MELEE_PIN_RADIUS_SQ || maxRangeSq <= MELEE_PIN_RADIUS_SQ) {
            return 0;
        }
        final double span = maxRangeSq - MELEE_PIN_RADIUS_SQ;
        final int idx = 1 + (int) (((distSq - MELEE_PIN_RADIUS_SQ) * (double) (NUM_BUCKETS - 1)) / span);
        if (idx < 1) {
            return 1;
        }
        return Math.min(NUM_BUCKETS - 1, idx);
    }

    /**
     * Populates {@code inRangeBits} for a {@link ServerPlayer} using the pressure-gated
     * {@code K}-nearest selector with hard-floor melee/combat/vehicle pins and retention
     * hysteresis.
     *
     * @param chunkMap       owning level chunk map for chunk-tracked probes
     * @param entity         tracked player whose audience is being selected
     * @param entityChunkX   tracked player's chunk X coordinate
     * @param entityChunkZ   tracked player's chunk Z coordinate
     * @param ex             tracked player's X coordinate
     * @param ey             tracked player's Y coordinate
     * @param ez             tracked player's Z coordinate
     * @param effectiveRange effective tracking range in blocks
     * @param rangeYSq       vertical tracking range squared, or negative if disabled
     * @param viewerCache    tick-scoped spatial viewer cache for the owning region
     * @param seenBits       existing dense {@code seenBy} bitset (may be {@code null})
     * @param seenCount      current {@code seenBy} size
     * @param targetCap      target visible viewer cap {@code K}
     * @param keepCap        hysteresis retention cap {@code K_keep}
     * @param gameTime       current world tick
     * @param bitsetOnly     whether to fail-closed on uncached chunk probes ({@code true} on parallel workers)
     * @param inRangeBits    caller-owned zeroed output bitset of length {@code >= eligibleSlotWords}
     * @return {@code true} if selection succeeded, or {@code false} when {@code bitsetOnly} needs
     *         serial fallback
     */
    public static boolean selectPlayerCrowdInRangeBits(
        final ChunkMap chunkMap,
        final ServerPlayer entity,
        final int entityChunkX,
        final int entityChunkZ,
        final double ex,
        final double ey,
        final double ez,
        final int effectiveRange,
        final double rangeYSq,
        final TrackerChunkViewerCache viewerCache,
        final long @Nullable [] seenBits,
        final int seenCount,
        final int targetCap,
        final int keepCap,
        final long gameTime,
        final boolean bitsetOnly,
        final long[] inRangeBits
    ) {
        final int safeTarget = Math.max(1, targetCap);
        final int safeKeep = Math.max(safeTarget, keepCap);
        final boolean doRebalance = shouldRebalance(
            seenBits != null, seenCount, safeTarget, safeKeep, gameTime, entity.getId()
        );
        if (!doRebalance) {
            return runRetentionFastPath(
                chunkMap, entity, entityChunkX, entityChunkZ, ex, ey, ez,
                effectiveRange, rangeYSq, viewerCache, seenBits, bitsetOnly, inRangeBits
            );
        }
        return runRadialBucketRebalance(
            chunkMap, entity, entityChunkX, entityChunkZ, ex, ey, ez,
            effectiveRange, rangeYSq, viewerCache, seenBits, safeTarget, safeKeep, bitsetOnly, inRangeBits
        );
    }

    private static boolean runRetentionFastPath(
        final ChunkMap chunkMap,
        final ServerPlayer entity,
        final int entityChunkX,
        final int entityChunkZ,
        final double ex,
        final double ey,
        final double ez,
        final int effectiveRange,
        final double rangeYSq,
        final TrackerChunkViewerCache viewerCache,
        final long[] seenBits,
        final boolean bitsetOnly,
        final long[] inRangeBits
    ) {
        final int eligWords = viewerCache.eligibleSlotWords();
        final long[] eligBits = viewerCache.eligibleSlotBits();
        final @Nullable ServerPlayer[] pBySlot = viewerCache.playerBySlot();
        final double[] pxBySlot = viewerCache.playerXBySlot();
        final double[] pyBySlot = viewerCache.playerYBySlot();
        final double[] pzBySlot = viewerCache.playerZBySlot();
        final int[] pvdBySlot = viewerCache.playerVdBySlot();
        final int seenLen = Math.min(eligWords, seenBits.length);

        // 1. O(K_keep): retain currently-tracked viewers still within range and chunk-tracked.
        for (int w = 0; w < seenLen; ++w) {
            long bits = seenBits[w] & eligBits[w];
            if (bits == 0L) {
                continue;
            }
            final int base = w << 6;
            while (bits != 0L) {
                final int slot = base + Long.numberOfTrailingZeros(bits);
                bits &= bits - 1L;
                final ServerPlayer viewer = pBySlot[slot];
                if (viewer == null || viewer == entity) {
                    continue;
                }
                final double dx = pxBySlot[slot] - ex;
                final double dz = pzBySlot[slot] - ez;
                final double vis = Math.min(effectiveRange, pvdBySlot[slot]);
                if ((dx * dx + dz * dz) > (vis * vis)) {
                    continue;
                }
                if (rangeYSq >= 0.0d) {
                    final double dy = pyBySlot[slot] - ey;
                    if ((dy * dy) > rangeYSq) {
                        continue;
                    }
                }
                final int tracked = probeChunkTracked(chunkMap, viewer, entityChunkX, entityChunkZ, bitsetOnly);
                if (tracked < 0) {
                    return false;
                }
                if (tracked != 0) {
                    inRangeBits[slot >>> 6] |= (1L << slot);
                }
            }
        }

        // 2. Immediately admit any new hard-floor melee/hurt/vehicle pins in nearby cells (<= 24b).
        final double pinScan = Math.min((double) effectiveRange, PIN_SCAN_RADIUS);
        final int cMinX = Math.max(
            viewerCache.spatialMinCellX(),
            Math.floorDiv((int) Math.floor(ex - pinScan), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        final int cMaxX = Math.min(
            viewerCache.spatialMaxCellX(),
            Math.floorDiv((int) Math.floor(ex + pinScan), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        final int cMinZ = Math.max(
            viewerCache.spatialMinCellZ(),
            Math.floorDiv((int) Math.floor(ez - pinScan), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        final int cMaxZ = Math.min(
            viewerCache.spatialMaxCellZ(),
            Math.floorDiv((int) Math.floor(ez + pinScan), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        if (cMinX <= cMaxX && cMinZ <= cMaxZ) {
            final int gridMinX = viewerCache.spatialMinCellX();
            final int gridMinZ = viewerCache.spatialMinCellZ();
            final int gridW = viewerCache.spatialGridW();
            final int[] offsets = viewerCache.spatialCellOffsets();
            final int[] gSlots = viewerCache.gridSlots();
            final double[] gX = viewerCache.gridX();
            final double[] gY = viewerCache.gridY();
            final double[] gZ = viewerCache.gridZ();
            final int[] gVd = viewerCache.gridVdBlocks();
            final @Nullable ServerPlayer[] gPlayers = viewerCache.gridPlayers();
            for (int cz = cMinZ; cz <= cMaxZ; ++cz) {
                final int rowBase = (cz - gridMinZ) * gridW;
                for (int cx = cMinX; cx <= cMaxX; ++cx) {
                    final int cellIdx = rowBase + (cx - gridMinX);
                    final int start = offsets[cellIdx];
                    final int end = offsets[cellIdx + 1];
                    for (int k = start; k < end; ++k) {
                        final ServerPlayer viewer = gPlayers[k];
                        if (viewer == null || viewer == entity) {
                            continue;
                        }
                        final int slot = gSlots[k];
                        if ((inRangeBits[slot >>> 6] & (1L << slot)) != 0L) {
                            continue;
                        }
                        final double dx = gX[k] - ex;
                        final double dz = gZ[k] - ez;
                        final double distSq = dx * dx + dz * dz;
                        final double vis = Math.min(effectiveRange, gVd[k]);
                        if (distSq > (vis * vis) || !isHardFloorPinned(entity, viewer, distSq)) {
                            continue;
                        }
                        if (rangeYSq >= 0.0d) {
                            final double dy = gY[k] - ey;
                            if ((dy * dy) > rangeYSq) {
                                continue;
                            }
                        }
                        final int tracked = probeChunkTracked(chunkMap, viewer, entityChunkX, entityChunkZ, bitsetOnly);
                        if (tracked < 0) {
                            return false;
                        }
                        if (tracked != 0) {
                            inRangeBits[slot >>> 6] |= (1L << slot);
                        }
                    }
                }
            }
        }

        // 3. O(1) ranged combat partner check (e.g. bow hit from > 24b).
        return admitDirectCombatPartners(
            chunkMap, entity, entityChunkX, entityChunkZ, ex, ey, ez,
            effectiveRange, rangeYSq, viewerCache, bitsetOnly, inRangeBits
        );
    }

    private static boolean runRadialBucketRebalance(
        final ChunkMap chunkMap,
        final ServerPlayer entity,
        final int entityChunkX,
        final int entityChunkZ,
        final double ex,
        final double ey,
        final double ez,
        final int effectiveRange,
        final double rangeYSq,
        final TrackerChunkViewerCache viewerCache,
        final long @Nullable [] seenBits,
        final int targetCap,
        final int keepCap,
        final boolean bitsetOnly,
        final long[] inRangeBits
    ) {
        final int gridMinX = viewerCache.spatialMinCellX();
        final int gridMinZ = viewerCache.spatialMinCellZ();
        final int gridW = viewerCache.spatialGridW();
        final int cMinX = Math.max(
            gridMinX,
            Math.floorDiv((int) Math.floor(ex - effectiveRange), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        final int cMaxX = Math.min(
            viewerCache.spatialMaxCellX(),
            Math.floorDiv((int) Math.floor(ex + effectiveRange), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        final int cMinZ = Math.max(
            gridMinZ,
            Math.floorDiv((int) Math.floor(ez - effectiveRange), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        final int cMaxZ = Math.min(
            viewerCache.spatialMaxCellZ(),
            Math.floorDiv((int) Math.floor(ez + effectiveRange), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)
        );
        if (cMinX > cMaxX || cMinZ > cMaxZ) {
            return true;
        }

        final int centerCX = Math.max(cMinX, Math.min(cMaxX,
            Math.floorDiv((int) Math.floor(ex), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)));
        final int centerCZ = Math.max(cMinZ, Math.min(cMaxZ,
            Math.floorDiv((int) Math.floor(ez), TrackerChunkViewerCache.SPATIAL_CELL_SIZE)));
        final int maxRing = Math.max(
            Math.max(centerCX - cMinX, cMaxX - centerCX),
            Math.max(centerCZ - cMinZ, cMaxZ - centerCZ)
        );

        final int[] offsets = viewerCache.spatialCellOffsets();
        final int[] gSlots = viewerCache.gridSlots();
        final double[] gX = viewerCache.gridX();
        final double[] gY = viewerCache.gridY();
        final double[] gZ = viewerCache.gridZ();
        final int[] gVd = viewerCache.gridVdBlocks();
        final @Nullable ServerPlayer[] gPlayers = viewerCache.gridPlayers();
        final int seenBitsLen = seenBits != null ? seenBits.length : 0;
        final double maxRangeSq = (double) effectiveRange * (double) effectiveRange;

        final int[] seenBucketCounts = new int[NUM_BUCKETS];
        final int[] newBucketCounts = new int[NUM_BUCKETS];
        int pinnedCount = 0;
        int nonPinnedTotal = 0;
        int stopRing = maxRing;

        // Pass A: concentric ring scan; immediately admit hard-floor pins & bin non-pinned candidates.
        for (int ring = 0; ring <= maxRing; ++ring) {
            final int rMinZ = Math.max(cMinZ, centerCZ - ring);
            final int rMaxZ = Math.min(cMaxZ, centerCZ + ring);
            final int rMinX = Math.max(cMinX, centerCX - ring);
            final int rMaxX = Math.min(cMaxX, centerCX + ring);
            for (int cz = rMinZ; cz <= rMaxZ; ++cz) {
                final int rowBase = (cz - gridMinZ) * gridW;
                final boolean onZBorder = (cz == centerCZ - ring || cz == centerCZ + ring);
                for (int cx = rMinX; cx <= rMaxX; ++cx) {
                    if (ring > 0 && !onZBorder && cx != centerCX - ring && cx != centerCX + ring) {
                        continue;
                    }
                    final int cellIdx = rowBase + (cx - gridMinX);
                    final int start = offsets[cellIdx];
                    final int end = offsets[cellIdx + 1];
                    for (int k = start; k < end; ++k) {
                        final ServerPlayer viewer = gPlayers[k];
                        if (viewer == null || viewer == entity) {
                            continue;
                        }
                        final double dx = gX[k] - ex;
                        final double dz = gZ[k] - ez;
                        final double distSq = dx * dx + dz * dz;
                        final double vis = Math.min(effectiveRange, gVd[k]);
                        if (distSq > (vis * vis)) {
                            continue;
                        }
                        if (rangeYSq >= 0.0d) {
                            final double dy = gY[k] - ey;
                            if ((dy * dy) > rangeYSq) {
                                continue;
                            }
                        }
                        final int tracked = probeChunkTracked(chunkMap, viewer, entityChunkX, entityChunkZ, bitsetOnly);
                        if (tracked < 0) {
                            return false;
                        }
                        if (tracked == 0) {
                            continue;
                        }
                        final int slot = gSlots[k];
                        if (isHardFloorPinned(entity, viewer, distSq)) {
                            inRangeBits[slot >>> 6] |= (1L << slot);
                            pinnedCount++;
                        } else {
                            final int bucket = bucketForDistSq(distSq, maxRangeSq);
                            final int word = slot >>> 6;
                            final boolean wasSeen = word < seenBitsLen && (seenBits[word] & (1L << slot)) != 0L;
                            if (wasSeen) {
                                seenBucketCounts[bucket]++;
                            } else {
                                newBucketCounts[bucket]++;
                            }
                            nonPinnedTotal++;
                        }
                    }
                }
            }
            if (ring >= 1 && (pinnedCount + nonPinnedTotal) >= keepCap) {
                stopRing = ring;
                break;
            }
        }

        // Always include O(1) ranged combat partners even if outside stopRing.
        if (!admitDirectCombatPartners(
            chunkMap, entity, entityChunkX, entityChunkZ, ex, ey, ez,
            effectiveRange, rangeYSq, viewerCache, bitsetOnly, inRangeBits
        )) {
            return false;
        }

        // Pass B: prefix-sum 16 radial buckets to locate exact boundary bucket & anti-flicker quotas.
        int remaining = Math.max(0, targetCap - pinnedCount);
        if (remaining == 0 || nonPinnedTotal == 0) {
            return true;
        }
        int cutBucket = NUM_BUCKETS;
        int cutSeenQuota = 0;
        int cutNewQuota = 0;
        for (int b = 0; b < NUM_BUCKETS; ++b) {
            final int bTotal = seenBucketCounts[b] + newBucketCounts[b];
            if (bTotal <= remaining) {
                remaining -= bTotal;
            } else {
                cutBucket = b;
                cutSeenQuota = Math.min(seenBucketCounts[b], remaining);
                cutNewQuota = Math.max(0, remaining - cutSeenQuota);
                break;
            }
        }

        // Pass C: admit non-pinned viewers in rings 0..stopRing up to cutBucket + boundary quotas.
        for (int ring = 0; ring <= stopRing; ++ring) {
            final int rMinZ = Math.max(cMinZ, centerCZ - ring);
            final int rMaxZ = Math.min(cMaxZ, centerCZ + ring);
            final int rMinX = Math.max(cMinX, centerCX - ring);
            final int rMaxX = Math.min(cMaxX, centerCX + ring);
            for (int cz = rMinZ; cz <= rMaxZ; ++cz) {
                final int rowBase = (cz - gridMinZ) * gridW;
                final boolean onZBorder = (cz == centerCZ - ring || cz == centerCZ + ring);
                for (int cx = rMinX; cx <= rMaxX; ++cx) {
                    if (ring > 0 && !onZBorder && cx != centerCX - ring && cx != centerCX + ring) {
                        continue;
                    }
                    final int cellIdx = rowBase + (cx - gridMinX);
                    final int start = offsets[cellIdx];
                    final int end = offsets[cellIdx + 1];
                    for (int k = start; k < end; ++k) {
                        final ServerPlayer viewer = gPlayers[k];
                        if (viewer == null || viewer == entity) {
                            continue;
                        }
                        final int slot = gSlots[k];
                        if ((inRangeBits[slot >>> 6] & (1L << slot)) != 0L) {
                            continue;
                        }
                        final double dx = gX[k] - ex;
                        final double dz = gZ[k] - ez;
                        final double distSq = dx * dx + dz * dz;
                        final double vis = Math.min(effectiveRange, gVd[k]);
                        if (distSq > (vis * vis)) {
                            continue;
                        }
                        if (rangeYSq >= 0.0d) {
                            final double dy = gY[k] - ey;
                            if ((dy * dy) > rangeYSq) {
                                continue;
                            }
                        }
                        final int bucket = bucketForDistSq(distSq, maxRangeSq);
                        if (bucket > cutBucket) {
                            continue;
                        }
                        if (bucket == cutBucket) {
                            final int word = slot >>> 6;
                            final boolean wasSeen = word < seenBitsLen && (seenBits[word] & (1L << slot)) != 0L;
                            if (wasSeen) {
                                if (cutSeenQuota <= 0) {
                                    continue;
                                }
                            } else if (cutNewQuota <= 0) {
                                continue;
                            }
                            final int tracked = probeChunkTracked(chunkMap, viewer, entityChunkX, entityChunkZ, bitsetOnly);
                            if (tracked < 0) {
                                return false;
                            }
                            if (tracked == 0) {
                                continue;
                            }
                            if (wasSeen) {
                                cutSeenQuota--;
                            } else {
                                cutNewQuota--;
                            }
                            inRangeBits[slot >>> 6] |= (1L << slot);
                        } else {
                            final int tracked = probeChunkTracked(chunkMap, viewer, entityChunkX, entityChunkZ, bitsetOnly);
                            if (tracked < 0) {
                                return false;
                            }
                            if (tracked != 0) {
                                inRangeBits[slot >>> 6] |= (1L << slot);
                            }
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean admitDirectCombatPartners(
        final ChunkMap chunkMap,
        final ServerPlayer entity,
        final int entityChunkX,
        final int entityChunkZ,
        final double ex,
        final double ey,
        final double ez,
        final int effectiveRange,
        final double rangeYSq,
        final TrackerChunkViewerCache viewerCache,
        final boolean bitsetOnly,
        final long[] inRangeBits
    ) {
        if ((entity.tickCount - entity.getLastHurtByMobTimestamp()) <= COMBAT_RECENT_TICKS) {
            final LivingEntity attacker = entity.getLastHurtByMob();
            if (attacker instanceof ServerPlayer sp && !admitSingleEligiblePlayer(
                chunkMap, entity, sp, entityChunkX, entityChunkZ, ex, ey, ez,
                effectiveRange, rangeYSq, viewerCache, bitsetOnly, inRangeBits
            )) {
                return false;
            }
        }
        if ((entity.tickCount - entity.getLastHurtMobTimestamp()) <= COMBAT_RECENT_TICKS) {
            final LivingEntity victim = entity.getLastHurtMob();
            if (victim instanceof ServerPlayer sp && !admitSingleEligiblePlayer(
                chunkMap, entity, sp, entityChunkX, entityChunkZ, ex, ey, ez,
                effectiveRange, rangeYSq, viewerCache, bitsetOnly, inRangeBits
            )) {
                return false;
            }
        }
        return true;
    }

    private static boolean admitSingleEligiblePlayer(
        final ChunkMap chunkMap,
        final ServerPlayer entity,
        final ServerPlayer viewer,
        final int entityChunkX,
        final int entityChunkZ,
        final double ex,
        final double ey,
        final double ez,
        final int effectiveRange,
        final double rangeYSq,
        final TrackerChunkViewerCache viewerCache,
        final boolean bitsetOnly,
        final long[] inRangeBits
    ) {
        if (viewer == entity) {
            return true;
        }
        final int slot = viewer.goldleaf$trackerDenseSlot;
        final int word = slot >>> 6;
        if (slot < 0 || word >= viewerCache.eligibleSlotWords()) {
            return true;
        }
        if ((viewerCache.eligibleSlotBits()[word] & (1L << slot)) == 0L
            || (inRangeBits[word] & (1L << slot)) != 0L) {
            return true;
        }
        final double dx = viewerCache.playerXBySlot()[slot] - ex;
        final double dz = viewerCache.playerZBySlot()[slot] - ez;
        final double vis = Math.min(effectiveRange, viewerCache.playerVdBySlot()[slot]);
        if ((dx * dx + dz * dz) > (vis * vis)) {
            return true;
        }
        if (rangeYSq >= 0.0d) {
            final double dy = viewerCache.playerYBySlot()[slot] - ey;
            if ((dy * dy) > rangeYSq) {
                return true;
            }
        }
        final int tracked = probeChunkTracked(chunkMap, viewer, entityChunkX, entityChunkZ, bitsetOnly);
        if (tracked < 0) {
            return false;
        }
        if (tracked != 0) {
            inRangeBits[word] |= (1L << slot);
        }
        return true;
    }

    private static int probeChunkTracked(
        final ChunkMap chunkMap,
        final ServerPlayer viewer,
        final int entityChunkX,
        final int entityChunkZ,
        final boolean bitsetOnly
    ) {
        if (bitsetOnly) {
            // Fail closed on parallel workers when ChunkMap lacks a lock-free bitset probe,
            // triggering serial fallback where isChunkTracked runs on the owning region thread.
            return -1;
        }
        return chunkMap.isChunkTracked(viewer, entityChunkX, entityChunkZ) ? 1 : 0;
    }

    static boolean isHardFloorPinned(
        final ServerPlayer entity,
        final ServerPlayer viewer,
        final double distSq
    ) {
        if (distSq <= MELEE_PIN_RADIUS_SQ) {
            return true;
        }
        if (viewer.isSpectator() || viewer.getCamera() == entity) {
            return true;
        }
        if (entity.isPassenger() && viewer.isPassenger() && entity.getRootVehicle() == viewer.getRootVehicle()) {
            return true;
        }
        if (distSq <= COMBAT_HURT_PIN_RADIUS_SQ && (entity.hurtTime > 0 || viewer.hurtTime > 0)) {
            return true;
        }
        if (entity.getLastHurtByMob() == viewer
            && (entity.tickCount - entity.getLastHurtByMobTimestamp()) <= COMBAT_RECENT_TICKS) {
            return true;
        }
        if (viewer.getLastHurtByMob() == entity
            && (viewer.tickCount - viewer.getLastHurtByMobTimestamp()) <= COMBAT_RECENT_TICKS) {
            return true;
        }
        if (entity.getLastHurtMob() == viewer
            && (entity.tickCount - entity.getLastHurtMobTimestamp()) <= COMBAT_RECENT_TICKS) {
            return true;
        }
        return viewer.getLastHurtMob() == entity
            && (viewer.tickCount - viewer.getLastHurtMobTimestamp()) <= COMBAT_RECENT_TICKS;
    }

    /**
     * Pure-primitive radial-bucket selection helper mirroring {@link #selectPlayerCrowdInRangeBits}
     * for deterministic unit verification without requiring a live {@link ChunkMap}.
     *
     * @param distSqValues horizontal squared distances of eligible candidates
     * @param pinnedFlags  whether each candidate is hard-floor pinned (melee/combat/vehicle)
     * @param wasSeenFlags whether each candidate was already in {@code seenBy}
     * @param count        number of candidates
     * @param maxRangeSq   maximum tracking range squared in blocks²
     * @param targetCap    target viewer cap {@code K}
     * @param outSelected  output boolean array of length {@code >= count}
     * @return number of selected candidates
     */
    public static int selectPrimitiveRadialBuckets(
        final double[] distSqValues,
        final boolean[] pinnedFlags,
        final boolean[] wasSeenFlags,
        final int count,
        final double maxRangeSq,
        final int targetCap,
        final boolean[] outSelected
    ) {
        final int safeTarget = Math.max(1, targetCap);
        final int[] seenBucketCounts = new int[NUM_BUCKETS];
        final int[] newBucketCounts = new int[NUM_BUCKETS];
        int pinnedCount = 0;
        int nonPinnedTotal = 0;

        for (int i = 0; i < count; ++i) {
            outSelected[i] = false;
            if (pinnedFlags[i] || distSqValues[i] <= MELEE_PIN_RADIUS_SQ) {
                outSelected[i] = true;
                pinnedCount++;
            } else {
                final int bucket = bucketForDistSq(distSqValues[i], maxRangeSq);
                if (wasSeenFlags[i]) {
                    seenBucketCounts[bucket]++;
                } else {
                    newBucketCounts[bucket]++;
                }
                nonPinnedTotal++;
            }
        }

        int selected = pinnedCount;
        int remaining = Math.max(0, safeTarget - pinnedCount);
        if (remaining == 0 || nonPinnedTotal == 0) {
            return selected;
        }

        int cutBucket = NUM_BUCKETS;
        int cutSeenQuota = 0;
        int cutNewQuota = 0;
        for (int b = 0; b < NUM_BUCKETS; ++b) {
            final int bTotal = seenBucketCounts[b] + newBucketCounts[b];
            if (bTotal <= remaining) {
                remaining -= bTotal;
            } else {
                cutBucket = b;
                cutSeenQuota = Math.min(seenBucketCounts[b], remaining);
                cutNewQuota = Math.max(0, remaining - cutSeenQuota);
                break;
            }
        }

        for (int i = 0; i < count; ++i) {
            if (outSelected[i]) {
                continue;
            }
            final int bucket = bucketForDistSq(distSqValues[i], maxRangeSq);
            if (bucket < cutBucket) {
                outSelected[i] = true;
                selected++;
            } else if (bucket == cutBucket) {
                if (wasSeenFlags[i]) {
                    if (cutSeenQuota > 0) {
                        cutSeenQuota--;
                        outSelected[i] = true;
                        selected++;
                    }
                } else if (cutNewQuota > 0) {
                    cutNewQuota--;
                    outSelected[i] = true;
                    selected++;
                }
            }
        }
        return selected;
    }
}
