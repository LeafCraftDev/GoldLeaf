package dev.leafcraft.goldleaf.sharding;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Coordinates same-section Shared-World Crowd Offload spillover ({@code goldleaf-ADR-036} §3.3,
 * §3.4.3, A.1.3, A.1.6, A.6, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Unifies five off-tick responsibilities on top of the existing {@code LSHD} data plane:</p>
 * <ol>
 *   <li>Epoch-fenced {@code 0x1E} offload roster tracking and {@code Offload-as-Replica} lookup.</li>
 *   <li>Sustained-pressure scale-up and cooldown scale-down hysteresis.</li>
 *   <li>Event-plane {@code 0x12} v1.1 FPS {@code Rewind with Defense-Cancel} (16-sample bounded
 *       hitbox ring buffer with immediate {@code SETBACK_PURGE} + deterministic victim ordering).</li>
 *   <li>World-state {@code 0x10} v1.1 {@code 1-2} tick bulk coalescing with immediate 4-byte causal
 *       micro-deltas.</li>
 *   <li>Cosmetic kinematics {@code 0x1C} v1.1 3-ring LOD with hard {@code 32 KiB/s} per-observer
 *       byte budget and {@code STAR_AGGREGATOR} tick-phase stagger pacing.</li>
 * </ol>
 */
public final class CrowdOffloadCoordinator {

    public static final int HITBOX_RING_CAPACITY = 16;
    public static final int MAX_TRACKED_HITBOX_PLAYERS = 4_096;
    public static final int MAX_HYSTERESIS_WINDOWS = 4_096;
    public static final int MAX_COALESCING_REGIONS = 2_048;
    public static final long HURT_TIME_INVULNERABILITY_MS = 500L;
    public static final double DEFAULT_PLAYER_HITBOX_RADIUS = 0.65D;
    public static final double RING3_HYSTERESIS_BONUS_BLOCKS = 4.0D;

    public enum HysteresisAction {
        NONE,
        SCALE_UP,
        SCALE_DOWN
    }

    public record SectionCoordKey(String worldId, int sectionX, int sectionZ) {
    }

    public record RegionBufferKey(String worldId, long regionId) {
    }

    public record OffloadCandidate(
        String shardId,
        String localeGroup,
        boolean adjacentBorderNeighbor,
        boolean designatedBackup,
        boolean unsaturated,
        double loadScore,
        int capacityWeightMilli
    ) {
    }

    public record HitboxSample(
        String worldId,
        double x,
        double y,
        double z,
        long timestampMs
    ) {
    }

    public record RewindPreFilterResult(
        boolean preVerified,
        double rewoundX,
        double rewoundY,
        double rewoundZ,
        int clampedRewindMs,
        String reason
    ) {
    }

    public record VictimDefenseState(
        boolean dead,
        boolean shieldRaised,
        boolean totemPopped,
        long lastHurtTimeMs,
        long latestOccludingBlockMutationSeq
    ) {
    }

    public record ObserverTarget(
        UUID playerId,
        double x,
        double z,
        boolean priorityCombatOrParty
    ) {
    }

    public record LodPlan(
        List<UUID> ring1Live,
        List<UUID> ring2Decimated,
        List<UUID> ring3Culled,
        int estimatedBytesPerSec
    ) {
    }

    private static final class HysteresisWindow {
        long pressureAccumMs = 0L;
        long releaseAccumMs = 0L;
        long lastSampleMs = Long.MIN_VALUE;
        volatile long lastEvaluatedMs = 0L;
    }

    private static final class HitboxRingBuffer {
        final HitboxSample[] samples = new HitboxSample[HITBOX_RING_CAPACITY];
        int head = 0;
        int size = 0;
        long lastUpdatedMs = 0L;

        synchronized void record(final HitboxSample sample) {
            this.samples[this.head] = sample;
            this.head = (this.head + 1) % HITBOX_RING_CAPACITY;
            if (this.size < HITBOX_RING_CAPACITY) {
                this.size++;
            }
            this.lastUpdatedMs = sample.timestampMs();
        }

        synchronized void clear() {
            for (int i = 0; i < HITBOX_RING_CAPACITY; i++) {
                this.samples[i] = null;
            }
            this.head = 0;
            this.size = 0;
        }

        synchronized List<HitboxSample> snapshotOrdered() {
            final List<HitboxSample> out = new ArrayList<>(this.size);
            final int start = (this.head - this.size + HITBOX_RING_CAPACITY) % HITBOX_RING_CAPACITY;
            for (int i = 0; i < this.size; i++) {
                final HitboxSample s = this.samples[(start + i) % HITBOX_RING_CAPACITY];
                if (s != null) {
                    out.add(s);
                }
            }
            return out;
        }
    }

    private static final class PendingCoalesceBuffer {
        final ByteArrayOutputStream bulkPayload = new ByteArrayOutputStream(256);
        final List<Integer> microDeltas = new ArrayList<>();
        long firstTick = -1L;
        boolean hasImmediateCausal = false;
    }

    private final ConcurrentHashMap<SectionCoordKey, GoldLeafShardPeerTransport.CrowdOffloadSync> activeRosters =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SectionCoordKey, HysteresisWindow> hysteresisWindows =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, HitboxRingBuffer> hitboxHistory =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RegionBufferKey, PendingCoalesceBuffer> coalescingBuffers =
        new ConcurrentHashMap<>();
    private final AtomicLong regionMutationSeq = new AtomicLong(0L);

    /**
     * Records or clears a {@code 0x1E} crowd-offload roster after verifying that its
     * {@code leaseEpoch} matches the active {@code 0x13} lease epoch ({@code S-004}).
     *
     * @return {@code true} if accepted, {@code false} if rejected fail-closed due to epoch mismatch
     */
    public boolean applyRoster(
        final GoldLeafShardPeerTransport.CrowdOffloadSync sync,
        final long activeLeaseEpoch,
        final long nowMs
    ) {
        Objects.requireNonNull(sync, "sync");
        if (activeLeaseEpoch <= 0L || sync.leaseEpoch() != activeLeaseEpoch) {
            return false;
        }
        final SectionCoordKey key = new SectionCoordKey(sync.worldId(), sync.sectionX(), sync.sectionZ());
        if (sync.offloadShardIds().isEmpty() || (sync.expiresAtMillis() > 0L && sync.expiresAtMillis() <= nowMs)) {
            this.activeRosters.remove(key);
            return true;
        }
        this.activeRosters.put(key, sync);
        return true;
    }

    public GoldLeafShardPeerTransport.@Nullable CrowdOffloadSync getActiveRoster(
        final String worldId,
        final int sectionX,
        final int sectionZ,
        final long nowMs
    ) {
        final SectionCoordKey key = new SectionCoordKey(worldId, sectionX, sectionZ);
        final GoldLeafShardPeerTransport.CrowdOffloadSync roster = this.activeRosters.get(key);
        if (roster == null) {
            return null;
        }
        if (roster.expiresAtMillis() > 0L && roster.expiresAtMillis() <= nowMs) {
            this.activeRosters.remove(key, roster);
            return null;
        }
        return roster;
    }

    public List<GoldLeafShardPeerTransport.CrowdOffloadSync> listActiveRosters(final long nowMs) {
        final List<GoldLeafShardPeerTransport.CrowdOffloadSync> out = new ArrayList<>();
        for (final var entry : this.activeRosters.entrySet()) {
            final GoldLeafShardPeerTransport.CrowdOffloadSync roster = entry.getValue();
            if (roster.expiresAtMillis() > 0L && roster.expiresAtMillis() <= nowMs) {
                this.activeRosters.remove(entry.getKey(), roster);
            } else if (!roster.offloadShardIds().isEmpty()) {
                out.add(roster);
            }
        }
        return out;
    }

    /**
     * Returns {@code true} iff {@code shardId} is listed in an unexpired {@code 0x1E} offload
     * roster for any section belonging to {@code (worldId, regionX, regionZ)}
     * ({@code goldleaf-ADR-036} §3.4.1, §3.4.3).
     */
    public boolean isActiveOffloadMemberForRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final String shardId,
        final int sectionShift,
        final long nowMs
    ) {
        if (worldId == null || shardId == null || shardId.isBlank()) {
            return false;
        }
        for (final var entry : this.activeRosters.entrySet()) {
            final GoldLeafShardPeerTransport.CrowdOffloadSync roster = entry.getValue();
            if (!worldId.equals(roster.worldId())) {
                continue;
            }
            if (roster.expiresAtMillis() > 0L && roster.expiresAtMillis() <= nowMs) {
                this.activeRosters.remove(entry.getKey(), roster);
                continue;
            }
            final int rx = (roster.sectionX() << sectionShift) >> 5;
            final int rz = (roster.sectionZ() << sectionShift) >> 5;
            if (rx == regionX && rz == regionZ && roster.offloadShardIds().contains(shardId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Collects all active {@code 0x1E} offload shard IDs covering {@code (worldId, regionX, regionZ)}
     * for {@link ShardPlacementPolicy#selectBackupShards} ({@code Offload-as-Replica}, §3.4.3).
     */
    public Set<String> collectActiveOffloadShardsForRegion(
        final String worldId,
        final int regionX,
        final int regionZ,
        final int sectionShift,
        final long nowMs
    ) {
        if (worldId == null || this.activeRosters.isEmpty()) {
            return Set.of();
        }
        final Set<String> shards = new LinkedHashSet<>();
        for (final var entry : this.activeRosters.entrySet()) {
            final GoldLeafShardPeerTransport.CrowdOffloadSync roster = entry.getValue();
            if (!worldId.equals(roster.worldId())) {
                continue;
            }
            if (roster.expiresAtMillis() > 0L && roster.expiresAtMillis() <= nowMs) {
                this.activeRosters.remove(entry.getKey(), roster);
                continue;
            }
            final int rx = (roster.sectionX() << sectionShift) >> 5;
            final int rz = (roster.sectionZ() << sectionShift) >> 5;
            if (rx == regionX && rz == regionZ) {
                shards.addAll(roster.offloadShardIds());
            }
        }
        return shards;
    }

    /**
     * Evaluates sustained-pressure scale-up and sustained-low-load scale-down hysteresis for a
     * primary-owned section ({@code goldleaf-ADR-036} §3.3.2).
     */
    public HysteresisAction evaluateSectionHysteresis(
        final SectionCoordKey key,
        final int combinedPlayers,
        final double primaryMspt,
        final int currentOffloadCount,
        final int maxOffloads,
        final int playerThreshold,
        final int releaseThreshold,
        final double msptThreshold,
        final long holdMs,
        final long cooldownMs,
        final long nowMs
    ) {
        final boolean underPressure = combinedPlayers >= playerThreshold || primaryMspt >= msptThreshold;
        final boolean underRelease = currentOffloadCount > 0
            && combinedPlayers < releaseThreshold
            && primaryMspt < msptThreshold;
        final boolean trackPressure = underPressure && currentOffloadCount < maxOffloads;
        if (!trackPressure && !underRelease) {
            final HysteresisWindow existing = this.hysteresisWindows.get(key);
            if (existing == null) {
                return HysteresisAction.NONE;
            }
            synchronized (existing) {
                final long dt = existing.lastSampleMs == Long.MIN_VALUE ? 0L : Math.max(0L, nowMs - existing.lastSampleMs);
                existing.lastSampleMs = nowMs;
                existing.lastEvaluatedMs = nowMs;
                existing.pressureAccumMs = Math.max(0L, existing.pressureAccumMs - dt);
                existing.releaseAccumMs = Math.max(0L, existing.releaseAccumMs - dt);
                if (existing.pressureAccumMs == 0L && existing.releaseAccumMs == 0L) {
                    this.hysteresisWindows.remove(key, existing);
                }
            }
            return HysteresisAction.NONE;
        }

        HysteresisWindow window = this.hysteresisWindows.get(key);
        if (window == null) {
            while (this.hysteresisWindows.size() >= MAX_HYSTERESIS_WINDOWS) {
                if (!this.evictOldestHysteresisWindow()) {
                    break;
                }
            }
            window = this.hysteresisWindows.computeIfAbsent(key, ignored -> {
                final HysteresisWindow created = new HysteresisWindow();
                created.lastEvaluatedMs = nowMs;
                return created;
            });
        }

        synchronized (window) {
            final long dt = window.lastSampleMs == Long.MIN_VALUE ? 0L : Math.max(0L, nowMs - window.lastSampleMs);
            window.lastSampleMs = nowMs;
            window.lastEvaluatedMs = nowMs;
            if (trackPressure) {
                window.releaseAccumMs = Math.max(0L, window.releaseAccumMs - (dt * 2L));
                window.pressureAccumMs += dt;
                if (window.pressureAccumMs >= holdMs) {
                    window.pressureAccumMs = 0L;
                    return HysteresisAction.SCALE_UP;
                }
                return HysteresisAction.NONE;
            }
            window.pressureAccumMs = Math.max(0L, window.pressureAccumMs - (dt * 2L));
            window.releaseAccumMs += dt;
            if (window.releaseAccumMs >= cooldownMs) {
                window.releaseAccumMs = 0L;
                return HysteresisAction.SCALE_DOWN;
            }
            return HysteresisAction.NONE;
        }
    }

    public int trackedHysteresisWindowCount() {
        return this.hysteresisWindows.size();
    }

    public int pruneExpiredHysteresisWindows(final long nowMs, final long maxIdleMs) {
        final long safeMaxIdle = Math.max(0L, maxIdleMs);
        int removed = 0;
        for (final var entry : this.hysteresisWindows.entrySet()) {
            final HysteresisWindow window = entry.getValue();
            if (nowMs - window.lastEvaluatedMs >= safeMaxIdle
                && this.hysteresisWindows.remove(entry.getKey(), window)) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Ranks healthy peer shards for same-section crowd offload per {@code goldleaf-ADR-036} §3.3.2:
     * prefers same-PoP peers (when {@code samePopPreferred}), then warm local {@code .lca} peers
     * (adjacent border neighbors or designated HRW backup), then unsaturated peers, then lowest
     * composite load score.
     */
    public static List<String> selectOffloadCandidates(
        final String primaryLocaleGroup,
        final Collection<OffloadCandidate> candidates,
        final boolean samePopPreferred,
        final int maxCount
    ) {
        if (candidates == null || candidates.isEmpty() || maxCount <= 0) {
            return List.of();
        }
        final String normPrimaryLocale = ShardPlacementPolicy.normalizeLocale(primaryLocaleGroup);
        final List<OffloadCandidate> sorted = new ArrayList<>(candidates);
        sorted.sort((a, b) -> {
            if (samePopPreferred && !"global".equals(normPrimaryLocale)) {
                final boolean aSamePop = normPrimaryLocale.equals(ShardPlacementPolicy.normalizeLocale(a.localeGroup()));
                final boolean bSamePop = normPrimaryLocale.equals(ShardPlacementPolicy.normalizeLocale(b.localeGroup()));
                if (aSamePop != bSamePop) {
                    return aSamePop ? -1 : 1;
                }
            }
            final boolean aWarm = a.adjacentBorderNeighbor() || a.designatedBackup();
            final boolean bWarm = b.adjacentBorderNeighbor() || b.designatedBackup();
            if (aWarm != bWarm) {
                return aWarm ? -1 : 1;
            }
            if (a.unsaturated() != b.unsaturated()) {
                return a.unsaturated() ? -1 : 1;
            }
            final int loadCmp = Double.compare(a.loadScore(), b.loadScore());
            if (loadCmp != 0) {
                return loadCmp;
            }
            final int weightCmp = Integer.compare(b.capacityWeightMilli(), a.capacityWeightMilli());
            if (weightCmp != 0) {
                return weightCmp;
            }
            return a.shardId().compareTo(b.shardId());
        });
        final int limit = Math.min(maxCount, sorted.size());
        final List<String> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            out.add(sorted.get(i).shardId());
        }
        return List.copyOf(out);
    }

    // =========================================================================
    // Event Plane: 0x12 v1.1 FPS Rewind with Defense-Cancel (§3.3.3)
    // =========================================================================

    public void recordRemoteHitboxSample(
        final UUID playerId,
        final String worldId,
        final double x,
        final double y,
        final double z,
        final long timestampMs
    ) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(worldId, "worldId");
        if (this.hitboxHistory.size() >= MAX_TRACKED_HITBOX_PLAYERS && !this.hitboxHistory.containsKey(playerId)) {
            evictOldestHitboxPlayer();
        }
        this.hitboxHistory.computeIfAbsent(playerId, ignored -> new HitboxRingBuffer())
            .record(new HitboxSample(worldId, x, y, z, timestampMs));
    }

    /**
     * Purges a player's hitbox ring buffer immediately upon an authoritative kinematic setback
     * ({@code KINEMATIC_FLAG_SETBACK_PURGE}) so attackers cannot hit pre-setback ghost positions.
     */
    public void purgeHitboxHistory(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        final HitboxRingBuffer buf = this.hitboxHistory.remove(playerId);
        if (buf != null) {
            buf.clear();
        }
    }

    public int getHitboxSampleCount(final UUID playerId) {
        final HitboxRingBuffer buf = this.hitboxHistory.get(playerId);
        if (buf == null) {
            return 0;
        }
        synchronized (buf) {
            return buf.size;
        }
    }

    /**
     * Stage-1 attacker-shard clamped hitbox rewind pre-filter ({@code goldleaf-ADR-036} §3.3.3).
     * Rewinds the target's interpolated hitbox by {@code min(rttMs / 2 + interpDelayMs, combatRewindMaxMs)}
     * and validates reach before emitting {@code 0x12}.
     */
    public RewindPreFilterResult evaluateAttackerRewindPreFilter(
        final UUID victimId,
        final String worldId,
        final double attackerEyeX,
        final double attackerEyeY,
        final double attackerEyeZ,
        final double maxReachBlocks,
        final int rttMs,
        final int interpDelayMs,
        final int combatRewindMaxMs,
        final int combatHistoryWindowMs,
        final long nowMs
    ) {
        final HitboxRingBuffer buf = this.hitboxHistory.get(victimId);
        if (buf == null) {
            return new RewindPreFilterResult(false, 0.0D, 0.0D, 0.0D, 0, "no_hitbox_history");
        }
        final int rawRewind = Math.max(0, Math.max(0, rttMs) / 2 + Math.max(0, interpDelayMs));
        final int clampedRewindMs = Math.min(rawRewind, Math.max(0, combatRewindMaxMs));
        final long targetTs = nowMs - clampedRewindMs;
        final long minAllowedTs = nowMs - Math.max(combatHistoryWindowMs, clampedRewindMs);

        final List<HitboxSample> ordered = buf.snapshotOrdered();
        HitboxSample before = null;
        HitboxSample after = null;
        for (final HitboxSample sample : ordered) {
            if (!worldId.equals(sample.worldId()) || sample.timestampMs() < minAllowedTs) {
                continue;
            }
            if (sample.timestampMs() <= targetTs) {
                before = sample;
            } else {
                after = sample;
                break;
            }
        }
        if (before == null && after == null) {
            return new RewindPreFilterResult(false, 0.0D, 0.0D, 0.0D, clampedRewindMs, "expired_or_wrong_world");
        }
        final double rx;
        final double ry;
        final double rz;
        if (before != null && after != null && after.timestampMs() > before.timestampMs()) {
            final double alpha = (double) (targetTs - before.timestampMs())
                / (double) (after.timestampMs() - before.timestampMs());
            rx = before.x() + (after.x() - before.x()) * alpha;
            ry = before.y() + (after.y() - before.y()) * alpha;
            rz = before.z() + (after.z() - before.z()) * alpha;
        } else {
            final HitboxSample anchor = before != null ? before : after;
            rx = anchor.x();
            ry = anchor.y();
            rz = anchor.z();
        }
        final double dx = attackerEyeX - rx;
        final double dy = attackerEyeY - ry;
        final double dz = attackerEyeZ - rz;
        final double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        final double effectiveReach = Math.max(0.0D, maxReachBlocks) + DEFAULT_PLAYER_HITBOX_RADIUS;
        if (dist <= effectiveReach) {
            return new RewindPreFilterResult(true, rx, ry, rz, clampedRewindMs, "pre_verified");
        }
        return new RewindPreFilterResult(false, rx, ry, rz, clampedRewindMs, "out_of_reach");
    }

    /**
     * Stage-2 victim/primary-shard deterministic ordering with Defense-Cancel
     * ({@code goldleaf-ADR-036} §3.3.3). Sorts concurrent {@code 0x12} hit intents by
     * {@code (fireEpochMs ASC, attackerOneWayLatencyMs ASC, attackerUuid ASC)} and cancels hits
     * invalidated by live defensive state or {@code 500 ms} hurt-time invulnerability.
     */
    public static List<GoldLeafShardPeerTransport.CombatArbitration> arbitratePrimaryCombatHits(
        final Collection<GoldLeafShardPeerTransport.CombatArbitration> intents,
        final VictimDefenseState defenseState,
        final long nowMs
    ) {
        if (intents == null || intents.isEmpty()) {
            return List.of();
        }
        Objects.requireNonNull(defenseState, "defenseState");
        final List<GoldLeafShardPeerTransport.CombatArbitration> ordered = new ArrayList<>(intents);
        ordered.sort((a, b) -> {
            final int fireCmp = Long.compare(a.fireEpochMs(), b.fireEpochMs());
            if (fireCmp != 0) {
                return fireCmp;
            }
            final int latCmp = Integer.compare(a.attackerOneWayLatencyMs(), b.attackerOneWayLatencyMs());
            if (latCmp != 0) {
                return latCmp;
            }
            final String aId = a.attackerId() != null ? a.attackerId().toString() : "";
            final String bId = b.attackerId() != null ? b.attackerId().toString() : "";
            return aId.compareTo(bId);
        });

        final List<GoldLeafShardPeerTransport.CombatArbitration> results = new ArrayList<>(ordered.size());
        long effectiveLastHurtMs = defenseState.lastHurtTimeMs();
        for (final GoldLeafShardPeerTransport.CombatArbitration intent : ordered) {
            final boolean occludedByNewBlock = defenseState.latestOccludingBlockMutationSeq() > 0L
                && intent.regionMutationSeq() > 0L
                && defenseState.latestOccludingBlockMutationSeq() > intent.regionMutationSeq();
            final boolean hurtInvulnerable = effectiveLastHurtMs > 0L
                && (nowMs - effectiveLastHurtMs) < HURT_TIME_INVULNERABILITY_MS;
            final boolean cancelled = defenseState.dead()
                || defenseState.shieldRaised()
                || defenseState.totemPopped()
                || occludedByNewBlock
                || hurtInvulnerable;

            final int flags = cancelled
                ? (intent.combatFlags() | GoldLeafShardPeerTransport.COMBAT_FLAG_DEFENSE_CANCELLED)
                : intent.combatFlags();
            results.add(new GoldLeafShardPeerTransport.CombatArbitration(
                intent.worldId(),
                intent.victimId(),
                intent.attackerId(),
                intent.damage(),
                intent.damageType(),
                true,
                !cancelled,
                Math.max(GoldLeafShardPeerTransport.COMBAT_EXT_VERSION_V11, intent.extVersion()),
                intent.fireEpochMs(),
                intent.attackerOneWayLatencyMs(),
                intent.regionMutationSeq(),
                flags
            ));
            if (!cancelled) {
                effectiveLastHurtMs = nowMs;
            }
        }
        return List.copyOf(results);
    }

    // =========================================================================
    // World-State Plane: 0x10 v1.1 Coalescing + 4-byte Causal Micro-Deltas
    // =========================================================================

    public long currentRegionMutationSeq() {
        return this.regionMutationSeq.get();
    }

    public long nextRegionMutationSeq() {
        return this.regionMutationSeq.incrementAndGet();
    }

    public void enqueueWorldDelta(
        final String worldId,
        final long regionId,
        final byte @Nullable [] bulkPayloadChunk,
        final int @Nullable [] causalMicroDeltas,
        final long currentTick
    ) {
        Objects.requireNonNull(worldId, "worldId");
        final RegionBufferKey key = new RegionBufferKey(worldId, regionId);
        if (this.coalescingBuffers.size() >= MAX_COALESCING_REGIONS && !this.coalescingBuffers.containsKey(key)) {
            return;
        }
        final PendingCoalesceBuffer buf = this.coalescingBuffers.computeIfAbsent(key, ignored -> new PendingCoalesceBuffer());
        synchronized (buf) {
            if (buf.firstTick < 0L) {
                buf.firstTick = currentTick;
            }
            if (bulkPayloadChunk != null && bulkPayloadChunk.length > 0
                && buf.bulkPayload.size() + bulkPayloadChunk.length <= GoldLeafShardPeerTransport.MAX_HALO_V11_PAYLOAD_BYTES) {
                buf.bulkPayload.writeBytes(bulkPayloadChunk);
            }
            if (causalMicroDeltas != null && causalMicroDeltas.length > 0) {
                for (final int delta : causalMicroDeltas) {
                    if (buf.microDeltas.size() < GoldLeafShardPeerTransport.MAX_CAUSAL_MICRO_DELTAS) {
                        buf.microDeltas.add(delta);
                    }
                }
                buf.hasImmediateCausal = true;
            }
        }
    }

    /**
     * Drains all {@code 0x10} v1.1 coalesced batches that have reached {@code coalesceTicks} or
     * carry immediate causal micro-deltas ({@code goldleaf-ADR-036} §3.3.3, A.1.6).
     */
    public List<GoldLeafShardPeerTransport.HaloVoxelBatchV11> drainReadyCoalescedBatches(
        final long currentTick,
        final int coalesceTicks,
        final boolean lcaWireDictEnabled
    ) {
        final int effectiveWindow = Math.max(1, coalesceTicks);
        final List<GoldLeafShardPeerTransport.HaloVoxelBatchV11> ready = new ArrayList<>();
        for (final var entry : this.coalescingBuffers.entrySet()) {
            final RegionBufferKey key = entry.getKey();
            final PendingCoalesceBuffer buf = entry.getValue();
            synchronized (buf) {
                if (buf.firstTick < 0L) {
                    continue;
                }
                final boolean windowElapsed = (currentTick - buf.firstTick) >= effectiveWindow;
                if (!windowElapsed && !buf.hasImmediateCausal) {
                    continue;
                }
                final byte[] payload = buf.bulkPayload.toByteArray();
                final int[] microDeltas = new int[buf.microDeltas.size()];
                for (int i = 0; i < microDeltas.length; i++) {
                    microDeltas[i] = buf.microDeltas.get(i);
                }
                int flags = 0;
                if (lcaWireDictEnabled && payload.length > 0) {
                    flags |= GoldLeafShardPeerTransport.HALO_V11_FLAG_LCA_WIRE_ENCODED;
                }
                if (microDeltas.length > 0) {
                    flags |= GoldLeafShardPeerTransport.HALO_V11_FLAG_HAS_CAUSAL_MICRO_DELTAS;
                }
                final long seq = this.regionMutationSeq.incrementAndGet();
                final int crc = GoldLeafShardPeerTransport.computeCrc32c(payload);
                ready.add(new GoldLeafShardPeerTransport.HaloVoxelBatchV11(
                    key.worldId(),
                    key.regionId(),
                    flags,
                    seq,
                    crc,
                    payload,
                    microDeltas
                ));
                buf.bulkPayload.reset();
                buf.microDeltas.clear();
                buf.firstTick = -1L;
                buf.hasImmediateCausal = false;
            }
            this.coalescingBuffers.remove(key, buf);
        }
        return ready;
    }

    // =========================================================================
    // Cosmetic Kinematics Plane: 3-Ring LOD, 32 KiB/s Budget & Stagger Pacing
    // =========================================================================

    /**
     * Classifies remote crowd players into Ring 1 (20 Hz live replicas, tapered by local same-shard
     * players), Ring 2 ({@code ring2UpdateHz} decimated virtual entities), and Ring 3 (culled with
     * hysteresis), strictly enforcing {@code perObserverMaxBytesPerSec} ({@code goldleaf-ADR-036} §3.3.3).
     */
    public static LodPlan classifyKinematics3RingLod(
        final double observerX,
        final double observerZ,
        final int localSameShardPlayers,
        final Collection<ObserverTarget> remoteTargets,
        final int ring1MaxLiveReplicas,
        final int ring2MaxDecimatedPlayers,
        final int ring2UpdateHz,
        final int perObserverMaxBytesPerSec,
        final @Nullable Set<UUID> previouslyVisible
    ) {
        if (remoteTargets == null || remoteTargets.isEmpty()) {
            return new LodPlan(List.of(), List.of(), List.of(), 0);
        }
        final int effectiveRing1Cap = Math.max(0, ring1MaxLiveReplicas - Math.max(0, localSameShardPlayers));
        final int effectiveRing2Cap = Math.max(0, ring2MaxDecimatedPlayers);
        final int ring1BytesPerSec = GoldLeafShardPeerTransport.QUANTIZED_KINEMATIC_ENTRY_BYTES * 20; // 480 B/s
        final int ring2BytesPerSec = GoldLeafShardPeerTransport.QUANTIZED_KINEMATIC_ENTRY_BYTES * Math.max(1, ring2UpdateHz);

        final List<ObserverTarget> sorted = new ArrayList<>(remoteTargets);
        sorted.sort(Comparator
            .comparing((ObserverTarget t) -> !t.priorityCombatOrParty())
            .thenComparingDouble(t -> {
                final double dist = Math.hypot(t.x() - observerX, t.z() - observerZ);
                final boolean wasVisible = previouslyVisible != null && previouslyVisible.contains(t.playerId());
                return wasVisible ? Math.max(0.0D, dist - RING3_HYSTERESIS_BONUS_BLOCKS) : dist;
            })
            .thenComparing(t -> t.playerId().toString())
        );

        final List<UUID> ring1 = new ArrayList<>();
        final List<UUID> ring2 = new ArrayList<>();
        final List<UUID> ring3 = new ArrayList<>();
        int usedBytesPerSec = 0;

        for (final ObserverTarget target : sorted) {
            if (ring1.size() < effectiveRing1Cap && usedBytesPerSec + ring1BytesPerSec <= perObserverMaxBytesPerSec) {
                ring1.add(target.playerId());
                usedBytesPerSec += ring1BytesPerSec;
            } else if (ring2.size() < effectiveRing2Cap && usedBytesPerSec + ring2BytesPerSec <= perObserverMaxBytesPerSec) {
                ring2.add(target.playerId());
                usedBytesPerSec += ring2BytesPerSec;
            } else {
                ring3.add(target.playerId());
            }
        }
        return new LodPlan(List.copyOf(ring1), List.copyOf(ring2), List.copyOf(ring3), usedBytesPerSec);
    }

    /**
     * Computes staggered {@code 0x1C} flush offset across the 50 ms tick window
     * ({@code shardIndex * (50ms / K)}) to prevent synchronized ToR switch microbursts (§3.3.3).
     */
    public static long computeStaggerOffsetMs(final int shardIndex, final int totalOffloadShards) {
        final int safeTotal = Math.max(1, totalOffloadShards);
        final int safeIndex = Math.floorMod(shardIndex, safeTotal);
        return (safeIndex * 50L) / safeTotal;
    }

    public void clear() {
        this.activeRosters.clear();
        this.hysteresisWindows.clear();
        this.hitboxHistory.clear();
        this.coalescingBuffers.clear();
    }

    private void evictOldestHitboxPlayer() {
        UUID oldestId = null;
        long oldestTs = Long.MAX_VALUE;
        for (final var entry : this.hitboxHistory.entrySet()) {
            final long ts = entry.getValue().lastUpdatedMs;
            if (ts < oldestTs) {
                oldestTs = ts;
                oldestId = entry.getKey();
            }
        }
        if (oldestId != null) {
            this.hitboxHistory.remove(oldestId);
        }
    }

    private boolean evictOldestHysteresisWindow() {
        SectionCoordKey oldestKey = null;
        HysteresisWindow oldestWindow = null;
        long oldestTs = Long.MAX_VALUE;
        for (final var entry : this.hysteresisWindows.entrySet()) {
            final HysteresisWindow w = entry.getValue();
            final long ts = w.lastEvaluatedMs;
            if (ts < oldestTs) {
                oldestTs = ts;
                oldestKey = entry.getKey();
                oldestWindow = w;
            }
        }
        return oldestKey != null && this.hysteresisWindows.remove(oldestKey, oldestWindow);
    }
}
